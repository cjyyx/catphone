# catphone —— 主机远程读写手机

手机装一个 App，主机通过它像 adb 一样操作手机：整盘文件读写、应用管理、shell、相机、录音、短信、联系人、剪贴板。
通信全程 **App 主动连出**（主机不需要能反向连手机），TLS + 证书 pinning + Bearer token。

---

## 核心功能

给主机上的 AI 用的。AI 拿 CLI 或 WebSocket 就能操作手机，等于一套不用 adb 的 adb。

### 1. 主机 AI 接管手机

手机装 App，主机跑服务端，App 连上来之后 AI 就能用一条命令操作手机。

```bash
python3 catphone_cli.py devices        # 谁在线
python3 catphone_cli.py info           # 机型、电量、IP
python3 catphone_cli.py sh "df -h"     # 跑 shell
python3 catphone_cli.py ls /sdcard     # 文件
python3 catphone_cli.py apps           # 应用列表
```

不需要 adb，不需要手机和主机在同一局域网（App 主动往外连）。

### 2. 自动操作手机

无障碍读屏 + 点节点 + 坐标手势 + 截屏，AI 自己看界面、自己点。

```bash
python3 catphone_cli.py ui                       # 读当前屏幕（带 w2/3 节点路径）
python3 catphone_cli.py ui click --path w2/3     # 精确点某个节点
python3 catphone_cli.py ui click --text 微信      # 按文字点
python3 catphone_cli.py ui tap 540 1200          # 节点点不到时按坐标点
python3 catphone_cli.py shot                     # 截屏看画面
```

### 3. 自动开 adb

无线调试关着、adb 掉线也能自己救回来：无障碍跳到无线调试页 → 开开关 → 读配对码 → 配对 → 连上。

```bash
python3 catphone_cli.py quickadb            # 全自动
python3 catphone_cli.py quickadb --dry-run  # 只跳页面看状态，不动开关
```

### 4. 自动记录通知

每条通知全字段进本地库：标题、正文、多行消息、图标、应用、时间。能查能筛，能按规则拦掉不要的。

```bash
python3 catphone_cli.py notif              # 最近 50 条
python3 catphone_cli.py notif query --q 组会
python3 catphone_cli.py notif stats        # 各 App 条数排行
```

### 5. 定时锁机

设多个时段，到点自动锁屏。每段独立间隔，跨天也行。

```bash
python3 catphone_cli.py lock set --on --windows "12:00-13:30@20,23:00-07:00@180"
python3 catphone_cli.py lock status
```

### 6. 自动开发新功能并推送安装

主机上的 AI 改代码 → 构建 APK → 推到手机 → 拉起安装器。

```bash
python3 catphone_cli.py put app.apk /sdcard/Download/app.apk
python3 catphone_cli.py install /sdcard/Download/app.apk
```

没有 root 的机器上安装那一步要人在屏幕上点一下确认，其余全自动。

---

## 一、怎么装（HyperOS 必做）

1. 把 `catphone.apk` 传到手机安装（本机可 `adb install`）
2. 打开 App，填 **主机地址** `https://<主机IP>:7788`（构建时可预填，见「六、构建」）和 **连接密钥**，点「保存并连接」
3. 依次点亮 App 里的 1~5 号按钮：

| 按钮 | 作用 | 不做的后果 |
|---|---|---|
| 1. 运行时权限 | 相机/录音/短信/联系人/存储/通知 | 相机录音直接报 SecurityException |
| 2. 所有文件访问 | 整盘读写 | 只能看自己目录 |
| 3. 通知使用权 | 读别的 App 的通知 | `notify.list` 空 |
| 4. 显示在其他应用上层 | **后台拉起拍照 Activity 的通行证** | 拍照/录音永远超时 |
| 5. 省电策略「无限制」 | **灭屏不掉线** | **灭屏约 20 秒后被系统冻结断连** |
| 6. 关掉本 App 的通知 | 通知栏彻底看不到 | **App 会自动做**（见下） |
| 7. 授予设备管理器（「锁定」页按钮） | 定时锁定能锁屏 | `lockNow()` 直接 SecurityException，时段内锁不了 |
| 8. **无障碍服务**（「设置 → 无障碍 → catphone」打开） | 读屏文字、节点操作、**截屏**、坐标手势全靠它 | 这四类命令直接报「无障碍服务未连接」 |

> ⚠️ **无障碍的第 8 项不是可选项**：`ui / screen / shot / ui tap` 全部依赖它。
> 覆盖升级（同签名覆盖安装）会让 App 进程重启、无障碍服务自动重绑，
> **实测新属性直接生效、不用手动关开**（2026-12-10 在 Android 16 上验过）。
> 只有在系统没重绑、仍缓存旧 service info 时才报「没有截屏能力」，
> 那种情况下去「设置 → 无障碍 → catphone」关掉再打开一次。

> 🔕 **常驻通知已默认隐藏**：App 启动时会用 `revokeSelfPermissionOnKill` 自动撤掉自己的通知权限。
> 没有通知权限时前台服务仍然成立（实测 Android 16 `isForeground=true`、连接正常），
> 只是系统不再渲染那张卡片。所以装完打开一次 App，锁屏和通知栏都不会再有 catphone。
> 想恢复显示就去系统设置里重新打开通知权限。

> ⚠️ 第 5 项是小米专属的墙：`deviceidle` 白名单、standby bucket=active、WakeLock 全压不住，
> adb 也改不动，只能手动在「设置 → 应用 → catphone → 省电策略」里选「无限制」。
> 不设也能用，但只在你点亮屏幕时在线。

装完后在主机上验：

```bash
cd ~/work/catphone/server
./start.sh          # 起服务（已注册 systemd user 开机自启：catphone.service）
python3 catphone_cli.py devices
```

> 🔁 **已开机自启**（systemd user unit `catphone.service`，`WantedBy=default.target` + linger 已开）：
> 主机开机即起、不需要登录、挂了 5 秒自动重启。
> 控制：`systemctl --user {status|restart|stop} catphone.service`，不用再跑 `start.sh`。
> 服务端跑在专用 venv `server/.venv`（`websockets==15.0.1`）——
> 不要改回系统 `/usr/bin/python3`（没有 websockets），也别依赖 PATH 里的 `python3`（那是 Hermes 自建 venv，会随升级换路径）。

---

## 二、架构（重写版）

```
MainActivity        配置界面：地址/密钥、权限引导、状态
Shutter             透明 Activity：唯一能合法用相机/录音的地方
AgentService        前台服务：一条 WebSocket，收命令→转 Ops→回结果；收发文件
Ops                 命令落地层：文件/应用/shell/短信/相机…
Http                OkHttp + 内置证书 pinning（只信打包进去那张自签证书）
server/             Python：WebSocket 服务端 + CLI + 回归测试
```

职责切得很硬：**Service 只管连接和调度，命令都在独立线程池里跑**，单条命令卡死拖不垮连接。

### 三条铁律（踩坑换来的，改代码前先读）

1. **主线程零文件 IO** —— 主线程一旦卡在 `open()` 上，Handler 就再也不调度，表现为「连接莫名卡死」。
   日志和状态全丢给后台单线程。
2. **不调 `Log.i`/`Log.w`** —— HyperOS 后台限流时 `Log.i` 会阻塞在 native 锁上，直接钉死主线程。
3. **心跳必须自己数** —— TCP 半开时 OkHttp 不回调 `onFailure`，`ws` 引用还非空，`connect()` 一看非空就直接
   return，于是永远不重连。所以 15 秒一次检查：90 秒没收到主机任何帧就主动 `cancel()` 重来。

### 相机/录音为什么要绕 Activity

Android 14+ 禁止后台进程访问相机和麦克风，切 FGS 类型会被
`the app must be in the eligible state` 打回；直接从服务里 `startActivity` 又会被
`Background activity launch blocked (BAL_BLOCK)` 拦掉。
唯一合法路径：**1×1 透明悬浮窗（证明应用有可见窗口）→ 拉起透明 Activity → 在 Activity 里拍**。
所以第 4 项权限必须给。

---

## 三、命令

```bash
cd ~/work/catphone/server
python3 catphone_cli.py devices            # 谁在线
python3 catphone_cli.py ls /sdcard         # 列目录
python3 catphone_cli.py cat /sdcard/x.txt # 读文件
python3 catphone_cli.py get /sdcard/a.jpg ~/a.jpg
python3 catphone_cli.py put ~/b.txt /sdcard/b.txt
python3 catphone_cli.py rm /sdcard/x      # 删除（递归）
python3 catphone_cli.py mkdir /sdcard/new
python3 catphone_cli.py mv A B ; cp A B
python3 catphone_cli.py find /sdcard '*.jpg'
python3 catphone_cli.py apps               # 应用列表
python3 catphone_cli.py start <pkg> ; stop <pkg> ; uninstall <pkg>
python3 catphone_cli.py sh "id -u"         # 执行 shell
python3 catphone_cli.py info               # 机型和电池
python3 catphone_cli.py notif              # 通知缓存
python3 catphone_cli.py photo [front|back] # 拍照
python3 catphone_cli.py rec 5              # 录音 N 秒
python3 catphone_cli.py sms ; contacts ; calllog ; clip
python3 catphone_cli.py shot [路径] --width 720     # 截屏（无障碍自带，无弹窗授权）
python3 catphone_cli.py ui tap 540 1200             # 坐标点击（无节点可点时用）
python3 catphone_cli.py ui swipe 540 1600 540 600   # 坐标滑动
python3 catphone_cli.py ui pinch 540 1200 2.0       # 双指放大（倍率 <1 = 捏合缩小）
python3 catphone_cli.py intent start <action> [--data U] [--pkg P] [--cls C] [--extra k=v] [--flag NAME]
python3 catphone_cli.py intent resolve <action>     # 只解析不启动：看谁接这个 action
python3 catphone_cli.py settings get [global|secure|system] <key>   # 只读一条设置
python3 catphone_cli.py quickadb                    # 无障碍开无线调试 → adb 连上（不需要事先有 adb）
```

`python3 test_all.py` 跑 16 项回归。

---

## 三之一、截屏与坐标手势（v3）

补齐两件「原来只能靠 adb」的事：**看见像素**、**按坐标操作**。

### 截屏：无障碍自带，不需要 MediaProjection

```bash
python3 catphone_cli.py shot                       # 存到当前目录 shot_时间.jpg
python3 catphone_cli.py shot ~/p.jpg --width 720   # 缩到 720 宽，省流量
python3 catphone_cli.py shot --quality 95          # JPEG 质量（默认 80）
```

- 走 `AccessibilityService.takeScreenshot()`（**Android 11 / API 30 起**），
  **没有授权弹窗**，也不需要 adb / shell / root。
  旧注释里「截图要 MediaProjection 每次授权」那条结论已作废。
- 图片在手机内存里压成 JPEG 直接走 WebSocket 回来，**不落手机盘**。
- 前置：无障碍服务开着，且 `accessibility_service.xml` 里 `canTakeScreenshot="true"`（已配）。
- 覆盖升级后无障碍会自动重绑、属性直接生效（2026-12-10 实测，Android 16 上没手动关开就能截）。
  只有在系统缓存旧 service info 时才报「没有截屏能力」，那时去「设置 → 无障碍 → catphone」关掉再打开一次。
- 改代码别踩这个坑：`takeScreenshot` 回调给的是包着 `HardwareBuffer` 的
  `Config.HARDWARE` 位图，**这种位图不能直接 `compress()`**，必须先 `copy(ARGB_8888)`。

### 精确定位：`--path` 与 `--class`（同名元素不再点错）

`ui` 输出的每一行现在都带**节点路径**：

```
[*  ][w2/3 home] Chrome
[    ][w2/4 home] X
```

`w2/3` = 第 2 个窗口 root 下的第 3 个子节点。把这个路径直接喂给动作：

```bash
python3 catphone_cli.py ui click --path w2/3              # 精确定位，不管屏幕上还有几个同名
python3 catphone_cli.py ui click --path w2/3 --text 微信   # 附带校验：对不上就报错、不点
python3 catphone_cli.py ui click --class android.widget.TextView --text Telegram
```

- **`--path` 是绝对位置，最稳**：一屏里好几个「确定」「更多」时，`--text` 只能告诉你「命中 N 个」，
  再按 `--index` 猜；列表一滚动、插进一条广告，index 就漂了。
- **代价：path 只在当次界面有效**。界面一变就得重新 `ui` dump。
  所以强烈建议**带上校验条件**（`--text` / `--id` / `--desc` / `--class`）：
  路径指到的节点对不上时直接报「界面结构可能变了，重新 dump 再试」，**不会误点**。
- `--class` 可以单独当匹配条件用（等价于按控件类型找），常与 `--text`/`--contains` 组合缩小范围。
- 机制参考：ARC MCP 的节点定位也是靠「节点 id + 子索引路径」而不是文字匹配——文字会重名，路径不会。

### 坐标手势：节点打不到的地方用

```bash
python3 catphone_cli.py ui tap 540 1200            # 点一下（默认 60ms）
python3 catphone_cli.py ui swipe 540 1600 540 600  # 从下往上滑，300ms
python3 catphone_cli.py ui pinch 540 1200 2.0      # 以 (540,1200) 为中心双指张开 2 倍
```

- 走 `dispatchGesture`，**API 24+ 全支持**，不需要额外权限。但 XML 里**必须**有
  `android:canPerformGestures="true"`（API 30+）：少了它，`dispatchGesture` 返回 true、
  回调却永远不来，命令只会「超时」而屏幕毫无变化——2026-12-10 实测就是这个原因，不是代码写错。
- 坐标自动夹到屏幕范围内；`scale > 1` 是张开（放大），`< 1` 是捏合（缩小）。
- 什么时候用它：游戏、画布、自绘控件、WebView 局部这些**没有可点节点**的界面。
  这时 `ui click --text ...` 会「命中 0 个」，只能按坐标打。
- 手势会被其他触摸打断（返回「手势被系统取消」），别在人在操作手机时跑。

---

## 三半、通知历史库（v2.9：全字段 + 无上限）

App 把收到的每条通知**全部字段**落进本地 SQLite（`notify.db`），主机不需要读文件，直接走 WebSocket 查。

**不设条数上限，也不做 prune** —— 存储写满就丢新条，不做任何保护（按设计）。
单条记录包含：

| 类 | 字段 |
|---|---|
| 基本 | `ts` 时间、`pkg` 包名、`app` 应用名、`nid`、`tag`、`key` |
| 文本 | `title`、`text`、`big`（bigText）、`sub`、`info`、`summary`、`ticker` |
| 多行 | `text_lines`（InboxStyle / MessagingStyle 的所有行）、`messages`（会话 JSON：发送者+时间+内容） |
| 通知属性 | `channel`、`group_key`、`sort_key`、`category`、`number`、`color`、`flags`、`defaults`、`priority`、`visibility`、`ongoing`、`clearable`、`sound`、`vibrate`、`actions`（按钮标题） |
| 进度 | `progress`、`progress_max` |
| 图标 | `icon_small` / `icon_large`（WebP 压缩后的 BLOB，96px / 256px） |
| 其它 | `extras_json`（已知字段之外的 extras 文本快照）、`noise`（噪音标记，见下） |

> 🔗 **点击跳转的真相**：`contentIntent` 是 PendingIntent，本质是 system_server 里的一张凭证，
> 而它的 parcel 里带的是 **Binder 引用**（IIntentSender）。`Parcel.marshall()` 遇到 Binder 会直接抛
> `RuntimeException: Tried to marshall a Parcel that contains objects (binders or FDs)` —— 实测确认，
> 所以 **PendingIntent 无法落库**（`raw` 列对绝大多数通知都是空的，只有不含 Binder 的少数能存下）。
>
> 实际做法：App 在内存里攥住最近 300 条通知的 contentIntent，点按时直接 `send()` ——
> 只要 catphone 进程还活着，就能精确跳回原页面；进程重启、或原 App 重启导致凭证失效时，
> 点按会直接提示「无法精确跳转」，**不做「启动该 App」的兜底**。
>
> v2.9 起 `raw` 列不再写入（那条路对带 Binder 的通知 100% 失败，还白付一次异常构造的时间）。

**噪音标记 `noise`**（只影响筛选显示，数据照记）两条规则：
1. 标题/正文含「正在运行」「在后台运行」「点按即可了解详情」的系统占位通知；
2. **同一个 key 在 10 秒内被推 ≥3 次** —— 倒计时、进度条这类高频刷新。

```bash
python3 catphone_cli.py notif                 # 最近 50 条
python3 catphone_cli.py notif 200             # 最近 200 条
python3 catphone_cli.py notif stats           # 总数 + 各 App 排行 + 最早/最近时间
python3 catphone_cli.py notif status          # 诊断：授权了吗、listener 绑上了吗、收到几条
python3 catphone_cli.py notif query --q 组会   # 关键字（标题/正文/多行/应用名）
python3 catphone_cli.py notif query --pkg com.tencent.mm --limit 20
python3 catphone_cli.py notif query --since "2026-11-05 14:00"
python3 catphone_cli.py notif clear           # 清空
```

App 内的「通知」页支持：**每行显示应用图标**、点按精确跳转、以及筛选（按 App / 时间范围 / 关键字 / 隐藏系统噪音），分页每次 200 条。

> ⚠️ **`notif status` 显示「系统授权 True 但 listener绑定 False」时收不到任何通知**。
> MIUI 上覆盖安装或 adb 改名单后系统不会自动重新绑定，App 打开时会自己调
> `requestRebind()` 修好；如果还没绑上，去设置页把「通知使用权」关掉再开一次。

界面分四页（底部 tab 切换）：**主界面**（连接状态/权限/通知条数）、
**通知**（历史列表，可刷新/清空）、**锁定**（定时锁定设置）、**设置**（地址密钥 + 全部权限引导）。

---

## 三半二、定时锁定

「锁定」页可以设**多个时段**（例如午休 12:00–13:30 + 夜里 23:00–07:00），每段独立支持跨天；
开始和结束选成同一时刻表示全天。**任一时段命中就锁**，区间是半开的（结束那一刻本身不算在内）。

- **按时间节点锁，不轮询**：每段从开始起每隔 interval 一个锁屏时刻（12:00-13:30@5分钟 → 12:00、12:05、…、13:25），
  取所有段里最近的一个节点，`postDelayed` 直接睡到那一刻再锁
- **每段有自己的间隔**（≥5 秒，在每段的编辑弹窗里填）：午休段 5 分钟一次、深夜段 3 分钟一次都可以
- 命中多段时（时段重叠）节点取最近的；间隔互不干扰
- **灭屏/已锁就跳过这个节点**，等下一个；亮屏不解锁也不触发锁（锁只由节点决定）
- 服务重启（装包、被系统杀掉拉回）只重排节点、**不会立刻锁一次**；只有「立即检查一次」按钮是立刻判
- 需要设备管理器授权（只申请 force-lock 一项，不设密码、不清数据）；未授权时检查会明确报「锁不了」，不假装成功
- 检查任务挂在常驻前台服务上，所以「省电策略=无限制」要保持，否则进程被冻结时不会到点锁
- 改完设置会立刻让服务重排节拍（发 `lock_kick`），不用等下一轮
- 授权设备管理器后，卸载本 App 前要先去设置里取消激活

```bash
python3 catphone_cli.py lock status                                    # 授权 / 每段时段与间隔 / 当前节拍 / 上次结果
python3 catphone_cli.py lock check                                     # 立即查一次（会真锁屏）
python3 catphone_cli.py lock set --on --windows "12:00-13:30@20,23:00-07:00@180"
python3 catphone_cli.py lock set --off                                 # 只改开关，时段与间隔保留
python3 catphone_cli.py lock set --interval 45                         # 只把所有段改成同一间隔
```

---

## 三之三、跳任意界面 + 快速 adb（v4）

两块新东西，都是为了让「手机上没好 adb 的时候」还能把手机弄回来。

### 1. `intent.start`：通用跳转

不像 `start <包名>` 只能拉起首页，这个把 Intent 全透传：`action` / `data` / `pkg` / `cls` / `category`
/ `extras` / `flags`（还有 `dry:true` 只解析不启动，用来确认某个组件/action 有没有接收者）。

```bash
python3 catphone_cli.py intent start android.settings.WIFI_SETTINGS
python3 catphone_cli.py intent start --cls com.android.settings/.SubSettings \
        --extra ":settings:show_fragment=com.android.settings.development.WirelessDebuggingFragment"
python3 catphone_cli.py intent resolve --data "package:com.tencent.mm"
```

**Fragment 页也能直达（关键发现）**：`dumpsys package com.android.settings` 里查不到「无线调试」，
因为它不是 Activity 而是 `com.android.settings.development.WirelessDebuggingFragment`。
但 Settings 的 `SubSettings` 认 AOSP 的 `:settings:show_fragment` 参数，所以一条 intent 就能跳进去，
不用「开发者选项 → 滚十几屏 → 点无线调试」。小米 HyperOS 实测可用。

### 2. `quickadb`：从「无线调试关着、adb 掉线」到「adb 连上」

无线调试一关（重启手机 / 手动关 / 配对过期），主机就没有 adb；而打开它只能点界面 —— 死锁。
catphone 的无障碍是独立的带外通道，所以整条链路成立：

1. `intent.start` 直达无线调试 Fragment 页（失败才退回「开发者选项 + 滚列表」老路）
2. `sys.get global adb_wifi_enabled` 看状态；没开就点那个 `android.widget.Switch`，点完再复核一次
3. 读屏抓「IP 地址和端口」的主端口 → `adb connect` → 用 `adb devices` 校验真的是 `device`
4. 连不上且未禁配对：点「使用配对码配对设备」→ 读 6 位码 + 配对端口 → `adb pair` → 返回重读主端口 → 再连

```bash
cd ~/work/catphone/server
.venv/bin/python3 quick_adb.py                # 全流程
.venv/bin/python3 quick_adb.py --dry-run      # 只跳到页面报状态，不动开关
.venv/bin/python3 quick_adb.py --no-pair      # 只连，不去点配对码
.venv/bin/python3 quick_adb.py --ip 192.168.1.50 --dev <设备名>
# 或：python3 catphone_cli.py quickadb（同一个东西）
```

退出码 0 = 已连上；1 = 失败，末行 `err=` 说明卡在哪一步（不会乱点）。

**抗脆设计**：点击走「节点路径 → 文字 → 坐标」三级兜底；滚动优先对可滚动容器发 `scroll_forward`，
没有容器才按坐标滑；`path` 过期就重新 dump 按文字重新定位；开关状态一律用 `sys.get` 复核，
不信界面文字（避免把「已开」当「没开」重复点，把开关又点关掉）。

**已知边界**：配对码只存在于界面弹窗里，所以配对那步必须靠无障碍读屏；Flutter/自绘界面读不到节点时
这条路会失败（报 err），只能靠坐标手势或人手动点。

---

## 四、已知限制（如实）

| 项 | 状态 |
|---|---|
| 灭屏在线 | **需要手动设「无限制」**；否则灭屏约 20 秒被 MIUI 冻结。唤醒后几秒自动重连 |
| 后台读短信/联系人/通话/剪贴板 | Android 15/16 硬限制，必须 App 在前台，命令会直接返回提示 |
| 超大文件 | 下发到手机的文件在内存里攒完再落盘，几百 MB 以上要留意 |
| 录音/拍照 | 需要屏幕亮着且权限给全 |
| 截屏（shot） | 需要 **Android 11+** 且无障碍服务开着；升级安装后要**关掉再打开一次**无障碍才生效 |
| 坐标手势（ui tap/swipe/pinch） | 只按坐标打，不认控件；被真人触摸打断会返回「被系统取消」 |
| 定时锁定 | 靠设备管理器的 force-lock；检查任务挂在常驻前台服务上，进程被系统冻结/杀掉时不会到点锁 |

---

## 五、安全

- 服务端只监听 7788，`Bearer token` 在 `~/.secrets/catphone_token`
- 证书自签 10 年，SAN 由 `./gen_cert.sh <主机IP>` 生成（含该 IP 与 `127.0.0.1`）；APK 里 pin 死这张证书，不信任系统 CA
- 服务端已开机自启（systemd user unit `catphone.service`），要停用 `systemctl --user stop catphone.service`

---

## 六、构建（Gradle）

### 构建前配置（不进仓库）

签名口令和默认主机地址都不写死在代码里，从 `android/local.properties` 读（这个文件已被 `.gitignore` 挡住）：

```properties
sdk.dir=/你的/android-sdk
catphone.storePassword=keystore 口令
catphone.keyPassword=key 口令
catphone.defaultBase=https://<主机IP>:7788    # 可选：App 首次打开预填这个地址
```

也可以用环境变量 `CATPHONE_STORE_PASSWORD` / `CATPHONE_KEY_PASSWORD` / `CATPHONE_DEFAULT_BASE`。

没配 `defaultBase` 也能构建，App 装好后在设置页手填地址；没配口令的话签出来是空签名，覆盖升级会失败。

```bash
cd ~/work/catphone/android
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
~/opt/gradle-8.7/bin/gradle assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

- AGP 8.5.2 / Gradle 8.7 / compileSdk 34 / minSdk 24 / JDK 17
- 依赖走 Maven（`com.squareup.okhttp3:okhttp:3.14.9`），不再手动往 `libs/` 扔 jar
- **目录布局沿用老结构**（`java/`、`res/`、`assets/`、`AndroidManifest.xml` 都在 `android/` 根下），
  靠 `app/build.gradle` 里的 `sourceSets` 指过去，没有搬文件
- 证书由 `copyCert` task 在 `preBuild` 自动从 `server/certs/server.crt` 同步到 `assets/`，别手改副本
- **签名必须沿用 `catphone.keystore`**（SHA-256 `8368eddf…`），换钥匙会导致已装 App 无法覆盖升级
- `build.sh.legacy` 是旧的 aapt2/javac/d8 手写链，仅留作对照，不要再用来出包

