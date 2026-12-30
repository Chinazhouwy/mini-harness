#!/usr/bin/env bash
set -euo pipefail

# 将本地构建好的 MiniHarness feishubot 部署到 tenchCloud（解包 + 云端 AppCDS 训练 + 零冲突切换）
HOST="${1:-tenchCloud}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
JAR="$REPO_ROOT/app/feishubot/target/feishubot-0.1.0.jar"

if [[ ! -f "$JAR" ]]; then
  echo "找不到打包产物: $JAR，请先执行 mvn -o clean verify" >&2
  exit 1
fi

echo "[1/4] 上传 JAR 与 systemd 单元模板到 $HOST ..."
ssh "$HOST" "mkdir -p /opt/miniharness-feishubot-staging"
scp "$JAR" "$HOST:/opt/miniharness-feishubot-staging/feishubot-0.1.0.jar"
scp "$SCRIPT_DIR/miniharness-feishubot.service" "$HOST:/etc/systemd/system/miniharness-feishubot.service"

echo "[2/4] 在云端解包并按最终路径训练 AppCDS（离线模式，绝不连飞书）..."
ssh "$HOST" 'bash -s' <<'REMOTE'
set -euo pipefail
JAVA21=/usr/lib/jvm/jre-21-konajdk/bin/java
rm -rf /opt/miniharness-feishubot.new
mkdir -p /opt/miniharness-feishubot.new
"$JAVA21" -Djarmode=tools -jar /opt/miniharness-feishubot-staging/feishubot-0.1.0.jar extract --destination /opt/miniharness-feishubot.new
systemctl stop miniharness-feishubot.service 2>/dev/null || true
rm -rf /opt/miniharness-feishubot.old
if [[ -d /opt/miniharness-feishubot ]]; then mv /opt/miniharness-feishubot /opt/miniharness-feishubot.old; fi
mv /opt/miniharness-feishubot.new /opt/miniharness-feishubot
# 必须在最终固定路径下训练 AppCDS，否则运行期路径不匹配会导致归档失效
TRAIN_TMP=$(mktemp -d /tmp/mh-cds-train.XXXXXX)
trap 'rm -rf "$TRAIN_TMP"' EXIT
FEISHU_APP_ID=cli_cds_only FEISHU_APP_SECRET=cds_only \
  MINIHARNESS_API_KEY=sk-cds MINIHARNESS_BASE_URL=http://127.0.0.1:1 MINIHARNESS_MODEL=cds \
  "$JAVA21" -Xms64m -Xmx256m -XX:MaxMetaspaceSize=160m -XX:+UseSerialGC -XX:ActiveProcessorCount=2 \
  -Dspring.context.exit=onRefresh \
  -Dminiharness.home="$TRAIN_TMP" \
  -XX:ArchiveClassesAtExit=/opt/miniharness-feishubot/application.jsa \
  -jar /opt/miniharness-feishubot/feishubot-0.1.0.jar \
  --feishu.ws.enabled=false --server.port=18089 --feishu.db.path="$TRAIN_TMP/train.db" >/dev/null 2>&1 || true
ls -lh /opt/miniharness-feishubot/application.jsa
chown -R root:quant-feishu /opt/miniharness-feishubot
chmod -R a+rX /opt/miniharness-feishubot
rm -rf /opt/miniharness-feishubot-staging
REMOTE

echo "[3/4] 原子切换飞书长连接：先停 quant-feishu.service 再启 miniharness-feishubot.service ..."
ssh "$HOST" 'bash -s' <<'REMOTE'
set -euo pipefail
systemctl daemon-reload
systemctl disable --now quant-feishu.service 2>/dev/null || true
systemctl enable --now miniharness-feishubot.service
sleep 3
systemctl status miniharness-feishubot.service --no-pager -l
REMOTE

echo "[4/4] 检查本地监控接口与内存占用 ..."
ssh "$HOST" "curl -sf 'http://127.0.0.1:8080/api/events?limit=5' | head -c 300; echo"
