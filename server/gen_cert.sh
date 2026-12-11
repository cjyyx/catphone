#!/usr/bin/env bash
# 生成 catphone 自签证书（App 内 pin 这张证书；10 年有效）
# 用法：./gen_cert.sh <主机IP>     或用 CATPHONE_HOST_IP 传
#   不传主机 IP 时只含回环 + localhost；那样 App 只能连 127.0.0.1，换网要重生成并重打包
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p certs
IP1="${1:-${CATPHONE_HOST_IP:-}}"
SAN="IP:127.0.0.1,DNS:localhost,DNS:catphone.lan"
[ -n "$IP1" ] && SAN="IP:${IP1},${SAN}"
openssl req -x509 -newkey rsa:2048 -nodes -days 3650 \
  -keyout certs/server.key -out certs/server.crt \
  -subj "/CN=catphone" \
  -addext "subjectAltName=${SAN}" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=digitalSignature,keyEncipherment,keyCertSign" 2>/dev/null
chmod 600 certs/server.key
echo "证书已生成："
openssl x509 -in certs/server.crt -noout -subject -dates -ext subjectAltName
