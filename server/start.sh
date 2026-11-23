#!/usr/bin/env bash
# catphone 服务由 systemd user unit 托管（catphone.service，已注册开机自启）
# 手动控制：systemctl --user {start|stop|restart|status} catphone.service
set -uo pipefail
cd "$(dirname "$0")"
PY="$PWD/.venv/bin/python3"
if systemctl --user is-active --quiet catphone.service 2>/dev/null; then
  echo "catphone.service 已经在跑了（PID $(systemctl --user show -p MainPID --value catphone.service)）"
else
  systemctl --user start catphone.service && echo "已通过 systemctl 启动"
  sleep 1.2
fi
echo "--- 端口 ---"
ss -ltn | grep 7788 || echo "端口没在监听，看 server.log"
echo "--- token ---"
cat ~/.secrets/catphone_token
echo "--- 在线设备 ---"
"$PY" catphone_cli.py devices
