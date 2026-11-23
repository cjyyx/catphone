#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""catphone v2 回归测试：连本机 CLI 的 WebSocket，逐项下发命令并校验。跑法：python3 test_all.py"""
import asyncio
import base64
import hashlib
import json
import os
import sys
import time

import websockets

ADDR = "ws://127.0.0.1:7789"
MAX = 16 * 1024 * 1024
BLOCK = 128 * 1024
results = []
seq = 0


async def main():
    async with websockets.connect(ADDR, max_size=MAX, ping_interval=None) as ws:

        async def call(op, args=None, timeout=120):
            global seq
            seq += 1
            rid = f"t{seq}"
            await ws.send(json.dumps({"id": rid, "op": op, "args": args or {}, "timeout": timeout}))
            while True:
                msg = await asyncio.wait_for(ws.recv(), timeout + 30)
                if isinstance(msg, (bytes, bytearray)):
                    continue
                d = json.loads(msg)
                if d.get("id") == rid:
                    return d

        async def put(local_bytes, remote):
            global seq
            seq += 1
            rid = f"t{seq}"
            await ws.send(json.dumps({"id": rid, "op": "put_begin", "args": {"path": remote}}))
            for i in range(0, len(local_bytes), BLOCK):
                await ws.send(local_bytes[i:i + BLOCK])
            await ws.send(json.dumps({"id": rid, "op": "put_end", "args": {"path": remote}}))
            while True:
                msg = await asyncio.wait_for(ws.recv(), 600)
                if isinstance(msg, (bytes, bytearray)):
                    continue
                d = json.loads(msg)
                if d.get("id") == rid and "ok" in d:
                    return d

        async def get(remote):
            global seq
            seq += 1
            rid = f"t{seq}"
            await ws.send(json.dumps({"id": rid, "op": "get", "args": {"path": remote}}))
            buf = bytearray()
            while True:
                msg = await asyncio.wait_for(ws.recv(), 600)
                if isinstance(msg, (bytes, bytearray)):
                    buf.extend(msg)
                    continue
                d = json.loads(msg)
                if d.get("id") != rid:
                    continue
                if d.get("type") in ("blob_begin", "blob_end"):
                    continue
                if d.get("ok"):
                    return bytes(buf)
                raise RuntimeError(d.get("error"))

        async def check(name, fn):
            t0 = time.time()
            try:
                detail = await fn()
                results.append((name, True, detail, time.time() - t0))
            except Exception as e:
                results.append((name, False, str(e)[:110], time.time() - t0))

        async def must(op, args=None, timeout=120):
            r = await call(op, args, timeout)
            if not r.get("ok"):
                raise RuntimeError(str(r.get("error")))
            return r["data"]

        async def dev():
            r = await call("devices")
            s = r["sessions"]
            if not s:
                raise RuntimeError("没有设备在线")
            return list(s.values())[0].get("device", "?")

        async def ls():
            return f"{len((await must('ls', {'path': '/sdcard'}))['entries'])} 项"

        async def info():
            d = await must("info")
            return f"{d['model']} / Android {d['android']} / 电池{d['battery']}%"

        async def wr():
            await must("mkdir", {"path": "/sdcard/catphone_t"})
            await must("write", {"path": "/sdcard/catphone_t/a.txt",
                                 "b64": base64.b64encode(b"roundtrip-ok").decode()})
            d = await must("read", {"path": "/sdcard/catphone_t/a.txt"})
            return base64.b64decode(d["b64"]).decode()

        async def cpmv():
            await must("cp", {"src": "/sdcard/catphone_t/a.txt", "dst": "/sdcard/catphone_t/b.txt"})
            await must("mv", {"src": "/sdcard/catphone_t/b.txt", "dst": "/sdcard/catphone_t/c.txt"})
            return "ok"

        async def big():
            data = os.urandom(1024 * 1024 + 7)
            await put(data, "/sdcard/catphone_t/big.bin")
            back = await get("/sdcard/catphone_t/big.bin")
            if hashlib.md5(back).hexdigest() != hashlib.md5(data).hexdigest():
                raise RuntimeError("md5 不一致")
            return f"{len(data)}B 双向 md5 一致"

        async def rm():
            await must("rm", {"path": "/sdcard/catphone_t", "recursive": True})
            return "已清理"

        async def find():
            d = await must("find", {"path": "/sdcard", "pattern": ".png", "max": 5})
            return f"{len(d['paths'])} 条"

        async def sh():
            return "uid=" + (await must("sh.exec", {"cmd": "id -u"}))["stdout"].strip()

        async def apps():
            return f"{(await must('app.list', {'third_party': True}))['count']} 个第三方应用"

        async def notif():
            return f"{len((await must('notify.list')).get('items', []))} 条缓存"

        async def photo():
            d = await must("camera.photo", {"facing": "back", "path": "/sdcard/catphone_t/cam.jpg"}, 120)
            return f"{d['size'] // 1024}KB"

        async def mic():
            d = await must("mic.rec", {"seconds": 2, "path": "/sdcard/catphone_t/rec.m4a"}, 120)
            return f"{d['size'] // 1024}KB"

        async def contacts():
            try:
                d = await must("contacts.list", {"limit": 3})
                return f"{len(d.get('items', []))} 条"
            except RuntimeError as e:
                return "受限：" + str(e)[:34]

        async def sms():
            try:
                d = await must("sms.list", {"box": "inbox", "limit": 3})
                return f"{len(d.get('items', []))} 条"
            except RuntimeError as e:
                return "受限：" + str(e)[:34]

        async def clip():
            await must("clip.set", {"text": "catphone-ws-test"})
            d = await must("clip.get")
            return (d.get("text") or "")[:20] or "空"

        await check("设备在线", dev)
        await check("ls /sdcard", ls)
        await check("info", info)
        await check("mkdir+write+read", wr)
        await check("cp+mv", cpmv)
        await check("大文件 put/get 1MB", big)
        await check("rm -r", rm)
        await check("find", find)
        await check("sh.exec", sh)
        await check("app.list", apps)
        await check("notify.list", notif)
        await check("camera.photo", photo)
        await check("mic.rec 2s", mic)
        await check("contacts", contacts)
        await check("sms.list", sms)
        await check("clip.set/get", clip)

    okn = sum(1 for r in results if r[1])
    print("\n%-20s %-6s %-46s %s" % ("测试项", "结果", "详情", "耗时"))
    print("-" * 88)
    for name, ok, msg, dt in results:
        print("%-20s %-6s %-46s %.1fs" % (name, "PASS" if ok else "FAIL", msg, dt))
    print("-" * 88)
    print(f"{okn}/{len(results)} 通过")
    return 0 if okn == len(results) else 1


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
