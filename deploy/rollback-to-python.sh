#!/usr/bin/env bash
set -euo pipefail
HOST="${1:-tenchCloud}"
ssh "$HOST" 'bash -s' <<'REMOTE'
set -euo pipefail
systemctl disable --now miniharness-feishubot.service 2>/dev/null || true
systemctl enable --now quant-feishu.service
sleep 2
systemctl status quant-feishu.service --no-pager -l
REMOTE
