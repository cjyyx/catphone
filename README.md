# catphone

手机装一个 App，主机上就能像 adb 一样操作它。

给 AI 用的：AI 拿一条命令就能读屏、点按钮、跑 shell、读写文件、看通知。
不用插线，手机主动连主机，主机不需要能连回手机。

---

## 能干什么

| 能力 | 说明 |
|---|---|
| 操作界面 | 读屏文字、按节点或坐标点击、滑动、截屏 |
| 文件与应用 | 整盘读写、安装卸载启停、执行 shell |
| 消息 | 通知全字段入库、短信、联系人、通话记录、剪贴板 |
| 拍照录音 | 前后摄拍照、麦克风录音 |
| 救回 adb | 无线调试被关了也能自动打开并配对连上 |
| 定时锁屏 | 多个时段，到点自动锁 |
| 自己更新自己 | AI 改代码 → 构建 APK → 推到手机安装（无 root 时最后一步要人在屏幕上点确认） |

## 装

**手机**：装 `catphone.apk` → 填主机地址和连接密钥 → 按 App 里的清单把权限点完。

两项必须开，不开就用不了：

- **无障碍服务**（设置 → 无障碍 → catphone）：读屏、点屏幕、截屏全靠它
- **省电策略「无限制」**（设置 → 应用 → catphone → 省电策略）：不开的话灭屏约 20 秒就掉线

**主机**：

```bash
cd ~/work/catphone/server
./start.sh
python3 catphone_cli.py devices
```

服务已注册开机自启，平时不用管。

## 用

```bash
python3 catphone_cli.py sh "df -h"           # 跑命令
python3 catphone_cli.py ui                   # 看当前屏幕
python3 catphone_cli.py ui click --text 微信   # 点按钮
python3 catphone_cli.py shot                 # 截屏
```

全部命令、参数、返回值和踩坑记录在 **[docs/commands.md](docs/commands.md)**。

## 注意

- 灭屏掉线是系统行为：省电策略设「无限制」才稳，唤醒后几秒也会自己重连
- 后台读短信、联系人、剪贴板：Android 15/16 要求 App 在前台，否则直接返回提示
- 截屏要 Android 11+；坐标手势只按坐标打，不认控件
- 定时锁挂在常驻服务上，进程被系统杀掉时不会到点锁

## 安全

- TLS 自签证书 + App 内 pin，不认系统 CA；换主机 IP 要重生成证书并重打包 App
- Bearer token 鉴权，存在 `~/.secrets/catphone_token`
- 7788 给手机连（局域网可达），7789 只监听本机
- 没有「一键清空」：删通知只能按规则，先干跑计数再确认

## 构建

```bash
cd android
~/opt/gradle-8.7/bin/gradle assembleRelease
```

签名口令和默认主机地址从 `android/local.properties` 读，不进仓库，配置项见 [docs/commands.md](docs/commands.md)。

## 目录

```
android/   手机 App（Java）
server/    主机服务端 + CLI（Python）
docs/      详细文档
```
