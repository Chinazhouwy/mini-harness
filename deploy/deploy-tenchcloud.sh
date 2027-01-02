#!/usr/bin/env bash
set -euo pipefail

# P1-6 联合安全发布与完整自动回滚脚本（MiniHarness + my-quant 研究引擎/策略管理页）
# 特性：
# 1. 本地校验产物与双仓库 Git 版本 / SHA-256 摘要
# 2. 云端先备份现有配置、所有 socket/service 原启停状态、my-quant 四份生产文件、SQLite 数据库与当前可用版本
# 3. 独立版本目录解包、脚本语法与权限校验，严格训练 AppCDS（不忽略错误）
# 4. 原子切换软链并联合部署 my-quant 四份文件，保证全程唯一飞书接收端
# 5. 按本次新进程 InvocationID 核验 OpenCode Go 模型、飞书 WS、SQLite、三大套接字真实往返与 /api/research
# 6. 任一校验失败自动完整回滚 Java、systemd 单元、原启停状态及 my-quant 四份文件，并复验旧服健康

HOST="${1:-tenchCloud}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
MY_QUANT_ROOT="${MY_QUANT_ROOT:-/Users/chinazhouwy/Documents/ChatGPT/股票基金/my-quant}"
JAR="$REPO_ROOT/app/feishubot/target/feishubot-0.1.0.jar"
ALLOW_DIRTY="${ALLOW_DIRTY:-0}"

for f in \
  "$JAR" \
  "$MY_QUANT_ROOT/research/control.py" \
  "$MY_QUANT_ROOT/research/ideas.py" \
  "$MY_QUANT_ROOT/research/chat_agent.py" \
  "$MY_QUANT_ROOT/src/arena/web_assets/js/research.js"; do
  if [[ ! -f "$f" ]]; then
    echo "缺少发布文件: $f" >&2
    exit 1
  fi
done

if [[ "$ALLOW_DIRTY" != "1" ]]; then
  if [[ -n "$(git -C "$REPO_ROOT" status --porcelain --untracked-files=no)" ]]; then
    echo "拒绝发布：MiniHarness 工作区存在未提交改动，无法以 HEAD 精确复现部署产物（如需演练请显式传 ALLOW_DIRTY=1）" >&2
    exit 1
  fi
  if [[ -n "$(git -C "$MY_QUANT_ROOT" status --porcelain -- research/control.py research/ideas.py research/chat_agent.py src/arena/web_assets/js/research.js)" ]]; then
    echo "拒绝发布：my-quant 目标部署文件存在未提交或未追踪改动，无法以 HEAD 精确复现部署产物（如需演练请显式传 ALLOW_DIRTY=1）" >&2
    exit 1
  fi
fi

MH_SHA="$(git -C "$REPO_ROOT" rev-parse --short HEAD 2>/dev/null || echo 'nogit')"
MQ_SHA="$(git -C "$MY_QUANT_ROOT" rev-parse --short HEAD 2>/dev/null || echo 'nogit')"
JAR_SHA256="$(shasum -a 256 "$JAR" | awk '{print $1}')"
RELEASE_ID="${MH_SHA}-$(date +%Y%m%d%H%M%S)"
echo "[1/6] 本地产物核验：miniharness=${MH_SHA} my-quant=${MQ_SHA} release=${RELEASE_ID} jar_sha256=${JAR_SHA256:0:16}..."

echo "[2/6] 云端完整备份（配置、原启停态、my-quant 四文件、SQLite、当前可用版本；原服务保持在线）..."
ssh -o BatchMode=yes "$HOST" "RELEASE_ID='$RELEASE_ID' bash -s" <<'REMOTE_BACKUP'
set -euo pipefail
BK="/var/backups/miniharness/${RELEASE_ID}"
umask 077
mkdir -p "$BK/units" "$BK/research-panel" "$BK/research-v1"

UNITS=(
  miniharness-feishubot.service
  portfolio-marks.service portfolio-marks.timer
  quant-gemini.socket quant-gemini@.service
  quant-study.socket quant-study@.service
  quant-inspect.socket quant-inspect@.service
  quant-sandbox.socket quant-sandbox@.service
  quant-research-save.socket quant-research-save@.service
)
: > "$BK/unit_states.txt"
for u in "${UNITS[@]}"; do
  existed=0
  [[ -f "/etc/systemd/system/$u" ]] && { existed=1; cp -a "/etc/systemd/system/$u" "$BK/units/"; }
  active="$(systemctl is-active "$u" 2>/dev/null || true)"
  enabled="$(systemctl is-enabled "$u" 2>/dev/null || true)"
  printf '%s|%s|%s|%s\n' "$u" "$existed" "${active:-inactive}" "${enabled:-disabled}" >> "$BK/unit_states.txt"
done

[[ -f /opt/quantlab/research-panel/research/control.py ]] && cp -a /opt/quantlab/research-panel/research/control.py "$BK/research-panel/"
[[ -f /opt/quantlab/research-panel/src/arena/web_assets/js/research.js ]] && cp -a /opt/quantlab/research-panel/src/arena/web_assets/js/research.js "$BK/research-panel/"
[[ -f /opt/quantlab/research-v1/research/ideas.py ]] && cp -a /opt/quantlab/research-v1/research/ideas.py "$BK/research-v1/"
[[ -f /opt/quantlab/research-v1/research/chat_agent.py ]] && cp -a /opt/quantlab/research-v1/research/chat_agent.py "$BK/research-v1/"

for db in miniharness.db portfolio.db; do
  if [[ -f /var/lib/miniharness-feishubot/data/$db ]]; then
    python3 -c "import sqlite3; src=sqlite3.connect('/var/lib/miniharness-feishubot/data/$db'); dst=sqlite3.connect('$BK/$db'); src.backup(dst); dst.close(); src.close()"
  fi
done
umask 022
mkdir -p /opt/miniharness-feishubot-releases
if [[ -d /opt/miniharness-feishubot && ! -L /opt/miniharness-feishubot ]]; then
  cp -a /opt/miniharness-feishubot "/opt/miniharness-feishubot-releases/legacy-${RELEASE_ID}"
fi
mkdir -p "/opt/miniharness-feishubot-staging/${RELEASE_ID}/scripts" \
         "/opt/miniharness-feishubot-staging/${RELEASE_ID}/units" \
         "/opt/miniharness-feishubot-staging/${RELEASE_ID}/myquant"
echo "备份完成: $BK"
REMOTE_BACKUP

echo "[3/6] 上传新版 JAR、隔离脚本、systemd 单元及 my-quant 四份研究/管理页文件 ..."
scp "$JAR" "$HOST:/opt/miniharness-feishubot-staging/${RELEASE_ID}/feishubot-0.1.0.jar"
scp "$SCRIPT_DIR/scripts/quant_gemini.py" "$SCRIPT_DIR/scripts/portfolio_marks.py" "$SCRIPT_DIR/scripts/quant_study.py" "$SCRIPT_DIR/scripts/study_runner.py" "$SCRIPT_DIR/scripts/quant_inspect.py" "$SCRIPT_DIR/scripts/quant_sandbox.py" "$SCRIPT_DIR/scripts/quant_research_save.py" \
  "$HOST:/opt/miniharness-feishubot-staging/${RELEASE_ID}/scripts/"
scp "$SCRIPT_DIR/quant-gemini.socket" "$SCRIPT_DIR/quant-gemini@.service" "$SCRIPT_DIR/portfolio-marks.timer" "$SCRIPT_DIR/portfolio-marks.service" "$SCRIPT_DIR/quant-study.socket" "$SCRIPT_DIR/quant-study@.service" "$SCRIPT_DIR/miniharness-feishubot.service" \
  "$SCRIPT_DIR/quant-inspect.socket" "$SCRIPT_DIR/quant-inspect@.service" \
  "$SCRIPT_DIR/quant-sandbox.socket" "$SCRIPT_DIR/quant-sandbox@.service" \
  "$SCRIPT_DIR/quant-research-save.socket" "$SCRIPT_DIR/quant-research-save@.service" \
  "$HOST:/opt/miniharness-feishubot-staging/${RELEASE_ID}/units/"
scp "$MY_QUANT_ROOT/research/control.py" "$MY_QUANT_ROOT/research/ideas.py" \
    "$MY_QUANT_ROOT/research/chat_agent.py" "$MY_QUANT_ROOT/src/arena/web_assets/js/research.js" \
  "$HOST:/opt/miniharness-feishubot-staging/${RELEASE_ID}/myquant/"

echo "[4/6] 在独立发布目录解包并校验摘要、Python 语法与权限（原服务仍在线）..."
ssh -o BatchMode=yes "$HOST" "RELEASE_ID='$RELEASE_ID' EXPECTED_SHA='$JAR_SHA256' MH_SHA='$MH_SHA' MQ_SHA='$MQ_SHA' bash -s" <<'REMOTE_PREPARE'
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
"$JAVA21" -Djarmode=tools -jar "$STAGE/feishubot-0.1.0.jar" extract --destination "$REL"
mkdir -p "$REL/scripts"
cp "$STAGE/scripts/"*.py "$REL/scripts/"
chmod 0555 "$REL/scripts/"*.py
"$PY_VENV" -m py_compile \
  "$REL/scripts/quant_gemini.py" "$REL/scripts/quant_study.py" "$REL/scripts/study_runner.py" "$REL/scripts/quant_inspect.py" \
  "$REL/scripts/portfolio_marks.py" \
  "$REL/scripts/quant_sandbox.py" \
  "$REL/scripts/quant_research_save.py" \
  "$STAGE/myquant/control.py" \
  "$STAGE/myquant/ideas.py" \
  "$STAGE/myquant/chat_agent.py"

{
  echo "release=$RELEASE_ID"
  echo "miniharness_git=$MH_SHA"
  echo "myquant_git=$MQ_SHA"
  echo "jar_sha256=$ACTUAL_SHA"
  sha256sum "$REL/scripts/"*.py "$STAGE/myquant/"*.py "$STAGE/myquant/research.js"
} > "$REL/RELEASE_MANIFEST.txt"
chown -R root:quant-feishu "$REL"
chmod -R a+rX "$REL"
REMOTE_PREPARE

echo "[5/6] 切换发布目录、联合更新 my-quant 面板、严格训练 AppCDS 并执行本次实例健康检查（失败自动完整回滚）..."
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
  trap - ERR
  echo "!!! 检测到发布或健康检查失败，执行完整自动回滚（Java + systemd 原启停态 + my-quant 四文件）!!!" >&2
  systemctl stop miniharness-feishubot.service 2>/dev/null || true
  if [[ ( -L /opt/miniharness-feishubot || ! -e /opt/miniharness-feishubot ) && -n "$PREV_TARGET" && -d "$PREV_TARGET" ]]; then
    ln -sfn "$PREV_TARGET" /opt/miniharness-feishubot.rollback
    mv -Tf /opt/miniharness-feishubot.rollback /opt/miniharness-feishubot
  fi
  # 恢复 my-quant 四份文件
  [[ -f "$BK/research-panel/control.py" ]] && cp -a "$BK/research-panel/control.py" /opt/quantlab/research-panel/research/control.py
  [[ -f "$BK/research-panel/research.js" ]] && cp -a "$BK/research-panel/research.js" /opt/quantlab/research-panel/src/arena/web_assets/js/research.js
  [[ -f "$BK/research-v1/ideas.py" ]] && cp -a "$BK/research-v1/ideas.py" /opt/quantlab/research-v1/research/ideas.py
  [[ -f "$BK/research-v1/chat_agent.py" ]] && cp -a "$BK/research-v1/chat_agent.py" /opt/quantlab/research-v1/research/chat_agent.py
  # 精确恢复全部 systemd 单元与原启停状态
  while IFS='|' read -r unit existed active enabled; do
    if [[ "$existed" == "0" ]]; then
      systemctl disable --now "$unit" 2>/dev/null || true
      rm -f "/etc/systemd/system/$unit"
    else
      [[ -f "$BK/units/$unit" ]] && cp -a "$BK/units/$unit" "/etc/systemd/system/$unit"
    fi
  done < "$BK/unit_states.txt"
  systemctl daemon-reload
  while IFS='|' read -r unit existed active enabled; do
    if [[ "$existed" == "1" ]]; then
      [[ "$enabled" == "enabled" ]] && systemctl enable "$unit" 2>/dev/null || systemctl disable "$unit" 2>/dev/null || true
      [[ "$active" == "active" ]] && systemctl start "$unit" 2>/dev/null || systemctl stop "$unit" 2>/dev/null || true
    fi
  done < "$BK/unit_states.txt"
  for _ in $(seq 1 25); do
    if curl -sf "http://127.0.0.1:8080/api/events?limit=1" >/dev/null; then break; fi
    sleep 1
  done
  if systemctl is-active --quiet miniharness-feishubot.service && curl -sf 'http://127.0.0.1:8080/api/events?limit=1' >/dev/null; then
    echo ">>> 自动回滚成功，原有服务与全部配套单元已恢复健康 <<<" >&2
  else
    echo "!!! 自动回滚后健康检查异常，请立即人工核查 !!!" >&2
  fi
  exit 1
}
trap rollback ERR

# 确保唯一飞书接收端
systemctl disable --now quant-feishu.service
systemctl stop miniharness-feishubot.service

# 原子切换 /opt/miniharness-feishubot 软链
if [[ -d /opt/miniharness-feishubot && ! -L /opt/miniharness-feishubot ]]; then
  mv /opt/miniharness-feishubot "$BK/original-app"
fi
ln -sfn "$REL" /opt/miniharness-feishubot.next
mv -Tf /opt/miniharness-feishubot.next /opt/miniharness-feishubot

# 在最终路径严格训练 AppCDS（不忽略失败）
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

# 联合更新 my-quant 四份文件（保留权限与所有权）
install -m 0644 "$STAGE/myquant/control.py" /opt/quantlab/research-panel/research/control.py
install -m 0644 "$STAGE/myquant/research.js" /opt/quantlab/research-panel/src/arena/web_assets/js/research.js
install -m 0644 "$STAGE/myquant/ideas.py" /opt/quantlab/research-v1/research/ideas.py
install -m 0644 "$STAGE/myquant/chat_agent.py" /opt/quantlab/research-v1/research/chat_agent.py

# 安装并启动 systemd 单元
cp "$STAGE/units/"* /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now portfolio-marks.timer quant-gemini.socket quant-study.socket quant-inspect.socket quant-sandbox.socket quant-research-save.socket
systemctl enable --now miniharness-feishubot.service

# 按本次新实例 InvocationID 执行严格健康检查
OK=0
for _ in $(seq 1 25); do
  if systemctl is-active --quiet miniharness-feishubot.service \
     && systemctl is-active --quiet portfolio-marks.timer \
     && systemctl is-active --quiet quant-gemini.socket \
     && systemctl is-active --quiet quant-study.socket \
     && systemctl is-active --quiet quant-inspect.socket \
     && systemctl is-active --quiet quant-sandbox.socket \
     && systemctl is-active --quiet quant-research-save.socket \
     && curl -sf 'http://127.0.0.1:8080/api/events?limit=1' >/dev/null \
     && curl -sf 'http://127.0.0.1:8765/api/research' >/dev/null; then
    OK=1
    break
  fi
  sleep 1
done
[[ "$OK" -eq 1 ]]

# 确认唯一飞书接收端（不用 ! systemctl，避免 set -e 吞掉非零退出而不触发回滚）
if systemctl is-active --quiet quant-feishu.service; then
  echo "健康检查失败：旧 Python 接收端 quant-feishu.service 仍在运行，禁止双收！" >&2
  false
fi

# 仅核验本次启动实例（InvocationID）的日志，绝不误匹配历史日志
NEW_INV="$(systemctl show -p InvocationID --value miniharness-feishubot.service)"
NEW_PID="$(systemctl show -p MainPID --value miniharness-feishubot.service)"
INST_LOG="$(journalctl _SYSTEMD_INVOCATION_ID="$NEW_INV" --no-pager)"
grep -q "provider=opencode_go" <<< "$INST_LOG"
grep -q "model=deepseek-v4.1-flash-fast" <<< "$INST_LOG"
grep -q "飞书长连接已启动" <<< "$INST_LOG"
grep -q "allowlistRestricted=true" <<< "$INST_LOG"

# 真实工具套接字往返检查（以 quant-feishu 身份：非法拒绝 + 合法探索保存 + /api/research 读回 + 清理探针文件）
PROBE_ID=$(su -s /bin/bash quant-feishu -c 'python3 - <<'\''PY'\''
import json, socket, urllib.request
def call_sock(path, payload):
    with socket.socket(socket.AF_UNIX) as s:
        s.settimeout(15)
        s.connect(path)
        s.sendall((json.dumps(payload) + "\n").encode())
        s.shutdown(socket.SHUT_WR)
        chunks = []
        while b := s.recv(4096): chunks.append(b)
        return json.loads(b"".join(chunks).decode())
st = call_sock("/run/quant-inspect.sock", {"op": "status"})
assert st.get("ok") and st.get("data_dir_mounted"), st
sb = call_sock("/run/quant-sandbox.sock", {"code": "import numpy, pandas, pyarrow, duckdb; print(\"HEALTH_OK\")", "timeout_sec": 10})
assert sb.get("ok") and "HEALTH_OK" in sb.get("stdout", ""), sb
sv_bad = call_sock("/run/quant-research-save.sock", {"strategy_id": "bad", "name": "x", "version": "v1", "status": "confirmed"})
assert sv_bad.get("ok") is False, sv_bad
sv_ok = call_sock("/run/quant-research-save.sock", {
    "strategy_id": "deploy_smoke_probe",
    "name": "部署联调探针（非排名）",
    "version": "v1",
    "status": "backtest",
    "result_kind": "scored_backtest",
    "is_smoke_test": True,
    "source": "联调",
    "symbol": "512890",
    "start": "2025-01-02",
    "end": "2025-01-10",
    "capital": 10000,
    "hypothesis": "验证受信任保存与原管理页接口读回链路",
    "rules": {"kind": "buy_and_hold"},
    "logic": "联调模拟买入持有，验证计算、保存与读回",
    "params": {},
    "code": "print(\"probe\")",
    "data_source": "quant-history15",
    "ai_summary": "部署探针验证",
    "risk_warnings": "联调样本不参赛",
})
assert sv_ok.get("ok") is True and sv_ok.get("scorable") is False, sv_ok
probe_id = sv_ok["run_id"]
with urllib.request.urlopen("http://127.0.0.1:8765/api/research", timeout=8) as r:
    arena = json.loads(r.read().decode())
ids = {it.get("run_id") or it.get("id"): it for it in arena.get("ideas", [])}
assert probe_id in ids and ids[probe_id].get("scorable") is False, f"probe {probe_id} missing or scorable in /api/research"
print(probe_id)
PY')
python3 - "$PROBE_ID" <<'CLEAN_PROBE'
import json, re, sys
from pathlib import Path
key = sys.argv[1]
if not re.fullmatch('[a-zA-Z0-9_-]+', key):
    raise ValueError("invalid probe id")
p = Path('/var/lib/quant-research-ideas') / (key + '.json')
rec = json.loads(p.read_text())
if rec['strategy_id'] != 'deploy_smoke_probe' or not rec['is_smoke_test']:
    raise ValueError("unexpected probe record")
p.unlink()
print("Verified three sockets and panel readback", key)
CLEAN_PROBE

trap - ERR
rm -rf "$STAGE"
echo "健康检查全部通过！PID=${NEW_PID} InvocationID=${NEW_INV} Release=$(readlink -f /opt/miniharness-feishubot)"
REMOTE_SWITCH

echo "[6/6] 打印线上运行状态与内存占用 ..."
ssh -o BatchMode=yes "$HOST" "systemctl show quant-gemini.socket quant-study.socket quant-inspect.socket quant-sandbox.socket quant-research-save.socket miniharness-feishubot.service -p Id -p ActiveState -p MemoryCurrent"
