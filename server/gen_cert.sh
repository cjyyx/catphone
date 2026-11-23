#!/usr/bin/env bash
# 生成 catphone 自签证书（App 内 pin 这张证书；10 年有效）
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p certs
IP1="${1:-<主机IP>}"
openssl req -x509 -newkey rsa:2048 -nodes -days 3650 \
  -keyout certs/server.key -out certs/server.crt \
  -subj "/CN=catphone" \
  -addext "subjectAltName=IP:${IP1},IP:<热点网关>,IP:127.0.0.1,DNS:localhost,DNS:catphone.lan" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=digitalSignature,keyEncipherment,keyCertSign" 2>/dev/null
chmod 600 certs/server.key
echo "证书已生成："
openssl x509 -in certs/server.crt -noout -subject -dates -ext subjectAltName
