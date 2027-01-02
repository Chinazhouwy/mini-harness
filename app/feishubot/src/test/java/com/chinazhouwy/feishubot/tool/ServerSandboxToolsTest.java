package com.chinazhouwy.feishubot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证服务器只读感知、行情目录检索与隔离 Python 沙箱工具（含真实 Unix Domain Socket 往返）。 */
class ServerSandboxToolsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final RuntimeContext ctx = RuntimeContext.builder().sessionId("test").build();

    @Test
    void researchNeedsRealApprovalAndSuccessfulCodeInSameTurn() {
        var saved = new AtomicReference<java.util.Map<String, Object>>();
        var tools = new ServerSandboxTools(null, req -> {
            assertThat(req.get("timeout_sec")).isEqualTo(85);
            return JSON.readTree("""
                {"ok":true,"exit_code":0,"timed_out":false,"duration_ms":30,"stdout":"42","stderr":""}
                """);
        }, req -> {
            saved.set(req);
            return JSON.readTree("{\"ok\":true,\"run_id\":\"abcdef0123456789abcdef01\"}");
        });
        var decision = new AtomicReference<>("REVISE 控制波动率");
        var reviewer = new ResearchReview(req -> {
            assertThat(req.get("kind")).isEqualTo("review");
            return JSON.createObjectNode().put("ok", true).put("model", "gemini-4-neon-xhigh")
                    .put("text", decision.get());
        });
        ctx.put(GeminiIntent.Kind.class, GeminiIntent.Kind.EXPLORE);
        assertThat(tools.runPythonSandbox(ctx, "print(42)", null).getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(reviewer.review(ctx, "融资余额", null).getOutput().toString()).contains("REVISE");
        assertThat(tools.runPythonSandbox(ctx, "print(42)", null).getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(tools.saveResearchRecord(ctx, "{}").getState()).isEqualTo(ToolResultState.ERROR);
        decision.set("ACCEPT 已控制波动率");
        reviewer.review(ctx, "控制波动率", null);
        assertThat(tools.runPythonSandbox(ctx, "print(42)", null).getState()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(reviewer.review(ctx, "替代假设", null).getOutput().toString()).contains("尚未收到保存回执");
        assertThat(tools.saveNote(ctx, "测试", "2024-01-01", "2025-01-01", "行情", "结果", "限制")
                .getState()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(saved.get()).containsEntry("code", "print(42)").containsEntry("logic", decision.get() + "\n审核模型 gemini-4-neon-xhigh");
        assertThat(tools.saveNote(ctx, "重复", "2024-01-01", "2025-01-01", "行情", "结果", "限制")
                .getState()).isEqualTo(ToolResultState.ERROR);
        var next = RuntimeContext.builder().sessionId("test").build();
        next.put(GeminiIntent.Kind.class, GeminiIntent.Kind.EXPLORE);
        assertThat(tools.runPythonSandbox(next, "print(42)", 5).getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(reviewer.review(ctx, "我的持仓", null).getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(tools.saveNote(ctx, "测试", "2024-01-01", "2025-01-01", "行情", "结果", "限制")
                .getState()).isEqualTo(ToolResultState.ERROR);
    }

    @Test
    void explicitRetryableFailureUsesSeparateBackupReview() {
        var reviewer = new ResearchReview(req -> {
            if (req.get("kind").equals("review")) {
                return JSON.createObjectNode().put("ok", false).put("retryable", true);
            }
            assertThat(req.get("kind")).isEqualTo("review_backup");
            return JSON.createObjectNode().put("ok", true).put("model", "gemini-helium-high")
                    .put("text", "ACCEPT 仅作检验");
        });
        assertThat(reviewer.review(ctx, "公开因子", null).getOutput().toString()).contains("gemini-helium-high");
        assertThat(ctx.get(ResearchReview.Verdict.class).accepted()).isTrue();
    }

    @Test
    void wrongModelOrEmptyReviewNeverGrantsApproval() {
        var reviewer = new ResearchReview(req -> JSON.createObjectNode().put("ok", true)
                .put("model", "gemini-helium-high").put("text", "ACCEPT 分类"));
        assertThat(reviewer.review(ctx, "公开研究", null).getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(ctx.get(ResearchReview.Verdict.class).accepted()).isFalse();
        var empty = new ResearchReview(req -> JSON.createObjectNode().put("ok", true)
                .put("model", "gemini-4-neon-xhigh").put("text", "ACCEPT"));
        assertThat(empty.review(ctx, "公开研究", null).getState()).isEqualTo(ToolResultState.ERROR);
    }

    @TempDir
    Path tempDir;

    @Test
    void formatsServerStatusAndCatalogMatchesCleanly() throws Exception {
        JsonNode statusJson = JSON.readTree("""
                {
                  "ok": true,
                  "op": "status",
                  "timestamp": "2026-12-31 08:00:00 CST",
                  "host": {"hostname": "tench-vm", "os": "OpenCloudOS 9.4", "arch": "x86_64", "cpu_cores": 2, "loadavg": [0.42, 0.35, 0.28], "uptime_sec": 90000},
                  "memory": {"total_mib": 3680.0, "available_mib": 1720.5, "swap_total_mib": 4096.0, "swap_free_mib": 2400.0},
                  "disk_root": {"total_gib": 50.0, "available_gib": 14.8, "used_pct": 70.4},
                  "data_dir_mounted": true,
                  "units": [
                    {"unit": "miniharness-feishubot.service", "active": "active", "sub": "running", "memory_mib": 192.3},
                    {"unit": "quant-sandbox.socket", "active": "active", "sub": "listening"}
                  ]
                }
                """);
        JsonNode catalogJson = JSON.readTree("""
                {
                  "ok": true,
                  "op": "catalog",
                  "data_dir": "/data/quant-history15",
                  "summary": {
                    "as_of": "2026-12-31T07:52:50+08:00",
                    "datasets": [{"kind": "etf", "saved": 604, "expected": 604, "start": "2011-12-26", "end": "2026-12-25"}]
                  },
                  "extra_subdirs": ["cpi", "dividend"],
                  "query": "513100",
                  "match_count": 2,
                  "matches": [
                    {"rel_path": "etf/sh513100.parquet", "rows": 3312, "date_start": "2013-05-15", "date_end": "2026-12-25", "columns": ["symbol", "date", "close"]},
                    {"rel_path": "fund/513100.parquet", "rows": 3282, "date_start": "2013-05-15", "date_end": "2026-12-24", "columns": ["symbol", "date", "unit", "cumulative"]}
                  ]
                }
                """);

        ServerSandboxTools tools = new ServerSandboxTools(
                payload -> "status".equals(payload.get("op")) ? statusJson : catalogJson,
                payload -> JSON.readTree("""
                        {"ok": true, "exit_code": 0, "timed_out": false, "duration_ms": 318, "data_dir": "/data/quant-history15", "stdout": "CAGR=16.4%\\nMAX_DD=-18.2%", "stderr": ""}
                        """)
        );

        ToolResultBlock st = tools.serverStatus();
        assertThat(st.getState()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(st.getOutput().toString())
                .contains("tench-vm").contains("1720.5 MiB").contains("miniharness-feishubot.service").contains("192.3 MiB");

        ToolResultBlock cat = tools.quantDataCatalog("513100");
        assertThat(cat.getState()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(cat.getOutput().toString())
                .contains("etf/sh513100.parquet").contains("fund/513100.parquet").contains("2026-12-25").contains("cumulative");

        ToolResultBlock py = tools.runPythonSandbox(ctx, "print('hello')", 20);
        assertThat(py.getState()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(py.getOutput().toString()).contains("318 ms").contains("CAGR=16.4%");
    }

    @Test
    void enforcesValidationAndHandlesTimeoutAndFailure() {
        ServerSandboxTools unconfigured = new ServerSandboxTools("", "");
        assertThat(unconfigured.serverStatus().getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(unconfigured.runPythonSandbox(ctx, "print(1)", null).getState()).isEqualTo(ToolResultState.ERROR);

        ServerSandboxTools timeoutTool = new ServerSandboxTools(
                null,
                payload -> JSON.readTree("""
                        {"ok": false, "exit_code": -1, "timed_out": true, "duration_ms": 30001, "error": "sandbox execution timed out after 30s", "stdout": "partial", "stderr": ""}
                        """)
        );
        assertThat(timeoutTool.runPythonSandbox(ctx, "   ", 10).getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(timeoutTool.runPythonSandbox(ctx, "x".repeat(25_000), 10).getState()).isEqualTo(ToolResultState.ERROR);

        ToolResultBlock timedOut = timeoutTool.runPythonSandbox(ctx, "while True: pass", 99);
        assertThat(timedOut.getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(timedOut.getOutput().toString()).contains("超时").contains("partial");

        ServerSandboxTools failTool = new ServerSandboxTools(
                null,
                payload -> JSON.readTree("""
                        {"ok": false, "exit_code": 1, "timed_out": false, "duration_ms": 80, "stdout": "", "stderr": "KeyError: 'foo'"}
                        """)
        );
        ToolResultBlock failed = failTool.runPythonSandbox(ctx, "raise KeyError('foo')", 5);
        assertThat(failed.getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(failed.getOutput().toString()).contains("exit=1").contains("KeyError");
    }

    @Test
    void invokesRealUnixDomainSocketRoundTripAndClampsTimeout() throws Exception {
        Path sock = Path.of("/tmp", "mh-sb-test-" + System.nanoTime() + ".sock");
        AtomicReference<JsonNode> receivedReq = new AtomicReference<>();
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(sock));
            Thread serverThread = Thread.ofVirtual().start(() -> {
                try (SocketChannel client = server.accept()) {
                    ByteBuffer buf = ByteBuffer.allocate(4096);
                    StringBuilder sb = new StringBuilder();
                    while (client.read(buf) != -1) {
                        buf.flip();
                        sb.append(StandardCharsets.UTF_8.decode(buf));
                        buf.clear();
                    }
                    receivedReq.set(JSON.readTree(sb.toString()));
                    String resp = """
                            {"ok":true,"exit_code":0,"timed_out":false,"duration_ms":42,"data_dir":"/data/quant-history15","stdout":"PREMIUM_MEAN=2.14%","stderr":""}
                            """;
                    client.write(ByteBuffer.wrap(resp.getBytes(StandardCharsets.UTF_8)));
                } catch (Exception ignored) {}
            });

            ServerSandboxTools tools = new ServerSandboxTools("", sock.toString());
            ToolResultBlock ok = tools.runPythonSandbox(ctx, "print('hi')", 120);
            serverThread.join(3_000);

            assertThat(ok.getState()).isEqualTo(ToolResultState.SUCCESS);
            assertThat(ok.getOutput().toString()).contains("PREMIUM_MEAN=2.14%");
            assertThat(receivedReq.get().path("timeout_sec").asInt()).isEqualTo(35);
            assertThat(receivedReq.get().path("code").asText()).isEqualTo("print('hi')");
        } finally {
            java.nio.file.Files.deleteIfExists(sock);
        }
    }

    @Test
    void saveResearchRecordValidatesAndReturnsPersistedMetadata() {
        ServerSandboxTools tools = new ServerSandboxTools(
                null,
                null,
                payload -> JSON.readTree("""
                        {"ok": true, "id": "abcdef0123456789abcdef01", "strategy_id": "ndx_dual_factor", "version": "v1", "status": "backtest", "alert_authorized": false}
                        """)
        );
        ToolResultBlock bad = tools.saveResearchRecord(ctx, "not-json");
        assertThat(bad.getState()).isEqualTo(ToolResultState.ERROR);

        ToolResultBlock ok = tools.saveResearchRecord(ctx, """
                {"strategy_id":"ndx_dual_factor","name":"纳指双因子","version":"v1","status":"backtest"}
                """);
        assertThat(ok.getState()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(ok.getOutput().toString())
                .contains("abcdef0123456789abcdef01")
                .contains("ndx_dual_factor")
                .contains("正式交易提醒授权=否");
    }

    @Test
    void round3ContractMatchesPythonScorerForSuccessAndRejectedInputs() throws Exception {
        // 1) 验证 Java 工具描述与 Python 契约一致：禁止手填 trade_events 走 scored_backtest，支持回显 effective_rules
        var toolAnn = ServerSandboxTools.class
                .getDeclaredMethod("saveResearchRecord", RuntimeContext.class, String.class)
                .getAnnotation(io.agentscope.core.tool.Tool.class);
        assertThat(toolAnn.description())
                .contains("禁止提交调用方手填 trade_events")
                .contains("stop_loss_pct")
                .contains("reproducible_study");

        // 2) 若本机存在 Python 沙箱脚本与 my-quant 虚拟环境，执行真实 Java -> Python 进程集成测试（成功 + 拒绝）
        Path script = Path.of("").toAbsolutePath().resolve("../../deploy/scripts/quant_research_save.py").normalize();
        if (!java.nio.file.Files.isRegularFile(script)) {
            script = Path.of("").toAbsolutePath().resolve("deploy/scripts/quant_research_save.py").normalize();
        }
        Path pyBin = Path.of("/Users/chinazhouwy/Documents/ChatGPT/股票基金/my-quant/.venv/bin/python");
        if (!java.nio.file.Files.isRegularFile(script) || !java.nio.file.Files.isExecutable(pyBin)) {
            return;
        }
        Path dataDir = tempDir.resolve("data");
        Path stateDir = tempDir.resolve("state");
        java.nio.file.Files.createDirectories(dataDir.resolve("etf"));
        java.nio.file.Files.createDirectories(stateDir);
        // 生成 80 天合成 ETF Parquet 供 Java->Python 真实调用验证
        Process mk = new ProcessBuilder(pyBin.toString(), "-c", """
                import pandas as pd, sys
                from pathlib import Path
                out = Path(sys.argv[1])
                dates = pd.bdate_range('2024-01-02', periods=80)
                prices = [1.0 + 0.005 * i for i in range(80)]
                pd.DataFrame({
                    'date': [d.date() for d in dates],
                    'open': prices, 'high': [p*1.01 for p in prices],
                    'low': [p*0.99 for p in prices], 'close': prices,
                    'volume': [100000.0]*80
                }).to_parquet(out / 'etf/sh512890.parquet', index=False)
                (out / 'etf/sh512890.factors').write_text('[]', encoding='utf-8')
                """, dataDir.toString()).start();
        assertThat(mk.waitFor()).isEqualTo(0);

        Path finalScript = script;
        ServerSandboxTools.JsonTransport pythonSubprocess = payload -> {
            ProcessBuilder pb = new ProcessBuilder(pyBin.toString(), "-B", finalScript.toString());
            pb.environment().put("QUANT_DATA_DIR", dataDir.toString());
            pb.environment().put("STATE_DIRECTORY", stateDir.toString());
            Process p = pb.start();
            p.getOutputStream().write(JSON.writeValueAsBytes(payload));
            p.getOutputStream().close();
            String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            return JSON.readTree(stdout);
        };
        ServerSandboxTools liveTools = new ServerSandboxTools(null, null, pythonSubprocess);

        // 成功路径：结构化 buy_and_hold 规则通过可信引擎现场生成并回显 effective_rules
        ToolResultBlock okRes = liveTools.saveResearchRecord(ctx, """
                {
                  "strategy_id": "java_py_contract_ok",
                  "name": "Java到Python契约集成测试",
                  "strategy_version": "v1",
                  "status": "backtest",
                  "result_kind": "scored_backtest",
                  "symbol": "512890",
                  "start": "2024-02-01",
                  "end": "2024-04-15",
                  "capital": 10000,
                  "hypothesis": "验证结构化规则契约",
                  "logic": "首日开盘全仓买入并持有至期末",
                  "rules": {"kind": "buy_and_hold", "base_weight": 1.0},
                  "params": {},
                  "code": "print('ok')",
                  "data_source": "synthetic",
                  "ai_summary": "集成测试",
                  "risk_warnings": "仅测试"
                }
                """);
        assertThat(okRes.getState()).as(okRes.getOutput().toString()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(okRes.getOutput().toString())
                .contains("可计分=是")
                .contains("生效规则回显")
                .contains("buy_and_hold");

        // 失败路径 1：scored_backtest 传手填 trade_events 必须被拒绝
        ToolResultBlock badEvents = liveTools.saveResearchRecord(ctx, """
                {
                  "strategy_id": "java_py_contract_bad_ev",
                  "name": "非法手填事件",
                  "strategy_version": "v1",
                  "status": "backtest",
                  "result_kind": "scored_backtest",
                  "symbol": "512890",
                  "start": "2024-02-01",
                  "end": "2024-04-15",
                  "capital": 10000,
                  "hypothesis": "测试拒绝手填事件",
                  "logic": "手填事件测试",
                  "rules": {"kind": "buy_and_hold"},
                  "trade_events": [{"signal_date":"2024-01-31","date":"2024-02-01","action":"BUY","price_type":"open","target_weight":1.0}],
                  "params": {},
                  "code": "print('bad')",
                  "data_source": "synthetic",
                  "ai_summary": "测试",
                  "risk_warnings": "测试"
                }
                """);
        assertThat(badEvents.getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(badEvents.getOutput().toString()).contains("禁止直接提交");

        // 失败路径 2：ma_trend 携带未实现参数 stop_loss_pct=5 必须被明确拒绝
        ToolResultBlock badStop = liveTools.saveResearchRecord(ctx, """
                {
                  "strategy_id": "java_py_contract_bad_stop",
                  "name": "未知止损参数",
                  "strategy_version": "v1",
                  "status": "backtest",
                  "result_kind": "scored_backtest",
                  "symbol": "512890",
                  "start": "2024-03-01",
                  "end": "2024-04-15",
                  "capital": 10000,
                  "hypothesis": "测试拒绝未实现止损参数",
                  "logic": "带未知止损参数的均线测试",
                  "rules": {"kind": "ma_trend", "ma": 10, "stop_loss_pct": 5},
                  "params": {},
                  "code": "print('bad')",
                  "data_source": "synthetic",
                  "ai_summary": "测试",
                  "risk_warnings": "测试"
                }
                """);
        assertThat(badStop.getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(badStop.getOutput().toString()).contains("stop_loss_pct");
    }
}
