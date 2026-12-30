#!/usr/bin/env bash
# 仅构建历史 Studio 前端。旧版 task-assistant 后端已移除。
# 用法: study/studio/build-studio.sh
set -euo pipefail
cd "$(dirname "$0")"

# 兼容 nvm 环境：非交互 shell 里 npm 可能不在 PATH，按版本目录探测。
NPM_BIN="$(command -v npm || true)"
if [ -z "$NPM_BIN" ]; then
  for CANDIDATE in "$HOME"/.nvm/versions/node/*/bin/npm; do
    if [ -x "$CANDIDATE" ]; then
      export PATH="$(dirname "$CANDIDATE"):$PATH"
      NPM_BIN="$CANDIDATE"
      break
    fi
  done
fi
if [ -z "$NPM_BIN" ]; then
  echo "错误: 找不到 npm，请先安装 Node.js" >&2
  exit 1
fi

"$NPM_BIN" ci
"$NPM_BIN" run build
