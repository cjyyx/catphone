#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
catphone CLI —— 在主机上操作手机（像 adb 一样用）。走本机回环 WebSocket，不联网。

  catphone_cli.py devices | ping | log
  catphone_cli.py info
  catphone_cli.py ls /sdcard/
  catphone_cli.py stat /sdcard/x.jpg
  catphone_cli.py cat /sdcard/x.txt              # 读小文件到 stdout
  catphone_cli.py get /sdcard/x.jpg ./x.jpg      # 拉任意大小文件
  catphone_cli.py put ./x.jpg /sdcard/x.jpg      # 写进手机
  catphone_cli.py rm /sdcard/x.jpg [--recursive]
  catphone_cli.py mkdir /sdcard/newdir
  catphone_cli.py mv /sdcard/a /sdcard/b
  catphone_cli.py cp /sdcard/a /sdcard/b
  catphone_cli.py find /sdcard -name .jpg --max 50
  catphone_cli.py sh "df -h /sdcard"
  catphone_cli.py apps [--third-party]
  catphone_cli.py start|stop|uninstall <包名>
  catphone_cli.py install /sdcard/x.apk
  catphone_cli.py photo [front|back] [路径]
  catphone_cli.py rec [秒数] [路径]
  catphone_cli.py notif | sms [--limit N] | contacts | calllog | clip [新内容]
  catphone_cli.py shot [路径] [--width N] [--quality N]   # 截屏（无障碍自带，无弹窗授权）
  catphone_cli.py ui tap <x> <y> [--ms 60]                # 坐标点击（无节点时用）
  catphone_cli.py ui swipe <x1> <y1> <x2> <y2> [毫秒]     # 坐标滑动
  catphone_cli.py ui pinch <cx> <cy> [倍率] [毫秒]        # 双指缩放（>1 放大）
  catphone_cli.py ui | screen | a11y                      # 读屏文字（节点树，带 w2/3 路径）
  catphone_cli.py ui click --path w2/3                    # 按路径精确定位（同名元素不点错）
  catphone_cli.py ui click --path w2/3 --text 确定         # 路径 + 校验，对不上就报错不点
  catphone_cli.py ui click --class android.widget.Button  # 按控件类型匹配
  catphone_cli.py intent start <action> [--data U] [--pkg P] [--cls C] [--extra k=v] [--flag NAME]  # 跳任意界面
  catphone_cli.py intent resolve <action>          # 只解析不启动，看谁来接这个 action
  catphone_cli.py settings get [global|secure|system] <key>   # 只读一条系统设置
  catphone_cli.py quickadb [--no-pair] [--dry-run] [--ip A] [--dev 名字]  # 无障碍开无线调试并 adb 连上

服务端地址可用 CATPHONE_CLI_ADDR 覆盖（默认 ws://127.0.0.1:7789）
"""
import asyncio
import base64
import datetime
import json
import os
import sys
import time

import websockets

ADDR = os.environ.get("CATPHONE_CLI_ADDR", "ws://127.0.0.1:7789")
MAX = 16 * 1024 * 1024
BLOCK = 128 * 1024


def human(n):
    for u in ("B", "K", "M", "G", "T"):
        if n < 1024:
            return f"{n:.0f}{u}" if u == "B" else f"{n:.1f}{u}"
        n /= 1024.0
    return f"{n:.1f}P"


class Cli:
    def __init__(self, ws):
        self.ws = ws
        self.seq = 0
        # 有多台手机在线时，用环境变量挑一台：CATPHONE_DEV=23049RAD8C（可只写型号片段）
        self.dev = os.environ.get("CATPHONE_DEV", "").strip()

    async def call(self, op, args=None, timeout=120):
        self.seq += 1
        rid = f"c{self.seq}"
        req = {"id": rid, "op": op, "args": args or {}, "timeout": timeout}
        if self.dev:
            req["dev"] = self.dev
        await self.ws.send(json.dumps(req))
        while True:
            msg = await asyncio.wait_for(self.ws.recv(), timeout + 30)
            if isinstance(msg, (bytes, bytearray)):
                continue
            data = json.loads(msg)
            if data.get("id") != rid and data.get("type") != "blob_begin":
                continue
            if data.get("type") == "blob_begin":
                return {"ok": True, "_blob_begin": data.get("size")}
            return data

    async def get(self, remote, local):
        self.seq += 1
        rid = f"c{self.seq}"
        await self.ws.send(json.dumps({"id": rid, "op": "get", "args": {"path": remote}}))
        buf = bytearray()
        size = -1
        while True:
            msg = await asyncio.wait_for(self.ws.recv(), 1800)
            if isinstance(msg, (bytes, bytearray)):
                buf.extend(msg)
                continue
            data = json.loads(msg)
            if data.get("id") != rid:
                continue
            if data.get("type") == "blob_begin":
                size = data.get("size", -1)
                print(f"\r接收中… {human(size)}", end="", file=sys.stderr, flush=True)
                continue
            if data.get("type") == "blob_end":
                continue
            if not data.get("ok"):
                print("", file=sys.stderr)
                return data
            with open(local, "wb") as f:
                f.write(buf)
            print("\r" + " " * 30 + "\r", end="", file=sys.stderr)
            return {"ok": True, "data": {"bytes": len(buf), "path": local}}

    async def put(self, local, remote):
        self.seq += 1
        rid = f"c{self.seq}"
        data = open(local, "rb").read()
        await self.ws.send(json.dumps({"id": rid, "op": "put_begin", "args": {"path": remote}}))
        for i in range(0, len(data), BLOCK):
            await self.ws.send(data[i:i + BLOCK])
        await self.ws.send(json.dumps({"id": rid, "op": "put_end", "args": {"path": remote}}))
        while True:
            msg = await asyncio.wait_for(self.ws.recv(), 1800)
            if isinstance(msg, (bytes, bytearray)):
                continue
            d = json.loads(msg)
            if d.get("id") == rid and "ok" in d:
                return d


def die(msg):
    print(msg, file=sys.stderr)
    sys.exit(1)


def pretty_ls(entries):
    if not entries:
        print("(空)")
        return
    for e in entries:
        kind = "d" if e.get("dir") else "-"
        size = "" if e.get("dir") else human(e.get("size", 0))
        mt = time.strftime("%m-%d %H:%M", time.localtime(e.get("mtime", 0) / 1000.0))
        print(f"{kind} {size:>10}  {mt}  {e.get('name')}")


async def run(argv):
    a = argv[0]
    args = argv[1:]
    async with websockets.connect(ADDR, max_size=MAX, ping_interval=None) as ws:
        c = Cli(ws)

        if a == "ping":
            print(json.dumps(await c.call("ping"), ensure_ascii=False)); return 0

        if a == "devices":
            s = (await c.call("devices"))["sessions"]
            if not s:
                print("(没有设备在线)")
            for key, info in s.items():
                print(f"{key:<28} Android {info.get('android', '?')}  "
                      f"全盘权限={info.get('all_files')}")
            if len(s) > 1:
                print("\n多台在线，用 CATPHONE_DEV=<名字> 指定发给哪台")
            return 0

        if a == "log":
            for line in (await c.call("log"))["log"][-40:]:
                print(line)
            return 0

        if a in ("intent", "quickadb"):
            # intent：通用跳转（任何 action/component，含 MIUI 的 Settings 子页）
            if a == "intent":
                sub = args[0] if args and not args[0].startswith("-") else "start"
                rest = args[1:] if args and not args[0].startswith("-") else args
                if sub not in ("start", "resolve"):
                    die("用法：intent start|resolve <action> [--data U] [--pkg P] [--cls C] [--extra k=v ...] [--flag NAME]")
                payload = {"dry": sub == "resolve"}
                extras = {}
                i = 0
                while i < len(rest):
                    t = rest[i]
                    if t in ("--data", "--pkg", "--cls", "--category") and i + 1 < len(rest):
                        payload[t[2:]] = rest[i + 1]; i += 2
                    elif t == "--extra" and i + 1 < len(rest):
                        k, _, v = rest[i + 1].partition("=")
                        extras[k] = v; i += 2
                    elif t == "--flag" and i + 1 < len(rest):
                        fn = payload.get("flag_names") or []
                        fn.append(rest[i + 1])
                        payload["flag_names"] = fn
                        i += 2
                    elif t.startswith("-"):
                        i += 1
                    else:
                        payload.setdefault("action", t); i += 1
                if extras:
                    payload["extras"] = extras
                r = await c.call("intent.start", payload, timeout=30)
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                print(json.dumps(r["data"], ensure_ascii=False, indent=2))
                return 0
            # quickadb：全走无障碍把无线调试打开并连上（不需要事先有 adb）
            import quick_adb
            return await quick_adb.run_with(c, args)

        if a in ("settings", "sysget"):
            rest = [x for x in args if not x.startswith("-")]
            if rest and rest[0] in ("get", "read"):   # 兼容 `settings get global k`
                rest = rest[1:]
            ns, key = "global", ""
            if len(rest) == 1:
                ns, key = "global", rest[0]
            elif len(rest) >= 2:
                ns, key = rest[0], rest[1]
            else:
                die("用法：settings get [global|secure|system] <key>")
            r = await c.call("sys.get", {"ns": ns, "key": key}, timeout=30)
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            v = r["data"].get("value")
            print(f"{ns}/{key} = {'(未设置)' if v is None else v}")
            return 0

        if a == "ls":
            r = await c.call("ls", {"path": args[0] if args else "/sdcard"})
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            pretty_ls(r["data"]["entries"]); return 0

        if a == "stat":
            r = await c.call("stat", {"path": args[0]})
            print(json.dumps(r.get("data") or r, indent=2, ensure_ascii=False)); return 0

        if a == "cat":
            r = await c.call("read", {"path": args[0]})
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            sys.stdout.buffer.write(base64.b64decode(r["data"]["b64"])); return 0

        if a == "get":
            r = await c.get(args[0], args[1])
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            print(f"{args[0]} -> {args[1]}  {human(r['data']['bytes'])}"); return 0

        if a == "put":
            r = await c.put(args[0], args[1])
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            print(f"{args[0]} -> {args[1]}  ok"); return 0

        if a in ("rm", "mkdir"):
            payload = {"path": args[0]}
            if a == "rm":
                payload["recursive"] = "--recursive" in args or "-r" in args
            r = await c.call(a, payload)
            print("ok" if r.get("ok") else "失败：" + str(r.get("error")))
            return 0 if r.get("ok") else 1

        if a in ("mv", "cp"):
            r = await c.call(a, {"src": args[0], "dst": args[1]}, timeout=600)
            print("ok" if r.get("ok") else "失败：" + str(r.get("error")))
            return 0 if r.get("ok") else 1

        if a == "find":
            path, pat, mx = args[0], "", 200
            i = 1
            while i < len(args):
                if args[i] == "-name":
                    pat = args[i + 1]; i += 2
                elif args[i] == "--max":
                    mx = int(args[i + 1]); i += 2
                else:
                    i += 1
            r = await c.call("find", {"path": path, "pattern": pat, "max": mx}, timeout=300)
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            for p in r["data"]["paths"]:
                print(p)
            return 0

        if a == "sh":
            r = await c.call("sh.exec", {"cmd": " ".join(args)}, timeout=300)
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            sys.stdout.write(r["data"].get("stdout", ""))
            if r["data"].get("stderr"):
                sys.stderr.write(r["data"]["stderr"])
            return 0

        if a in ("shot", "screenshot"):
            path = args[0] if args and not args[0].startswith("-") else None
            if path:
                path = os.path.expanduser(path)
            payload = {"quality": 80}
            if "--quality" in args:
                payload["quality"] = int(args[args.index("--quality") + 1])
            if "--width" in args:
                payload["max_width"] = int(args[args.index("--width") + 1])
            r = await c.call("screen.shot", payload, timeout=30)
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            d = r["data"]
            raw = base64.b64decode(d["b64"])
            if not path:
                path = os.path.join(os.getcwd(), "shot_%s.jpg" % time.strftime("%Y%m%d_%H%M%S"))
            with open(path, "wb") as f:
                f.write(raw)
            print(f"{path}  {d.get('w')}x{d.get('h')}  {human(len(raw))}  q={d.get('quality')}")
            return 0

        if a in ("screen", "a11y", "ui"):
            is_ui = (a == "ui")
            # 子命令必须是「非选项」的第一个参数：ui --json 不能被当成 sub=--json
            if is_ui and args and not args[0].startswith("-"):
                sub, rest = args[0], args[1:]
            else:
                sub, rest = "", args

            def opt(name):
                return rest[rest.index(name) + 1] if name in rest else None

            GLOBAL_ACTS = ("back", "home", "recents", "notifications",
                           "quick_settings", "power", "lock")
            if sub in GLOBAL_ACTS:
                r = await c.call("ui.global", {"name": sub}, timeout=30)
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                d = r["data"]
                print(f"{d.get('action')} → applied={d.get('applied')}")
                return 0 if d.get("applied") else 2

            NODE_ACTS = ("click", "long_click", "focus", "select", "expand", "collapse",
                         "dismiss", "scroll_forward", "scroll_backward", "copy", "paste",
                         "set_text", "clear")
            if sub in NODE_ACTS:
                spec = {}
                for key, flag in (("text", "--text"), ("id", "--id"), ("desc", "--desc"),
                                  ("class", "--class"), ("path", "--path")):
                    v = opt(flag)
                    if v is not None:
                        spec[key] = v
                if "--contains" in rest:
                    spec["contains"] = True
                v = opt("--index")
                if v is not None:
                    spec["index"] = int(v)
                if not spec:
                    die("要指定定位条件：--path / --text / --id / --desc / --class"
                        "（可加 --index / --contains）")
                payload = {"action": sub, "spec": spec}
                if sub == "set_text":
                    payload["arg"] = opt("--set") or ""
                r = await c.call("ui.act", payload, timeout=30)
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                d = r["data"]
                if not d.get("ok"):
                    die("失败：" + str(d.get("error")))
                nd = d.get("node") or {}
                label = nd.get("t") or nd.get("c") or nd.get("i") or ""
                print(f"{d.get('action')} applied={d.get('applied')} "
                      f"命中{d.get('matched')}个 → {str(label)[:50]}")
                return 0 if d.get("applied") else 2

            # 坐标手势：界面上没有可点节点时（游戏/画布/自绘控件）只能按坐标打
            if sub in ("tap", "swipe", "pinch"):
                nums = []
                for t in rest:
                    if t.startswith("-"):
                        continue
                    try:
                        nums.append(float(t))
                    except ValueError:
                        pass
                spec: dict = {"type": sub}
                if sub == "tap":
                    if len(nums) < 2:
                        die("用法：ui tap <x> <y> [--ms 60]")
                    spec.update(x=nums[0], y=nums[1])
                    spec["ms"] = 60
                elif sub == "swipe":
                    if len(nums) < 4:
                        die("用法：ui swipe <x1> <y1> <x2> <y2> [毫秒]")
                    spec.update(x1=nums[0], y1=nums[1], x2=nums[2], y2=nums[3])
                    spec["ms"] = int(nums[4]) if len(nums) > 4 else 300
                else:
                    if len(nums) < 2:
                        die("用法：ui pinch <cx> <cy> [倍率=2.0] [毫秒=400]")
                    spec.update(cx=nums[0], cy=nums[1])
                    spec["scale"] = nums[2] if len(nums) > 2 else 2.0
                    spec["ms"] = int(nums[3]) if len(nums) > 3 else 400
                mv = opt("--ms")
                if mv:
                    spec["ms"] = int(mv)
                r = await c.call("ui.gesture", {"spec": spec}, timeout=30)
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                d = r["data"]
                print(f"{d.get('type')} 完成（{d.get('ms')}ms）")
                return 0

            if is_ui:
                r = await c.call("ui.dump", {}, timeout=30)
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                ui = r["data"]
                if "--json" in rest:
                    print(json.dumps(ui, ensure_ascii=False, indent=1))
                    return 0
                word = opt("--grep") or ""
                for w in ui.get("windows") or []:
                    print(f"--- win {w.get('i')} {w.get('type')} "
                          f"pkg={w.get('pkg')} active={w.get('active')} layer={w.get('layer')}")
                for n in ui.get("nodes") or []:
                    label = (n.get("t") or "").strip() or (n.get("c") or "").strip()
                    if not label:
                        continue
                    if word and word not in label:
                        continue
                    f = set(n.get("f") or [])
                    mark = ("*" if "clk" in f else " ") + ("E" if "edt" in f else " ") \
                           + ("S" if "scr" in f else " ") + ("C" if "ckd" in f else " ")
                    pkg = (n.get("k") or "").split(".")[-1]
                    where = n.get("p") or ("w" + str(n.get("w")))
                    print(f"[{mark}][{where} {pkg}] {label}")
                return 0

            # screen / a11y：只要带文字的节点，兼容新旧键名（text/t、desc/c、pkg/k）
            r = await c.call("screen.dump", {}, timeout=20)
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            nodes = r["data"].get("nodes") or []
            if "--json" in args:
                print(json.dumps(nodes, ensure_ascii=False, indent=1))
                return 0
            word = ""
            if "--grep" in args:
                word = args[args.index("--grep") + 1]
            for n in nodes:
                t = (n.get("text") or n.get("t") or "").strip()
                d = (n.get("desc") or n.get("c") or "").strip()
                label = t or d
                if not label:
                    continue
                if word and word not in label:
                    continue
                pkg = (n.get("pkg") or n.get("k") or "")
                pkg = pkg.split(".")[-1] if pkg else ""
                win = n.get("win", n.get("w"))
                print(f"[w{win}{' ' + pkg if pkg else ''}] {label}")
            return 0

        if a == "info":
            r = await c.call("info")
            print(json.dumps(r.get("data") or r, indent=2, ensure_ascii=False)); return 0

        if a == "apps":
            r = await c.call("app.list", {"third_party": "--third-party" in args})
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            for p in r["data"]["packages"]:
                print(f"{p['pkg']:<48} {p.get('label', '')}")
            return 0

        if a in ("start", "stop", "uninstall", "install"):
            op = {"start": "app.start", "stop": "app.stop",
                  "uninstall": "app.uninstall", "install": "app.install"}[a]
            payload = {"pkg": args[0]} if a != "install" else {"path": args[0]}
            r = await c.call(op, payload, timeout=600)
            print("ok" if r.get("ok") else "失败：" + str(r.get("error")))
            if r.get("data", {}).get("note"):
                print(r["data"]["note"])
            return 0 if r.get("ok") else 1

        if a == "photo":
            facing = args[0] if args and args[0] in ("front", "back") else "back"
            payload = {"facing": facing}
            if len(args) > 1:
                payload["path"] = args[1]
            r = await c.call("camera.photo", payload, timeout=120)
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            print(r["data"]["path"], human(r["data"]["size"])); return 0

        if a == "rec":
            sec = int(args[0]) if args and args[0].isdigit() else 5
            payload = {"seconds": sec}
            if len(args) > 1:
                payload["path"] = args[1]
            r = await c.call("mic.rec", payload, timeout=sec + 120)
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            print(r["data"]["path"], human(r["data"]["size"])); return 0

        if a == "notif":
            # notif [N]                    最近 N 条（默认 50）
            # notif query --pkg X --q 词 --since 时间 --limit N --offset M
            # notif stats                  总数 + 各 App 排行
            sub = args[0] if args else "list"
            if sub == "stats":
                r = await c.call("notify.stats")
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                d = r["data"]
                print(f"共 {d.get('total', 0)} 条"
                      + (f"    最早 {d.get('first_time')}    最近 {d.get('last_time')}"
                         if d.get("first_time") else ""))
                for t in d.get("top", []):
                    print(f"  {t.get('n'):>6}  {t.get('app')}  ({t.get('pkg')})")
                return 0
            if sub == "status":
                r = await c.call("notify.status")
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                d = r["data"]
                print(f"系统授权   : {d.get('enabled')}")
                print(f"listener绑定: {d.get('connected')}")
                print(f"本次收到   : {d.get('total_post')} 条")
                print(f"已过滤     : {d.get('filtered')} 条（命中通知页的规则，未入库）")
                print(f"库里总数   : {d.get('db_total')} 条")
                if d.get("last_post"):
                    print(f"最后收到   : {d.get('last_post')}")
                return 0
            if sub == "clear":
                print("「清空全库」已移除，删数据只能按规则：notif purge --yes"); return 2
            if sub == "purge":
                yes = "--yes" in sys.argv
                d = (await c.call("notify.purge", {"yes": yes}))["data"]
                if yes:
                    print(f"已按规则删除 {d.get('deleted')} 条（规则 {d.get('rules')} 条）")
                else:
                    print(f"库里命中当前规则的记录：{d.get('matched')} 条（规则 {d.get('rules')} 条）")
                    print("确认要删就加 --yes")
                return 0

            payload = {"limit": 50}
            if sub == "query":
                i = 1
                while i < len(args):
                    k = args[i]
                    if k == "--hide-noise":
                        payload["hide_noise"] = 1
                        i += 1
                        continue
                    if k in ("--pkg", "--q", "--since", "--until", "--limit", "--offset") and i + 1 < len(args):
                        v = args[i + 1]
                        if k in ("--since", "--until"):
                            # 支持 2026-11-05 14:00 或纯数字毫秒
                            v = int(v) if v.isdigit() else int(datetime.datetime.strptime(
                                v, "%Y-%m-%d %H:%M").timestamp() * 1000)
                        elif k in ("--limit", "--offset"):
                            v = int(v)
                        payload[k[2:]] = v
                        i += 2
                    else:
                        i += 1
            elif sub.isdigit():
                payload["limit"] = int(sub)

            r = await c.call("notify.query", payload)
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            d = r["data"]
            for n in d.get("items", []):
                head = f"{n.get('time')}  {n.get('app')}"
                body = n.get("title") or ""
                extra = n.get("text") or n.get("big") or ""
                print(head)
                if body or extra:
                    print(f"    {body} {extra}".rstrip())
            print(f"\n—— 显示 {d.get('count')} 条 / 共 {d.get('total')} 条")
            return 0

        if a == "sms":
            box, limit = "inbox", 50
            i = 0
            while i < len(args):
                if args[i] == "--box":
                    box = args[i + 1]; i += 2
                elif args[i] == "--limit":
                    limit = int(args[i + 1]); i += 2
                else:
                    i += 1
            r = await c.call("sms.list", {"box": box, "limit": limit})
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            for m in r["data"]["items"]:
                t = time.strftime("%m-%d %H:%M", time.localtime(m["date"] / 1000.0))
                print(f"{t}  {m['address']}\n    {m['body'][:120]}")
            return 0

        if a == "contacts":
            r = await c.call("contacts.list", {"limit": int(args[0]) if args and args[0].isdigit() else 200})
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            for x in r["data"]["items"]:
                print(f"{x['name']:<20} {x['number']}")
            return 0

        if a == "calllog":
            r = await c.call("calllog.list", {"limit": int(args[0]) if args and args[0].isdigit() else 50})
            if not r.get("ok"):
                die("失败：" + str(r.get("error")))
            for x in r["data"]["items"]:
                t = time.strftime("%m-%d %H:%M", time.localtime(x["date"] / 1000.0))
                print(f"{t}  {x['number']:<16} {x['name']:<12} type={x['type']} {x['duration']}s")
            return 0

        if a == "lock":
            sub = args[0] if args else "status"
            if sub == "status":
                r = await c.call("lock.status")
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                d = r["data"]
                print(f"设备管理器 : {'已授权' if d.get('admin') else '未授权（锁不了）'}")
                print(f"定时锁     : {'启用' if d.get('enabled') else '停用'}")
                ws = d.get("windows") or []
                if not ws:
                    print("时段       : （没有设置，空着不会锁）")
                else:
                    print(f"时段       : {len(ws)} 段（每段自己的间隔）")
                    for w in ws:
                        tag = "（全天）" if w.get("all_day") else ("（跨天）" if w.get("cross_day") else "")
                        mark = " ← 当前生效" if w.get("active") else ""
                        print(f"             {w.get('start')} → {w.get('end')}{tag}"
                              f" · 每 {w.get('interval')} 秒{mark}")
                if d.get("active_interval"):
                    print(f"当前间隔   : 每 {d.get('active_interval')} 秒锁一次（时段内）")
                if d.get("next_node"):
                    print(f"下个节点   : {d.get('next_node')}（还有 {d.get('next_in_sec')} 秒）")
                elif d.get("enabled"):
                    print("下个节点   : 无（当前设置算不出节点）")
                print(f"当前时间   : {d.get('now')} · {'时段内' if d.get('in_window') else '时段外'}")
                print(f"手机状态   : {'已锁/灭屏' if d.get('locked') else '亮屏未锁'}")
                last = d.get("last_msg") or "—"
                if d.get("last_at"):
                    last += "（" + time.strftime("%H:%M:%S", time.localtime(d["last_at"] / 1000)) + "）"
                print(f"上次检查   : {last}")
                return 0
            if sub == "check":
                r = await c.call("lock.check", {}, 30)
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                d = r["data"]
                print(f"动作     : {d.get('action') or '没动作'}")
                print(f"结果     : {d.get('last_msg') or '—'}")
                print(f"手机锁定 : {'是' if d.get('locked') else '否'}")
                return 0
            if sub == "set":
                payload = {}
                i = 1
                while i < len(args):
                    k = args[i]
                    if k == "--on":
                        payload["enabled"] = True; i += 1
                    elif k == "--off":
                        payload["enabled"] = False; i += 1
                    elif k == "--windows" and i + 1 < len(args):
                        segs = []
                        for part in args[i + 1].split(","):
                            part = part.strip()
                            if not part:
                                continue
                            iv = None
                            if "@" in part:            # 12:00-13:30@30 → 这一段每 30 秒
                                part, ivs = part.split("@", 1)
                                iv = int(ivs.strip())
                            if "-" not in part:
                                die(f"时段格式要 HH:mm-HH:mm[@秒]，例如 23:00-07:00@60：{part}")
                            s, e = part.split("-", 1)
                            seg = [s.strip(), e.strip()]
                            if iv:
                                seg.append(iv)
                            segs.append(seg)
                        if not segs:
                            die("--windows 至少要给一段")
                        payload["windows"] = segs
                        i += 2
                    elif k in ("--start", "--end") and i + 1 < len(args):
                        payload[k[2:]] = args[i + 1]; i += 2
                    elif k == "--interval" and i + 1 < len(args):
                        payload["interval"] = int(args[i + 1]); i += 2
                    else:
                        i += 1
                r = await c.call("lock.set", payload)
                if not r.get("ok"):
                    die("失败：" + str(r.get("error")))
                d = r["data"]
                print(f"已保存：{'启用' if d.get('enabled') else '停用'} · {d.get('count')} 段时段")
                for w in (d.get("windows") or []):
                    print(f"    {w}")
                return 0
            die("lock 子命令：status / check / set [--on|--off] [--windows \"23:00-07:00@60,12:00-13:30@30\"] "
                "[--start HH:mm --end HH:mm] [--interval 秒]")

        if a == "clip":
            r = await c.call("clip.set" if args else "clip.get",
                             {"text": " ".join(args)} if args else {})
            print(json.dumps(r.get("data") or r, ensure_ascii=False)); return 0

        die(f"未知命令：{a}（用 --help 看用法）")


def main(argv):
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(__doc__)
        return 0
    try:
        return asyncio.run(run(argv))
    except (ConnectionRefusedError, OSError) as e:
        print(f"连不上服务端 {ADDR}：{e}\n先跑 ./start.sh", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
