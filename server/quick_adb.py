#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""quick_adb.py —— 不需要事先有 adb：全靠 catphone 无障碍把无线调试开起来并连上。

为什么需要：无线调试一旦关掉（重启手机、手动关、配对过期），主机就没有 adb 通道了，
而打开它只能靠点界面，这正是鸡生蛋。catphone 的无障碍是独立的带外通道，所以这条链路
「点界面 → 读屏拿端口/配对码 → 最后由主机 adb 连接」才成立。

流程：
  1. intent.start 打开开发者选项页（通用跳转接口，不限定这一页）
  2. 无障碍滚到「无线调试」并点进去
  3. 开关没开就点开（用 sys.get global adb_wifi_enabled 复核，不靠界面文字猜）
  4. 读屏取主端口 → adb connect
  5. 连不上（没配对过）→ 点「使用配对码配对设备」→ 读 6 位码 + 配对端口 → adb pair
     → 返回 → 重读主端口 → adb connect
  6. adb devices 校验状态真的是 device

用法（catphone/server 下，用项目 venv）：
  .venv/bin/python3 quick_adb.py
  .venv/bin/python3 quick_adb.py --dev <设备名>     # 多机点名（等价 CATPHONE_DEV）
  .venv/bin/python3 quick_adb.py --ip 192.168.1.50  # 指定手机 IP（默认取 catphone info 的 wlan0）
  .venv/bin/python3 quick_adb.py --no-pair          # 只连不配对
  .venv/bin/python3 quick_adb.py --dry-run          # 只跳到页面读状态，不动开关

退出码：0 = 已连上（或 dry-run 成功）；1 = 失败，最后一行 err= 说明卡在哪步。
"""
import asyncio
import json
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

import websockets  # noqa: E402

from catphone_cli import ADDR, MAX, Cli  # noqa: E402

DEV_SETTINGS = "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
PKG = "com.android.settings"
# 无线调试页是 Fragment，不是 Activity，dumpsys package 里看不到它；
# 但 Settings 的 SubSettings 认 AOSP 的「直接指定 Fragment」参数，可以一步跳进去。
SUB_SETTINGS = "com.android.settings/.SubSettings"
SHOW_FRAGMENT = ":settings:show_fragment"
WLD_FRAGMENT = "com.android.settings.development.WirelessDebuggingFragment"
IPPORT = re.compile(r"(\d{1,3}(?:\.\d{1,3}){3}):(\d{2,5})")
CODE6 = re.compile(r"^\s*(\d{6})\s*$")


def log(msg=""):
    print(msg, flush=True)


def adb(cmd, timeout=30):
    """跑 adb。返回 (ok_code, 文本)。adb 不在 PATH 时给出明确提示，不要静默。"""
    try:
        p = subprocess.run(["adb"] + cmd.split(), capture_output=True, text=True, timeout=timeout)
    except FileNotFoundError:
        return 127, "找不到 adb 可执行文件"
    except subprocess.TimeoutExpired:
        return 124, "adb 超时"
    return p.returncode, (p.stdout or "") + (p.stderr or "")


class Flow:
    def __init__(self, cli, no_pair=False, dry_run=False, ip=None):
        self.c = cli
        self.no_pair = no_pair
        self.dry_run = dry_run
        self.ip = ip
        self.screen = None

    # ---------------- 底层：读屏 / 点击 / 滚动 ----------------
    async def dump(self):
        r = await self.c.call("ui.dump", {}, timeout=30)
        if not r.get("ok"):
            raise RuntimeError("读屏失败：" + str(r.get("error")))
        d = r["data"]
        if d.get("screen"):
            self.screen = d["screen"]
        return d

    @staticmethod
    def nodes(ui, pkg=None):
        out = []
        for n in ui.get("nodes") or []:
            if pkg and n.get("k") != pkg:
                continue
            out.append(n)
        return out

    @staticmethod
    def label(n):
        return (n.get("t") or "") + ("|" + (n.get("c") or "") if n.get("c") else "")

    @staticmethod
    def flags(n):
        return n.get("f") or []

    @staticmethod
    def hidden(n):
        return "hidden" in (n.get("f") or [])

    @staticmethod
    def text(n):
        return n.get("t") or ""

    def find_text(self, ui, want, pkg=None, contains=False, skip_hidden=True):
        for n in self.nodes(ui, pkg):
            t = self.text(n)
            if not t or (skip_hidden and self.hidden(n)):
                continue
            if (want in t) if contains else (t.strip() == want):
                return n
        return None

    async def wait_text(self, want, pkg=None, timeout=10.0, contains=False):
        """轮询读屏直到出现某段文字，返回节点或 None。"""
        end = asyncio.get_event_loop().time() + timeout
        while asyncio.get_event_loop().time() < end:
            ui = await self.dump()
            n = self.find_text(ui, want, pkg=pkg, contains=contains)
            if n:
                return n
            await asyncio.sleep(0.4)
        return None

    @staticmethod
    def clickable(node, bymap, max_up=4):
        """文字节点自己常常不可点，可点的是它的行容器：往上最多找 4 层。"""
        p = node.get("p") or ""
        for _ in range(max_up + 1):
            if not p:
                break
            n = bymap.get(p)
            if n is not None:
                f = n.get("f") or []
                if "clk" in f and "hidden" not in f:
                    return n
            p = p.rsplit("/", 1)[0]
        return None

    async def click(self, node, why=""):
        """点击一个节点：路径 → 文字 → 坐标，三级兜底，任一级 applied 就算成功。"""
        ui = await self.dump()
        bymap = {n.get("p"): n for n in ui.get("nodes") or []}
        cur = bymap.get(node.get("p")) or node          # 拿同一界面的新副本
        target = self.clickable(cur, bymap) or cur
        applied = False
        err = None

        r = await self.c.call("ui.act", {"action": "click", "spec": {"path": target.get("p")}}, timeout=30)
        if r.get("ok"):
            applied = bool((r.get("data") or {}).get("applied"))
        else:
            err = r.get("error")
        if not applied and self.text(cur):
            r2 = await self.c.call("ui.act", {"action": "click", "spec": {"text": self.text(cur)}}, timeout=30)
            if r2.get("ok"):
                applied = bool((r2.get("data") or {}).get("applied"))
            else:
                err = err or r2.get("error")
        how = "节点"
        if not applied:
            b = cur.get("b") or []
            if len(b) == 4:
                x, y = (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
                r3 = await self.c.call("ui.gesture", {"spec": {"type": "tap", "x": x, "y": y}}, timeout=30)
                if r3.get("ok"):
                    applied = bool((r3.get("data") or {}).get("ok"))
                    how = f"坐标({x},{y})"
        log(f"   · 点了「{why or self.text(cur) or '节点'}」 applied={applied} via {how}")
        if not applied:
            raise RuntimeError(f"点击失败（{why or self.text(cur)}）：{err}")

    async def back(self):
        await self.c.call("ui.global", {"name": "back"}, timeout=30)

    async def scroll_once(self):
        """优先让无障碍对「可滚动容器」发 scroll_forward，没有容器再按坐标滑。"""
        ui = await self.dump()
        cands = [n for n in self.nodes(ui) if "scr" in self.flags(n)]
        if cands:
            cands.sort(key=lambda n: -((n.get("b") or [0, 0, 0, 0])[3]))
            r = await self.c.call(
                "ui.act", {"action": "scroll_forward", "spec": {"path": cands[0].get("p")}}, timeout=30
            )
            d = (r.get("data") or {}) if r.get("ok") else {}
            if d.get("applied"):
                await asyncio.sleep(0.5)
                return True
        if not self.screen:
            return False
        w, h = self.screen[0], self.screen[1]
        g = {"type": "swipe", "x1": w // 2, "y1": int(h * 0.72), "x2": w // 2, "y2": int(h * 0.38), "duration": 300}
        r = await self.c.call("ui.gesture", {"spec": g}, timeout=30)
        d = (r.get("data") or {}) if r.get("ok") else {}
        await asyncio.sleep(0.5)
        return bool(d.get("ok"))

    async def sys_get(self, key, ns="global"):
        r = await self.c.call("sys.get", {"ns": ns, "key": key}, timeout=30)
        if not r.get("ok"):
            raise RuntimeError("sys.get 失败（手机端 App 是否已更新到带 sys.get 的版本？）：" + str(r.get("error")))
        return r["data"].get("value")

    async def phone_ip(self):
        if self.ip:
            return self.ip
        r = await self.c.call("info", {}, timeout=30)
        if not r.get("ok"):
            raise RuntimeError("读 catphone info 失败：" + str(r.get("error")))
        raw = r["data"].get("ip") or ""
        wlan = None
        for part in raw.split(","):
            if part.startswith("wlan") and "=" in part:
                wlan = part.split("=", 1)[1]
        if not wlan:
            m = IPPORT.search(raw) or re.search(r"(\d{1,3}(?:\.\d{1,3}){3})", raw)
            wlan = m.group(1) if m else None
        if not wlan:
            raise RuntimeError("拿不到手机 IP（catphone info.ip = " + raw + "）")
        return wlan

    # ---------------- 主流程 ----------------
    async def run(self):
        info = (await self.c.call("info", {}, timeout=30)).get("data") or {}
        log(f"手机 : {info.get('manufacturer')} {info.get('model')} (Android {info.get('android')})")
        if not info.get("accessibility"):
            raise RuntimeError("catphone 无障碍服务没开，读屏/点击都用不了——先去系统设置里打开它")
        ip = await self.phone_ip()
        log(f"IP   : {ip}")

        log("1) 直达无线调试页（SubSettings + show_fragment，一步跳进 Fragment）")
        if not await self.open_wireless_page():
            log("   直达没成功，退回「开发者选项 → 滚列表 → 无线调试」老路")
            if not await self.navigate_by_dev_options():
                raise RuntimeError("没能进入无线调试页（Fragment 类名或开发者选项列表结构可能变了）")

        state = await self.sys_get("adb_wifi_enabled")
        log(f"   当前 adb_wifi_enabled = {state}")
        if self.dry_run:
            log("--dry-run：只到这一步，不动开关")
            return 0

        log("2) 确保无线调试是开着的")
        await self.ensure_on(state)
        log("   无线调试已开")

        log("3) 读主端口并连接")
        port = await self.main_port()
        if not port:
            raise RuntimeError("无线调试页上读不到「IP 地址和端口」")
        log(f"   主端口 : {ip}:{port}")
        ok = await self.connect(f"{ip}:{port}")
        if not ok and not self.no_pair:
            log("4) 连不上，走配对码")
            pair = await self.pair_flow(ip, exclude=port)
            if pair:
                port = pair["main_port"] or port
                ok = await self.connect(f"{ip}:{port}")
        if not ok:
            raise RuntimeError(f"adb 还是连不上 {ip}:{port}（可以让用户看一眼手机屏幕上的状态）")
        log(f"✅ 已连上 {ip}:{port}")
        return 0

    async def open_wireless_page(self):
        """一步跳到无线调试页：SubSettings 认 AOSP 的 show_fragment 参数。

        页面标志物是「使用配对码配对设备」——无线调试关着时这行也在（置灰），所以能当锚点。
        """
        r = await self.c.call(
            "intent.start",
            {"cls": SUB_SETTINGS, "extras": {SHOW_FRAGMENT: WLD_FRAGMENT}},
            timeout=30,
        )
        if not r.get("ok"):
            log("   intent.start 失败：" + str(r.get("error")))
            return False
        if not await self.wait_text("使用配对码配对设备", pkg=PKG, timeout=8, contains=True):
            return False
        log("   到了无线调试页")
        return True

    async def navigate_by_dev_options(self):
        """兜底：走「开发者选项 → 滚列表 → 点无线调试」，直达失败时才用。"""
        r = await self.c.call("intent.start", {"action": DEV_SETTINGS}, timeout=30)
        if not r.get("ok"):
            log("   开发者选项跳转失败：" + str(r.get("error")))
            return False
        if not await self.wait_text("开发者选项", pkg=PKG, timeout=10):
            return False
        ui = await self.dump()
        for n in self.nodes(ui, PKG):
            if self.text(n).strip() == "开启开发者选项" and "chk" in self.flags(n):
                if "ckd" not in self.flags(n):
                    await self.click(n, "开启开发者选项")
                    ok = await self.wait_text("确定", pkg=PKG, timeout=4)
                    if ok:
                        await self.click(ok, "确定")
                    await asyncio.sleep(1.0)
                break
        for _ in range(14):
            ui = await self.dump()
            if self.find_text(ui, "使用配对码配对设备", pkg=PKG, contains=True):
                return True
            row = self.find_text(ui, "无线调试", pkg=PKG)
            if row is not None:
                await self.click(row, "无线调试")
                await asyncio.sleep(1.0)
                ui2 = await self.dump()
                if self.find_text(ui2, "使用配对码配对设备", pkg=PKG, contains=True):
                    return True
            if not await self.scroll_once():
                break
        return False

    async def ensure_on(self, state=None):
        """把无线调试开关打开；用 sys.get 复核，不靠界面文字猜。"""
        if state is None:
            state = await self.sys_get("adb_wifi_enabled")
        if state == "1":
            return True
        ui = await self.dump()
        sw = None
        for n in self.nodes(ui, PKG):
            label = (n.get("c") or "") + self.text(n)
            if "Switch" in (n.get("l") or "") and "无线调试" in label:
                sw = n
                break
        if sw is None:                      # 换一种绑法：跟「无线调试」文字同一行的可勾选控件
            target = self.find_text(ui, "无线调试", pkg=PKG)
            if target is not None:
                ty = target.get("b") or [0, 0, 0, 0]
                tyc = (ty[1] + ty[3]) / 2
                best = None
                for n in self.nodes(ui, PKG):
                    if "chk" not in self.flags(n):
                        continue
                    b = n.get("b") or [0, 0, 0, 0]
                    d = abs((b[1] + b[3]) / 2 - tyc)
                    if best is None or d < best[0]:
                        best = (d, n)
                if best:
                    sw = best[1]
        if sw is None:
            raise RuntimeError("无线调试页上找不到开关节点")
        if "ckd" in self.flags(sw):
            return True
        await self.click(sw, "无线调试开关")
        end = asyncio.get_event_loop().time() + 10
        while asyncio.get_event_loop().time() < end:
            if await self.sys_get("adb_wifi_enabled") == "1":
                return True
            await asyncio.sleep(0.5)
        raise RuntimeError("点了开关但 adb_wifi_enabled 还是 " + str(await self.sys_get("adb_wifi_enabled")))

    async def main_port(self):
        for _ in range(10):
            ui = await self.dump()
            hits = []
            for n in self.nodes(ui, "com.android.settings"):
                for m in IPPORT.finditer(self.text(n)):
                    hits.append(int(m.group(2)))
            if hits:
                return hits[-1]
            await asyncio.sleep(0.5)
        return None

    async def connect(self, addr):
        code, out = adb(f"connect {addr}")
        out = out.strip()
        first = out.splitlines()[-1] if out else ""
        good = ("connected to" in out) and ("failed" not in out.lower())
        log(f"   adb connect {addr} → {first}")
        if not good:
            return False
        # 真校验：devices 里得是 device 状态，别只看 connect 的嘴
        code, out = adb("devices")
        for line in out.splitlines():
            if line.startswith(addr) and "\tdevice" in line:
                return True
        log("   devices 里还没出现它，等一下再看")
        for _ in range(6):
            await asyncio.sleep(0.7)
            code, out = adb("devices")
            for line in out.splitlines():
                if line.startswith(addr) and "\tdevice" in line:
                    return True
        return False

    async def pair_flow(self, ip, exclude=None):
        ui = await self.dump()
        node = self.find_text(ui, "使用配对码配对设备", pkg="com.android.settings", contains=True)
        if node is None:
            log("   页面上没有「使用配对码配对设备」入口")
            return None
        await self.click(node, "使用配对码配对设备")
        if not await self.wait_text("WLAN 配对码", pkg="com.android.settings", timeout=8, contains=True):
            log("   没等到配对弹窗")
            return None
        await asyncio.sleep(0.5)
        ui = await self.dump()
        code = None
        pair_port = None
        for n in self.nodes(ui, "com.android.settings"):
            t = self.text(n)
            m = CODE6.match(t)
            if m and code is None:
                code = m.group(1)
            for m2 in IPPORT.finditer(t):
                p = int(m2.group(2))
                if p != exclude:
                    pair_port = p
        if not code or not pair_port:
            log(f"   配对弹窗里读不全：code={code} port={pair_port}")
            return None
        log(f"   读屏拿到 配对码 {code} / 配对端口 {pair_port}")
        rc, out = adb(f"pair {ip}:{pair_port} {code}")
        log("   " + (out.strip().splitlines()[-1] if out.strip() else f"adb pair rc={rc}"))
        if "Successfully paired" not in out:
            await self.back()
            return None
        await self.back()  # 关掉弹窗
        await asyncio.sleep(1.0)
        mp = await self.main_port()
        log(f"   配对成功，主端口 {mp}")
        return {"code": code, "pair_port": pair_port, "main_port": mp}


async def run_with(cli, argv):
    no_pair = "--no-pair" in argv
    dry = "--dry-run" in argv
    ip = None
    if "--ip" in argv:
        i = argv.index("--ip")
        if i + 1 < len(argv):
            ip = argv[i + 1]
    if "--dev" in argv:
        i = argv.index("--dev")
        if i + 1 < len(argv):
            os.environ["CATPHONE_DEV"] = argv[i + 1]
            cli.dev = argv[i + 1]
    try:
        return await Flow(cli, no_pair=no_pair, dry_run=dry, ip=ip).run()
    except RuntimeError as e:
        log("err=" + str(e))
        return 1


async def main(argv):
    async with websockets.connect(ADDR, max_size=MAX, ping_interval=None) as ws:
        return await run_with(Cli(ws), argv)


if __name__ == "__main__":
    sys.exit(asyncio.run(main(sys.argv[1:])))
