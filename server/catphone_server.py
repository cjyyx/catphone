#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
catphone server v2 —— 一条 WebSocket 常驻，双向收发命令和文件。

    手机  ──wss://<主机校网IP>:7788──►  本服务  ◄──ws://127.0.0.1:7789──  CLI

为什么换掉 v1 的短轮询：v1 每秒一次 HTTP 请求、服务端每次 Connection: close，
等于每秒一次完整 TLS 握手 —— 实测空闲 1.3% CPU、约 500MB/天流量。
一条长连接（两端都做 ping/pong 保活）把这两项压到接近零，
推命令也是真即时，不再有最多 1 秒的轮询延迟。

协议：
  控制消息 = JSON text 帧
  文件数据 = binary 帧，夹在 blob_begin / blob_end 之间
  手机第一条消息必须 {"type":"hello","token":...,"device":...,"android":...}

加密：wss 走 TLS1.2+，自签证书，App 内 pin 该证书；再叠 token 鉴权。
CLI 那端只绑 127.0.0.1，明文回环，不经公网。
"""
import asyncio
import json
import os
import ssl
import sys
import time
import uuid

import websockets

ROOT = os.path.dirname(os.path.abspath(__file__))
CERTS = os.path.join(ROOT, "certs")
TOKEN_FILE = os.path.expanduser("~/.secrets/catphone_token")
PHONE_PORT = int(os.environ.get("CATPHONE_PORT", "7788"))
CLI_PORT = int(os.environ.get("CATPHONE_CLI_PORT", "7789"))
MAX_MSG = 16 * 1024 * 1024
BLOCK = 128 * 1024


def load_token():
    if os.path.exists(TOKEN_FILE):
        t = open(TOKEN_FILE).read().strip()
        if t:
            return t
    os.makedirs(os.path.dirname(TOKEN_FILE), exist_ok=True)
    t = uuid.uuid4().hex + uuid.uuid4().hex[:16]
    with open(TOKEN_FILE, "w") as f:
        f.write(t + "\n")
    os.chmod(TOKEN_FILE, 0o600)
    return t


TOKEN = load_token()


def log(msg):
    print(time.strftime("%H:%M:%S") + " " + msg, flush=True)


class Phone:
    """一部在线手机。pending: cmd_id -> Future，等它的 result / blob。"""

    def __init__(self, ws, info):
        self.ws = ws
        self.info = info
        self.pending = {}
        self.blob_in = None
        self.connected_at = time.time()
        self.last_seen = time.time()

    async def send_json(self, obj):
        await self.ws.send(json.dumps(obj, ensure_ascii=False))


class Hub:
    """多设备登记表。

    以前只存一台 phone，第二台手机连上来会把第一台顶掉（两台机器互相抢占，
    表现为「命令发到了另一台手机上」）。现在按设备名登记，重名自动加 #2 后缀；
    不指定设备时就发给最近活跃的那台。
    """

    def __init__(self):
        self.phones = {}       # key(设备名) -> Phone
        self.waiters = []      # [(future, dev)]
        self.log = []

    def note(self, msg):
        self.log.append(time.strftime("%H:%M:%S") + " " + msg)
        if len(self.log) > 300:
            del self.log[:100]
        log(msg)

    def pick(self, dev=None):
        if dev:
            if dev in self.phones:
                return self.phones[dev]
            for k, v in self.phones.items():      # 允许只给型号片段
                if dev in k:
                    return v
            return None
        if not self.phones:
            return None
        return max(self.phones.values(), key=lambda p: getattr(p, "last_seen", 0) or 0)

    async def wait_phone(self, timeout=8, dev=None):
        p = self.pick(dev)
        if p:
            return p
        fut = asyncio.get_event_loop().create_future()
        self.waiters.append((fut, dev))
        try:
            return await asyncio.wait_for(fut, timeout)
        except asyncio.TimeoutError:
            return None
        finally:
            self.waiters = [w for w in self.waiters if w[0] is not fut]

    def attach(self, phone):
        base = (phone.info or {}).get("device") or "phone"
        key, n = base, 2
        while key in self.phones and self.phones[key] is not phone:
            key, n = f"{base}#{n}", n + 1
        phone.key = key
        self.phones[key] = phone
        for f, dev in list(self.waiters):
            if not f.done() and (dev is None or dev in key or key in dev):
                f.set_result(phone)
        self.waiters = [w for w in self.waiters if not w[0].done()]

    def detach(self, phone):
        self.phones = {k: v for k, v in self.phones.items() if v is not phone}


HUB = Hub()

# 应用层心跳间隔。手机端 lastRecv 只认文本/二进制帧（OkHttp 的 onMessage 收不到
# WebSocket ping 控制帧），所以必须由服务端发文本帧续命，否则手机空闲 90s 会
# 把自己的健康连接判成僵尸 cancel()，服务端只看到 close=1006。
HB_INTERVAL = 25


async def heartbeat(phone):
    while True:
        await asyncio.sleep(HB_INTERVAL)
        try:
            await phone.send_json({"type": "ping"})
        except Exception:
            return


# ---------------------------------------------------------------- 手机端连接
async def phone_handler(ws):
    try:
        first = json.loads(await asyncio.wait_for(ws.recv(), 15))
    except Exception:
        await ws.close()
        return
    if first.get("type") != "hello" or first.get("token") != TOKEN:
        HUB.note("[!] hello 或 token 不合法，断开")
        await ws.close(code=4001, reason="bad token")
        return

    info = {k: v for k, v in first.items() if k not in ("type", "token")}
    phone = Phone(ws, info)
    HUB.attach(phone)
    HUB.note(f"[+] 手机上线 {info.get('device', '?')} / Android {info.get('android', '?')}")
    await phone.send_json({"type": "welcome", "server_time": time.time(), "block": BLOCK})
    hb = asyncio.create_task(heartbeat(phone))

    try:
        async for msg in ws:
            phone.last_seen = time.time()
            if isinstance(msg, (bytes, bytearray)):
                if phone.blob_in is not None:
                    phone.blob_in[1].extend(msg)
                continue
            try:
                data = json.loads(msg)
            except Exception:
                continue
            t = data.get("type")
            if t == "ping":
                await ws.send(json.dumps({"type": "pong"}))
            elif t == "pong":
                pass
            elif t == "result":
                fut = phone.pending.pop(data.get("id"), None)
                if fut and not fut.done():
                    fut.set_result(data)
            elif t == "blob_begin":
                phone.blob_in = (data.get("tid") or data.get("id"), bytearray())
            elif t == "blob_end":
                tid, buf = phone.blob_in or (data.get("tid"), bytearray())
                phone.blob_in = None
                key = data.get("id") or tid
                fut = phone.pending.pop(key, None)
                if fut and not fut.done():
                    fut.set_result({"ok": True, "blob": bytes(buf), "id": key})
    except Exception as e:
        HUB.note(f"[!] 手机连接异常：{type(e).__name__}: {e} | close={ws.close_code}/{ws.close_reason}")
    finally:
        hb.cancel()
        HUB.detach(phone)
        HUB.note(f"[-] 手机下线 {info.get('device', '?')}")


async def call_phone(op, args, timeout=120, want_blob=False, dev=None):
    phone = await HUB.wait_phone(8, dev=dev)
    if not phone:
        return {"ok": False, "error": "没有设备在线（手机 App 没连上）"}
    cid = uuid.uuid4().hex[:12]
    fut = asyncio.get_event_loop().create_future()
    phone.pending[cid] = fut
    a = dict(args or {})
    if want_blob:
        # 手机上传时用它自己的 tid 作为结束标记，这里统一用 cid
        a["tid"] = cid
    try:
        await phone.send_json({"type": "cmd", "id": cid, "op": op, "args": a})
        return await asyncio.wait_for(fut, timeout)
    except asyncio.TimeoutError:
        phone.pending.pop(cid, None)
        return {"ok": False, "error": f"手机端 {timeout}s 内没有回应"}
    except Exception as e:
        phone.pending.pop(cid, None)
        return {"ok": False, "error": str(e)}


# ---------------------------------------------------------------- CLI 连接
async def cli_handler(ws):
    cur = None  # 正在接收的 put
    async for msg in ws:
        if isinstance(msg, (bytes, bytearray)):
            if cur is not None:
                cur["buf"].extend(msg)
            continue
        try:
            req = json.loads(msg)
        except Exception:
            continue
        rid = req.get("id")
        op = req.get("op")
        args = req.get("args") or {}
        dev = req.get("dev")          # CLI 指定用哪台手机；不填就发给最近活跃的
        out = None

        if op == "put_begin":
            cur = {"path": args["path"], "buf": bytearray(), "rid": rid}
            continue
        if op == "put_end":
            path = cur["path"] if cur else args.get("path")
            data = bytes(cur["buf"]) if cur else b""
            cur = None
            phone = await HUB.wait_phone(8, dev=dev)
            if not phone:
                out = {"ok": False, "error": "没有设备在线"}
            else:
                cid = uuid.uuid4().hex[:12]
                fut = asyncio.get_event_loop().create_future()
                phone.pending[cid] = fut
                try:
                    # 直接推文件：blob_begin 帧里带目标路径，手机自己建文件流，省一次往返
                    await phone.send_json({"type": "blob_begin", "tid": cid,
                                           "size": len(data), "path": path})
                    for i in range(0, len(data), BLOCK):
                        await phone.ws.send(data[i:i + BLOCK])
                    await phone.send_json({"type": "blob_end", "tid": cid})
                    r = await asyncio.wait_for(fut, 1800)
                    out = {"ok": r.get("ok", False), "data": r.get("data"), "error": r.get("error")}
                except asyncio.TimeoutError:
                    phone.pending.pop(cid, None)
                    out = {"ok": False, "error": "手机端超时"}
                except Exception as e:
                    phone.pending.pop(cid, None)
                    out = {"ok": False, "error": str(e)}
        elif op == "devices":
            out = {"ok": True,
                   "sessions": {getattr(p, "key", str(id(p))): p.info
                                for p in HUB.phones.values()}}
        elif op == "ping":
            out = {"ok": True, "time": time.time(), "phone_online": bool(HUB.phones)}
        elif op == "log":
            out = {"ok": True, "log": HUB.log[-80:]}
        elif op == "get":
            phone = await HUB.wait_phone(8, dev=dev)
            if not phone:
                out = {"ok": False, "error": "没有设备在线"}
            else:
                r = await call_phone("pull_up", {"path": args["path"]}, timeout=1800,
                                     want_blob=True, dev=dev)
                blob = r.get("blob")
                if blob is None:
                    out = {"ok": False, "error": r.get("error", "读取失败")}
                else:
                    await ws.send(json.dumps({"id": rid, "ok": True,
                                              "type": "blob_begin", "size": len(blob)}))
                    for i in range(0, len(blob), BLOCK):
                        await ws.send(blob[i:i + BLOCK])
                    await ws.send(json.dumps({"id": rid, "type": "blob_end"}))
                    out = {"ok": True, "data": {"bytes": len(blob)}}
        else:
            out = await call_phone(op, args, timeout=int(req.get("timeout") or 120), dev=dev)

        if isinstance(out, dict):
            out["id"] = rid
            await ws.send(json.dumps(out, ensure_ascii=False))


# ---------------------------------------------------------------- 启动
async def main():
    crt, key = os.path.join(CERTS, "server.crt"), os.path.join(CERTS, "server.key")
    if not (os.path.exists(crt) and os.path.exists(key)):
        sys.exit("缺证书：先跑 ./gen_cert.sh")
    ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ssl_ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ssl_ctx.load_cert_chain(crt, key)

    async with websockets.serve(phone_handler, "0.0.0.0", PHONE_PORT, ssl=ssl_ctx,
                                max_size=MAX_MSG, ping_interval=30, ping_timeout=60):
        async with websockets.serve(cli_handler, "127.0.0.1", CLI_PORT,
                                    max_size=MAX_MSG, ping_interval=None):
            log(f"手机入口 wss://0.0.0.0:{PHONE_PORT}   CLI 入口 ws://127.0.0.1:{CLI_PORT}")
            log(f"token: {TOKEN_FILE}")
            await asyncio.Future()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
