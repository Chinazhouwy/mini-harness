#!/usr/bin/env bash
set -euo pipefail

# P1-4 安全发布与自动回滚脚本：
# 1. 本地校验产物与 Git 版本/SHA256 摘要
# 2. 云端先备份现有配置、数据库与当前可用版本（不停止原服务）
# 3. 在独立版本目录 /opt/miniharness-feishubot/releases/<rel> 准备新版、校验脚本与 systemd 单元、严格训练 AppCDS（不忽略错误）
# 4. 原子切换 /opt/miniharness-feishubot/current 软链（确保唯一飞书 WS），执行多维健康检查
# 5. 若任一健康检查失败，自动回滚软链与 systemd 单元并验证旧服恢复正常

HOST="${1:-tenchCloud}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
JAR="$REPO_ROOT/app/feishubot/target/feishubot-0.1.0.jar"

if [[ ! -f "$JAR" ]]; then
  echo "找不到打包产物: $JAR，请先执行 mvn -o clean verify" >&2
  exit 1
fi

GIT_SHA="$(git -C "$REPO_ROOT" rev-parse --short HEAD 2>/dev/null || echo 'nogit')"
JAR_SHA256="$(shasum -a 256 "$JAR" | awk '{print $1}')"
RELEASE_ID="${GIT_SHA}-$(date +%Y%m%d%H%M%S)"
echo "[1/6] 本地产物核验：git=${GIT_SHA} release=${RELEASE_ID} sha256=${JAR_SHA256:0:16}..."

echo "[2/6] 云端备份现网配置、数据库与当前版本（原服务保持运行）..."
ssh -o BatchMode=yes "$HOST" "RELEASE_ID='$RELEASE_ID' bash -s" <<'REMOTE_BACKUP'
set -euo pipefail
BK="/var/backups/miniharness/${RELEASE_ID}"
mkdir -p "$BK/units" "$BK/research-panel"
for u in miniharness-feishubot.service quant-inspect.socket quant-inspect@.service quant-sandbox.socket quant-sandbox@.service quant-research-save.socket quant-research-save@.service; do
  [[ -f "/etc/systemd/system/$u" ]] && cp -a "/etc/systemd/system/$u" "$BK/units/"
done
[[ -f /opt/quantlab/research-panel/research/control.py ]] && cp -a /opt/quantlab/research-panel/research/control.py "$BK/research-panel/"
[[ -f /opt/quantlab/research-panel/src/arena/web_assets/js/research.js ]] && cp -a /opt/quantlab/research-panel/src/arena/web_assets/js/research.js "$BK/research-panel/"
if [[ -f /var/lib/miniharness-feishubot/data/miniharness.db ]]; then
  python3 -c "import sqlite3; src=sqlite3.connect('/var/lib/miniharness-feishubot/data/miniharness.db'); dst=sqlite3.connect('$BK/miniharness.db'); src.backup(dst); dst.close(); src.close()"
fi
# 兼容旧扁平目录迁移至 releases/current 结构（零停机准备）
mkdir -p /opt/miniharness-feishubot-releases
if [[ -d /opt/miniharness-feishubot && ! -L /opt/miniharness-feishubot ]]; then
  cp -a /opt/miniharness-feishubot "/opt/miniharness-feishubot-releases/legacy-${RELEASE_ID}"
fi
mkdir -p "/opt/miniharness-feishubot-staging/${RELEASE_ID}/scripts" "/opt/miniharness-feishubot-staging/${RELEASE_ID}/units"
echo "备份完成: $BK"
REMOTE_BACKUP

echo "[3/6] 上传新版 JAR、隔离脚本与 systemd 单元至暂存目录 ..."
scp "$JAR" "$HOST:/opt/miniharness-feishubot-staging/${RELEASE_ID}/feishubot-0.1.0.jar"
scp "$SCRIPT_DIR/scripts/quant_inspect.py" "$SCRIPT_DIR/scripts/quant_sandbox.py" "$SCRIPT_DIR/scripts/quant_research_save.py" \
  "$HOST:/opt/miniharness-feishubot-staging/${RELEASE_ID}/scripts/"
scp "$SCRIPT_DIR/miniharness-feishubot.service" \
  "$SCRIPT_DIR/quant-inspect.socket" "$SCRIPT_DIR/quant-inspect@.service" \
  "$SCRIPT_DIR/quant-sandbox.socket" "$SCRIPT_DIR/quant-sandbox@.service" \
  "$SCRIPT_DIR/quant-research-save.socket" "$SCRIPT_DIR/quant-research-save@.service" \
  "$HOST:/opt/miniharness-feishubot-staging/${RELEASE_ID}/units/"

echo "[4/6] 在独立发布目录解包、校验脚本/权限并记录产物摘要（原服务仍在线）..."
ssh -o BatchMode=yes "$HOST" "RELEASE_ID='$RELEASE_ID' EXPECTED_SHA='$JAR_SHA256' bash -s" <<'REMOTE_PREPARE'
set -euo pipefail
JAVA21=/usr/lib/jvm/jre-21-konajdk/bin/java
PY_VENV=/opt/quantlab/research-v1/.venv/bin/python
STAGE="/opt/miniharness-feishubot-staging/${RELEASE_ID}"
REL="/opt/miniharness-feishubot-releases/${RELEASE_ID}"

ACTUAL_SHA="$(sha256sum "$STAGE/feishubot-0.1.0.jar" | awk '{print $1}')"
if [[ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]]; then
  echo "JAR SHA256 校验失败: expected=$EXPECTED_SHA actual=$ACTUAL_SHA" >&2
  exit 1
fi
rm -rf "$REL"
mkdir -p "$REL/scripts"
"$JAVA21" -Djarmode=tools -jar "$STAGE/feishubot-0.1.0.jar" extract --destination "$REL"
cp "$STAGE/scripts/"*.py "$REL/scripts/"
chmod 0555 "$REL/scripts/"*.py
"$PY_VENV" -m py_compile "$REL/scripts/quant_inspect.py" "$REL/scripts/quant_sandbox.py" "$REL/scripts/quant_research_save.py"
printf 'release=%s\njar_sha256=%s\n' "$RELEASE_ID" "$ACTUAL_SHA" > "$REL/RELEASE_MANIFEST.txt"
chown -R root:quant-feishu "$REL"
chmod -R a+rX "$REL"
REMOTE_PREPARE

echo "[5/6] 切换发布目录、严格训练 AppCDS、启用隔离套接字并执行健康检查（失败自动回滚）..."
ssh -o BatchMode=yes "$HOST" "RELEASE_ID='$RELEASE_ID' bash -s" <<'REMOTE_SWITCH'
set -euo pipefail
JAVA21=/usr/lib/jvm/jre-21-konajdk/bin/java
STAGE="/opt/miniharness-feishubot-staging/${RELEASE_ID}"
REL="/opt/miniharness-feishubot-releases/${RELEASE_ID}"
BK="/var/backups/miniharness/${RELEASE_ID}"
PREV_TARGET=""
if [[ -L /opt/miniharness-feishubot ]]; then
  PREV_TARGET="$(readlink -f /opt/miniharness-feishubot)"
elif [[ -d /opt/miniharness-feishubot ]]; then
  PREV_TARGET="/opt/miniharness-feishubot-releases/legacy-${RELEASE_ID}"
fi

rollback() {
  echo "!!! 检测到新版本部署或健康检查失败，开始自动回滚到 ${PREV_TARGET:-legacy} !!!" >&2
  systemctl stop miniharness-feishubot.service 2>/dev/null || true
  if [[ -n "$PREV_TARGET" && -d "$PREV_TARGET" ]]; then
    ln -sfn "$PREV_TARGET" /opt/miniharness-feishubot.rollback
    mv -Tf /opt/miniharness-feishubot.rollback /opt/miniharness-feishubot
  fi
  if [[ -f "$BK/units/miniharness-feishubot.service" ]]; then
    cp -a "$BK/units/miniharness-feishubot.service" /etc/systemd/system/miniharness-feishubot.service
  fi
  systemctl daemon-reload
  systemctl start miniharness-feishubot.service
  sleep 4
  if systemctl is-active --quiet miniharness-feishubot.service && curl -sf 'http://127.0.0.1:8080/api/events?limit=1' >/dev/null; then
    echo ">>> 自动回滚成功，原服务已恢复健康运行 <<<" >&2
  else
    echo "!!! 自动回滚后健康检查仍异常，请立即人工核查 journalctl -u miniharness-feishubot !!!" >&2
  fi
  exit 1
}
trap rollback ERR

# 确保唯一飞书接收端：先停旧 Python 接收端（若存在）与旧 Java 服务
systemctl disable --now quant-feishu.service 2>/dev/null || true
systemctl stop miniharness-feishubot.service 2>/dev/null || true

# 将 /opt/miniharness-feishubot 原子切换为指向新版本目录的软链接
if [[ -d /opt/miniharness-feishubot && ! -L /opt/miniharness-feishubot ]]; then
  rm -rf /opt/miniharness-feishubot
fi
ln -sfn "$REL" /opt/miniharness-feishubot.next
mv -Tf /opt/miniharness-feishubot.next /opt/miniharness-feishubot

# 在最终固定路径 /opt/miniharness-feishubot 下严格训练 AppCDS（不静默忽略失败）
TRAIN_TMP="$(mktemp -d /tmp/mh-cds-train.XXXXXX)"
FEISHU_APP_ID=cli_cds_only FEISHU_APP_SECRET=cds_only \
  MINIHARNESS_API_KEY=sk-cds MINIHARNESS_BASE_URL=http://127.0.0.1:1 MINIHARNESS_MODEL=cds \
  "$JAVA21" -Xms64m -Xmx256m -XX:MaxMetaspaceSize=160m -XX:+UseSerialGC -XX:ActiveProcessorCount=2 \
  -Dspring.context.exit=onRefresh \
  -Dminiharness.home="$TRAIN_TMP" \
  -XX:ArchiveClassesAtExit=/opt/miniharness-feishubot/application.jsa \
  -jar /opt/miniharness-feishubot/feishubot-0.1.0.jar \
  --feishu.ws.enabled=false --feishu.reminder.enabled=false --server.port=18089 --feishu.db.path="$TRAIN_TMP/train.db"
rm -rf "$TRAIN_TMP"
test -s /opt/miniharness-feishubot/application.jsa
chown root:quant-feishu /opt/miniharness-feishubot/application.jsa
chmod 0444 /opt/miniharness-feishubot/application.jsa

# 安装并校验 systemd 单元
cp "$STAGE/units/"* /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now quant-inspect.socket quant-sandbox.socket quant-research-save.socket
systemctl enable --now miniharness-feishubot.service

# 健康检查（最多等待 20 秒）
OK=0
for _ in $(seq 1 20); do
  if systemctl is-active --quiet miniharness-feishubot.service \
     && systemctl is-active --quiet quant-inspect.socket \
     && systemctl is-active --quiet quant-sandbox.socket \
     && systemctl is-active --quiet quant-research-save.socket \
     && curl -sf 'http://127.0.0.1:8080/api/events?limit=1' >/dev/null; then
    OK=1
    break
  fi
  sleep 1
done
if [[ "$OK" -ne 1 ]]; then
  echo "新版本健康检查超时未通过" >&2
  false
fi

# 确认唯一飞书连接与模型配置为 OpenCode Go
if systemctl is-active --quiet quant-feishu.service; then
  echo "错误：检测到 quant-feishu.service 仍在运行，违反唯一飞书连接红线" >&2
  false
fi
journalctl -u miniharness-feishubot.service --since "2 minutes ago" --no-pager | grep -q "provider=opencode_go"
journalctl -u miniharness-feishubot.service --since "2 minutes ago" --no-pager | grep -q "model=deepseek-v4.1-flash-fast"

trap - ERR
rm -rf "$STAGE"
echo "健康检查通过！当前激活版本: $(readlink -f /opt/miniharness-feishubot)"
REMOTE_SWITCH

echo "[6/6] 打印线上运行状态与内存占用 ..."
ssh -o BatchMode=yes "$HOST" "systemctl status quant-inspect.socket quant-sandbox.socket quant-research-save.socket miniharness-feishubot.service --no-pager -l | head -n 65"
