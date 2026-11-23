# catphone —— 主机读写手机（加密、App 主动连）

用户的手机 装一个 App，主机（主机 `<主机IP>`）就能像 adb 一样
列目录、读文件、写文件、删文件、拉大文件、跑 shell、看应用列表、拍照、录音。

## 一、装 App（3 步）

1. 把 `catphone.apk` 传到手机 上装好（WebUI 里下载 / 微信发给自己都行）。
2. 打开 **catphone**，填两样东西：
   - 主机地址：`https://<主机IP>:7788`（已经在里面预填好了）
   - 连接密钥：`<REDACTED-见 ~/.secrets/catphone_token>`
3. 从上往下把 4 个按钮点一遍（缺一个就少一块能力）：

| 按钮 | 作用 | 不点的后果 |
|---|---|---|
| 1. 申请运行时权限 | 存储、相机、录音、短信、联系人、通知 | 拍照/录音/短信全失败 |
| 2. 所有文件访问 | 整机文件读写（MANAGE_EXTERNAL_STORAGE）跳系统设置页，开关打开 | 只能读自己目录 |
| 3. 通知使用权 | 读手机上的通知 | `notify.list` 空 |
| 4. 显示在其他应用上层 | 让 App 在后台也保持前台状态，否则后台文件操作会被系统冻住 | 后台命令偶发卡住 |

最后点 **「保存并连接」**。屏幕上显示「已连接 https://<主机IP>:7788」就好了。

> 小米/澎湃额外建议：设置 → 应用管理 → catphone → 省电策略改成**无限制**，
> 自启动打开。这两项只能手点，adb 改不了。

## 二、主机侧开服务

```bash
cd ~/webui_work/catphone/server
./start.sh            # 后台起服务，日志在 server.log
python3 catphone_cli.py devices     # 看手机连上没有
```

**不做开机自启**（按用户规矩，要用的时候手动起）。

## 三、怎么用（主机上）

```bash
cd ~/webui_work/catphone/server
alias cp="python3 catphone_cli.py"

cp devices                       # 谁在线
cp info                          # 型号/电池/存储/IP
cp ls /sdcard                    # 列目录
cp ls /sdcard/DCIM/Camera        # 列相册
cp cat /sdcard/note.txt          # 读小文件（<3MB）
cp get /sdcard/DCIM/Camera/a.jpg ./a.jpg    # 拉任意大小文件回主机
cp put ./local.txt /sdcard/x.txt            # 从主机写进手机
cp rm /sdcard/x.jpg              # 删文件
cp rm /sdcard/dir --recursive    # 删目录
cp mkdir /sdcard/newdir
cp mv /sdcard/a /sdcard/b
cp cp /sdcard/a /sdcard/b
cp find /sdcard -name .jpg --max 50         # 找文件
cp sh "df -h /sdcard; pm list packages | head"   # 跑 shell（App 权限）
cp apps --third-party            # 已装应用
cp start com.tencent.mm          # 启动某个 App
cp stop com.tencent.mm
cp photo back                    # 后摄拍照 -> 手机 DCIM/catphone/
cp photo front
cp rec 10                        # 录 10 秒音 -> Recordings/catphone/
cp notif                         # 已收到的通知
cp sms --limit 20                # 短信（要在手机上把 App 打开着）
cp contacts / cp calllog         # 联系人 / 通话记录（同上）
cp clip                          # 读剪贴板（同上）
cp clip 要写的内容                # 写剪贴板
```

## 四、通信与加密（用户问的双工怎么做的）

- **传输**：HTTPS + TLS1.2 起，自签证书，App 里**只信打包进去的那张证书**（pinning），
  系统 CA 一律不认；再叠一层 `Authorization: Bearer <token>` 鉴权。
- **方向**：全程 **App 主动连主机**，主机不需要能反向连手机。
  手机在校网里换了 IP、走 NAT 都不影响，主机只认"谁先来报到"。
- **双工**：短轮询。App 每秒 `GET /poll`，有命令立刻返回；命令执行完 `POST /post` 回结果。
  大文件走 `GET/POST /blob` 流式双向。
  （最初用长轮询，实测长连接卡一次就把 worker 线程堵死，换成短轮询 + 8 秒超时后才稳。）
- **客户端库**：OkHttp（成熟库），不再手搓 socket。

## 五、已知限制（都是 Android 平台限制，不是 bug）

1. **短信 / 联系人 / 通话记录 / 读剪贴板：只在前台可用。**
   Android 15/16 对后台 App 访问这些数据是"直接挂起调用线程"（不报错，就是卡住），
   一卡会把整个 App 的 binder 线程池吃光。所以后台会直接回一句
   「在后台被 Android 系统限制，先把 catphone 打开到前台再执行」。
   → 用这几个功能时，先把手机上 catphone 开着。
2. **手机重启后要重新打开一次 App**。前台服务不会自己复活（没做开机自启）。
3. **密集连发几十条文件命令后可能卡住**：副机（note12turbo / Android 16）压测时
   偶发，卡住后 App 里 90 秒看门狗会自愈，或者手机上重开一次 App。
   一条条慢慢用没碰到过。
4. **非 root 装不了别的 App 到手机上静默安装**：`install` 会拉起系统安装器，要手点确认。
5. **卸载别的 App** 同样会弹系统确认框。

## 六、文件都在哪

```
~/webui_work/catphone/
  server/
    catphone_server.py   服务端（TLS + 会话 + 命令队列 + blob 通道）
    catphone_cli.py      主机侧命令行（catphone 的 adb）
    test_all.py          18 项功能回归测试
    gen_cert.sh          重新生成证书（换了校网 IP 才需要）
    certs/               server.crt / server.key
    store/               inbox（主机->手机暂存）/ outbox（手机->主机暂存）
    start.sh             手动起服务
  android/
    build.sh             一键出 APK（aapt2 + javac + d8 + apksigner，含 OkHttp）
    libs/                okhttp-3.14.9.jar / okio-1.17.5.jar
    java/com/cjy/catphone/
      MainActivity    界面：地址/密钥/4 个权限按钮
      AgentService    前台服务：连主机、轮询、执行、看门狗
      Http            OkHttp + 证书 pinning
      Ops             命令落地（文件/应用/shell/相机/录音/短信…）
      Cam / Mic / Sms 相机 / 录音 / 通信录
      NotiListener    通知读取
      ApkProvider     APK 以 content:// 交给系统安装器
```

## 七、换 IP / 换手机怎么办

- 主机校网 IP 变了：改 App 里「主机地址」，同时 `./gen_cert.sh <新IP>` 重新生成证书
  **然后必须重新打包 APK**（证书是打进包里的）。或者干脆用 App 里的地址输入框即可，
  证书校的是"是不是这张证书"，不校 IP。
- token 在哪：`~/.secrets/catphone_token`
