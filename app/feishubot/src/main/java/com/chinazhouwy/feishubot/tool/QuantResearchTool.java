package com.chinazhouwy.feishubot.tool;

import com.chinazhouwy.feishubot.bot.ChatTarget;
import com.chinazhouwy.feishubot.config.ModelConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * R-004 公开市场 ETF 确定性量化回测与研究状态只读工具（无实盘交易、无真实账户、无任意代码执行）。
 */
@Component
public final class QuantResearchTool {
    private static final Logger log = LoggerFactory.getLogger(QuantResearchTool.class);
    private static final int MAX_IDEA_CHARS = 400;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    private final BacktestExecutor executor;
    private final StrategyCatalogSupplier catalogSupplier;

    @Autowired
    public QuantResearchTool(
            @Value("${feishu.quant.socket-path:}") String socketPath,
            @Value("${feishu.quant.python-bin:}") String pythonBin,
            @Value("${feishu.quant.workdir:}") String workdir,
            @Value("${feishu.quant.arena-url:}") String arenaUrl) {
        this(defaultExecutor(socketPath, pythonBin, workdir), defaultCatalogSupplier(arenaUrl));
    }

    public QuantResearchTool(String socketPath, String pythonBin, String workdir) {
        this(defaultExecutor(socketPath, pythonBin, workdir), defaultCatalogSupplier(""));
    }

    /** 离线单测可直接注入可控执行器，不触碰真实模型与本地 Python 引擎。 */
    public QuantResearchTool(BacktestExecutor executor) {
        this(executor, () -> "");
    }

    public QuantResearchTool(BacktestExecutor executor, StrategyCatalogSupplier catalogSupplier) {
        this.executor = executor;
        this.catalogSupplier = catalogSupplier;
    }

    @Tool(name = "quant_strategies", readOnly = true,
            description = "查询云端研究工作台当前已部署的定时研究策略（如 grid-v1 / hold-v1 / reserve-v1 的调度状态、下次运行时间、数据截止日和历史回测收益）以及近期已保存的单次 ETF 回测记录。用户询问目前有哪些策略、哪些在运行或历史回测记录时调用。")
    public ToolResultBlock listStrategies() {
        try {
            String raw = catalogSupplier.fetchJson();
            if (raw == null || raw.isBlank()) {
                return ToolResultBlock.error("当前未配置量化研究状态接口（feishu.quant.arena-url），无法读取云端策略列表。");
            }
            return ToolResultBlock.success(formatResearchCatalog(raw));
        } catch (Exception e) {
            log.warn("quant_strategies 查询失败: {}", e.getMessage());
            return ToolResultBlock.error("读取云端研究策略列表失败：" + e.getMessage());
        }
    }

    @Tool(name = "quant_study", description = "自定义ETF研究：公开策略原文、外部指数历史、净值、因子组合，自动生成Python信号并隔离回放。只支持固定预算买入持有，不可用内置策略替换。")
    public ToolResultBlock study(@ToolParam(name = "idea", description = "仅公开假设，含六位ETF代码，勿含个人数据") String idea) {
        try {
            return ToolResultBlock.success(runStudy(idea).text());
        } catch (IOException e) {
            return ToolResultBlock.error("自主研究未完成：" + e.getMessage());
        }
    }

    public record StudyReply(String model, String text) {}

    /** 研究服务执行失败异常；仅当 {@link #retryable()} 为 {@code true} 时表示临时错误允许有限重试。 */
    public static final class StudyException extends IOException {
        private final boolean retryable;

        public StudyException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }

        public StudyException(String message, boolean retryable, Throwable cause) {
            super(message, cause);
            this.retryable = retryable;
        }

        public boolean retryable() {
            return retryable;
        }
    }

    public static StudyReply runStudy(String idea) throws IOException {
        return runStudy(Path.of("/run/quant-study.sock"), idea, null);
    }

    public static StudyReply runStudy(String idea, String jobId) throws IOException {
        if (jobId == null || !jobId.matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("jobId 必须为 32 位小写十六进制");
        }
        return runStudy(Path.of("/run/quant-study.sock"), idea, jobId);
    }

    static StudyReply runStudy(Path socketPath, String idea, String jobId) throws IOException {
        if (idea == null || idea.isBlank()) {
            throw new IllegalArgumentException("idea 不能为空");
        }
        if (jobId != null && !jobId.matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("jobId 必须为 32 位小写十六进制");
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("idea", idea);
        if (jobId != null) {
            req.put("job_id", jobId);
        }
        JsonNode data;
        try {
            data = UnixJsonClient.call(socketPath, req);
        } catch (JsonProcessingException e) {
            throw new StudyException("研究服务返回格式错误", false, e);
        } catch (IOException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            boolean retryable = !msg.contains("非 JSON 对象") && !msg.contains("响应超过上限");
            throw new StudyException(msg.isEmpty() ? "研究服务通信失败" : msg, retryable, e);
        }
        if (!data.path("ok").asBoolean(false)) {
            boolean retryable = data.path("retryable").isBoolean() && data.path("retryable").asBoolean();
            throw new StudyException(data.path("error").asText("无有效结果"), retryable);
        }
        var plan = data.path("plan");
        var rows = data.path("results");
        if (!rows.isArray() || rows.isEmpty()) throw new StudyException("没有有效的研究记录", false);
        StringBuilder text = new StringBuilder("**自主研究 · 历史模拟，不参与排名**\n");
        text.append(rows.get(0).path("start").asText()).append(" 至 ").append(rows.get(0).path("end").asText())
                .append("，每组 ").append(plan.path("capital").asInt()).append(" 元，冷却 ")
                .append(plan.path("cooldown").asInt()).append(" 个交易日，次一可交易日开盘买入。\n");
        if (!plan.path("series").asText().isEmpty()) {
            text.append("FRED ").append(plan.path("series").asText()).append(" 使用境内收盘前已结束的美股交易日。\n");
        }
        if (plan.path("nav_lag").asInt() > 0) {
            text.append("**净值披露时间未核实**，T−").append(plan.path("nav_lag").asInt())
                    .append(" 按境内交易日取值，不能据此确认当时可交易。\n");
        }
        for (var row : rows) {
            var st = row.path("strategy");
            text.append("\n**").append(row.path("name").asText()).append("**\n")
                    .append(st.path("trades").asInt()).append(" 笔 · 收益 ").append(formatPct(st.path("gain")))
                    .append(" · 持有 ").append(formatPct(row.path("hold").path("gain")))
                    .append(" · 年化 ").append(formatPct(st.path("cagr")))
                    .append(" · 最大回撤 ").append(formatPct(st.path("drawdown")))
                    .append("\n编号 ").append(row.path("id").asText()).append("\n");
        }
        String model = data.path("model").asText();
        if (!model.matches("[A-Za-z0-9._-]{1,80}")) throw new StudyException("研究结果缺少有效模型标识", false);
        return new StudyReply(model, text.append("\n原工作台 → 策略管理 → 规则与来源，查看代码和逐笔明细。").toString());
    }

    @Tool(name = "quant_backtest", readOnly = true,
            description = "对公开 ETF（红利低波512890、上证红利510880、沪深300ETF510300、黄金ETF518880）"
                    + "执行确定性历史回测（hold/trend/cross/grid），返回实验编号、是否新鲜执行、数据截止日、参数、回测区间、成本、风险与同本金持有对比。仅研究回测，不涉及真实账户或交易。")
    public ToolResultBlock backtest(
            RuntimeContext context,
            @ToolParam(name = "idea", description = "公开市场 ETF 策略假设，不超过 400 字，例如：用红利低波512890做60日均线趋势策略，60%底仓，近3年，1万元")
                    String idea) {
        String requestId = resolveRequestId(context);
        return backtestInternal(idea, requestId);
    }

    /** 兼容无上下文直接调用（单元测试用）；每次生成独立 requestId，绝不静默复用旧回测结果。 */
    public ToolResultBlock backtest(String idea) {
        return backtestInternal(idea, "direct-" + UUID.randomUUID());
    }

    private ToolResultBlock backtestInternal(String idea, String requestId) {
        if (idea == null || idea.isBlank()) {
            return ToolResultBlock.error("请提供明确的 ETF 策略假设。");
        }
        String normalized = idea.strip();
        if (normalized.length() > MAX_IDEA_CHARS) {
            return ToolResultBlock.error("策略假设过长（最多 " + MAX_IDEA_CHARS + " 字），请精简后重试。");
        }
        // 使用 requestId + 策略原文生成本次实验 ID：同一飞书消息重投保持幂等，新消息/重跑必定生成新实验，绝不静默返回旧月结果。
        String runId = runIdFor(requestId, normalized);
        try {
            BacktestOutcome outcome = executor.execute(runId, normalized);
            return switch (outcome) {
                case BacktestOutcome.Success s -> ToolResultBlock.success(formatSuccess(s));
                case BacktestOutcome.Unsupported u -> ToolResultBlock.error("当前策略假设暂不支持：" + u.reason());
                case BacktestOutcome.Failed f -> ToolResultBlock.error("回测执行失败（未伪造结果）：" + f.error());
            };
        } catch (Exception e) {
            log.warn("quant_backtest 执行异常 runId={} err={}", runId, e.getMessage());
            return ToolResultBlock.error("回测执行失败：" + e.getMessage());
        }
    }

    private static String resolveRequestId(RuntimeContext context) {
        if (context != null) {
            ChatTarget target = context.get(ChatTarget.class);
            if (target != null && target.messageId() != null && !target.messageId().isBlank()) {
                return target.messageId();
            }
        }
        return "adhoc-" + UUID.randomUUID();
    }

    static String formatResearchCatalog(String rawJson) throws IOException {
        JsonNode root = JSON.readTree(rawJson);
        StringBuilder out = new StringBuilder();
        JsonNode plans = root.path("plans");
        out.append("### 定时研究策略计划（仅历史模拟与观察，无实盘下单）\n");
        if (plans.isArray() && !plans.isEmpty()) {
            for (JsonNode p : plans) {
                String id = p.path("id").asText("-");
                boolean timerOn = p.path("timer").asBoolean(false);
                boolean runningNow = p.path("running").asBoolean(false);
                String next = p.path("next").asText("-");
                JsonNode st = p.path("status");
                String state = st.path("state").asText("-");
                String asOf = st.path("as_of").asText("-");
                JsonNode pl = p.path("plan").path("plan");
                String symbol = pl.path("symbol").asText("-");
                String strategy = pl.path("strategy").asText("-");
                JsonNode hist = p.path("history");
                String histRange = hist.path("start").asText("-") + " ~ " + hist.path("end").asText("-");
                JsonNode res10k = hist.path("results").path("10000");
                String perf10k = res10k.isObject()
                        ? String.format(Locale.ROOT, "1万期末 %.2f元 / 回撤 %.2f%% / 成交 %d次",
                                res10k.path("final").asDouble(), res10k.path("drawdown_pct").asDouble(), res10k.path("trades").asInt())
                        : "暂无历史结果";
                out.append("- **").append(id).append("**（").append(symbol).append(" · ").append(strategy).append("）：")
                        .append("定时器=").append(timerOn ? "已启用" : "已停用")
                        .append("，当前执行中=").append(runningNow ? "是" : "否")
                        .append("，下次触发=").append(next)
                        .append("，数据状态=").append(state).append("（截止 ").append(asOf).append("）")
                        .append("，区间 ").append(histRange).append("（").append(perf10k).append("）\n");
            }
        } else {
            out.append("- 暂无已部署的定时研究计划。\n");
        }
        JsonNode ideas = root.path("ideas");
        out.append("\n### 近期单次回测记录\n");
        if (ideas.isArray() && !ideas.isEmpty()) {
            int count = Math.min(ideas.size(), 8);
            for (int i = 0; i < count; i++) {
                JsonNode idea = ideas.get(i);
                out.append("编号 ").append(idea.path("run_id").asText(idea.path("id").asText("-")));
                if ("failed".equals(idea.path("run_status").asText())) {
                    out.append(" · 实验失败，无法比较收益：").append(idea.path("failure_reason").asText()).append("\n");
                    continue;
                }
                if (idea.path("is_proxy_diagnostic").asBoolean()) {
                    out.append(" · 净值代理，非真实指数溢价，不排名");
                } else if (!idea.path("scorable").asBoolean()) {
                    out.append(" · 未计分");
                }
                if (idea.path("data_stale").asBoolean()) out.append(" · 行情滞后");
                out.append("\n");
                JsonNode s = idea.path("strategy");
                JsonNode h = idea.path("hold");
                out.append("- **").append(idea.path("title").asText("-")).append("**（")
                        .append(idea.path("start").asText("-")).append(" ~ ").append(idea.path("end").asText("-")).append("）：")
                        .append("策略 ").append(formatPct(s.path("gain"))).append("（期末 ").append(formatMoney(s.path("final")))
                        .append("，回撤 ").append(formatPct(s.path("drawdown"))).append("） vs 持有 ")
                        .append(formatPct(h.path("gain"))).append("（期末 ").append(formatMoney(h.path("final"))).append("）\n");
            }
        } else {
            out.append("- 暂无单次回测记录。\n");
        }
        return out.toString().strip();
    }

    private static String formatSuccess(BacktestOutcome.Success s) {
        return """
                回测编号：%s
                标的与策略：%s（%s）
                回测区间：%s
                策略收益：%s｜最大回撤：%s｜交易成本：%s
                同本金买入持有：%s
                说明：%s""".formatted(
                s.id(), s.symbol(), s.strategySummary(), s.dateRange(),
                s.strategyReturn(), s.maxDrawdown(), s.tradingCost(),
                s.buyHoldReturn(), s.note());
    }

    static String runIdFor(String requestId, String idea) {
        String key = (requestId == null || requestId.isBlank() ? UUID.randomUUID().toString() : requestId.strip())
                + "|" + idea;
        return stableId(key);
    }

    static String stableId(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    static BacktestOutcome parseEngineResponse(String id, String rawJson) throws IOException {
        JsonNode root = JSON.readTree(rawJson);
        if (root == null || !root.isObject()) {
            return new BacktestOutcome.Failed("回测引擎返回了非 JSON 对象");
        }
        if (root.path("unsupported").asBoolean(false) || "unsupported".equalsIgnoreCase(root.path("status").asText())) {
            return new BacktestOutcome.Unsupported(root.path("reason").asText("仅支持 4 只公开 ETF 与 hold/trend/cross/grid 四种策略"));
        }
        if (root.has("error") && !root.path("error").asText("").isBlank()) {
            return new BacktestOutcome.Failed(root.path("error").asText());
        }
        JsonNode data = root.has("result") && root.path("result").isObject() ? root.path("result") : root;
        if (data.has("strategy") && data.path("strategy").isObject() && data.has("hold") && data.path("hold").isObject()) {
            JsonNode st = data.path("strategy");
            JsonNode hd = data.path("hold");
            String title = data.path("title").asText(data.path("rule").path("symbol").asText("ETF"));
            String kind = data.path("rule").path("kind").asText("backtest");
            String range = data.path("start").asText("-") + " ~ " + data.path("end").asText("-")
                    + (data.has("capital") ? "（本金 " + data.path("capital").asText() + " 元）" : "");
            String strategyRet = formatPct(st.path("gain")) + "（期末 " + formatMoney(st.path("final")) + "，成交 " + st.path("trades").asText("-") + " 次）";
            String drawdown = formatPct(st.path("drawdown"));
            String cost = formatMoney(st.path("costs"));
            String buyHold = formatPct(hd.path("gain")) + "（期末 " + formatMoney(hd.path("final")) + "，最大回撤 " + formatPct(hd.path("drawdown")) + "）";
            String logic = data.path("logic").asText("");
            boolean freshExec = data.path("executed_fresh").asBoolean(false);
            boolean cacheReused = data.path("cache_reused").asBoolean(false);
            String dataEnd = data.path("data_end").asText(data.path("end").asText("-"));
            boolean dataStale = data.path("data_stale").asBoolean(false);
            String meta = String.format(Locale.ROOT,
                    "执行方式=%s｜缓存复用=%s｜数据截止=%s%s。",
                    cacheReused ? "命中同请求缓存" : freshExec ? "本次重新计算" : "来源未验证",
                    cacheReused ? "是" : "否",
                    dataEnd,
                    dataStale ? "（注意：行情已滞后）" : "");
            String note = meta + (logic.isBlank() ? "" : logic + " ")
                    + "结果已落盘，可在策略管理面板查看完整详情（仅历史模拟，不构成投资建议）。";
            return new BacktestOutcome.Success(
                    data.path("run_id").asText(data.path("id").asText(id)), title, kind, range,
                    strategyRet, drawdown, cost, buyHold, note.strip());
        }
        String text = root.path("reply").asText("");
        if (!text.isBlank()) {
            return new BacktestOutcome.Success(
                    root.path("id").asText(id),
                    root.path("symbol").asText("ETF"),
                    root.path("kind").asText("backtest"),
                    root.path("range").asText("-"),
                    root.path("strategy_return").asText("-"),
                    root.path("max_drawdown").asText("-"),
                    root.path("cost").asText("-"),
                    root.path("buy_hold_return").asText("-"),
                    text
            );
        }
        JsonNode metrics = root.has("metrics") ? root.path("metrics") : root;
        return new BacktestOutcome.Success(
                root.path("id").asText(id),
                root.path("rule").path("symbol").asText(root.path("symbol").asText("-")),
                root.path("rule").path("kind").asText(root.path("kind").asText("-")),
                metrics.path("start_date").asText("-") + " ~ " + metrics.path("end_date").asText("-"),
                metrics.path("total_return_pct").asText("-"),
                metrics.path("max_drawdown_pct").asText("-"),
                metrics.path("total_fee").asText("-"),
                metrics.path("benchmark_return_pct").asText("-"),
                root.path("summary").asText("结果已落盘，可在策略管理面板查看完整详情。")
        );
    }

    private static String formatPct(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return "-";
        if (node.isNumber()) {
            return String.format(Locale.ROOT, "%+.2f%%", node.asDouble());
        }
        return node.asText("-");
    }

    private static String formatMoney(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return "-";
        if (node.isNumber()) {
            return String.format(Locale.ROOT, "%.2f 元", node.asDouble());
        }
        return node.asText("-");
    }

    private static StrategyCatalogSupplier defaultCatalogSupplier(String arenaUrl) {
        if (arenaUrl == null || arenaUrl.isBlank()) {
            return () -> "";
        }
        URI uri = URI.create(arenaUrl.trim());
        return () -> {
            HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(6)).GET().build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                throw new IOException("策略接口返回 HTTP " + resp.statusCode());
            }
            return resp.body();
        };
    }

    private static BacktestExecutor defaultExecutor(String socketPath, String pythonBin, String workdir) {
        if (socketPath != null && !socketPath.isBlank()) {
            Path sock = Path.of(socketPath.trim());
            return (id, idea) -> invokeUnixSocket(sock, id, idea);
        }
        if (pythonBin != null && !pythonBin.isBlank()) {
            Path py = Path.of(pythonBin.trim());
            Path dir = (workdir == null || workdir.isBlank()) ? null : Path.of(workdir.trim());
            return (id, idea) -> invokeLocalPython(py, dir, id, idea);
        }
        return (id, idea) -> new BacktestOutcome.Failed(
                "未配置回测后端（请设置 feishu.quant.socket-path 或 feishu.quant.python-bin）");
    }

    private static BacktestOutcome invokeUnixSocket(Path socketPath, String id, String idea) throws IOException {
        if (!Files.exists(socketPath)) {
            return new BacktestOutcome.Failed("回测 Unix 套接字不存在: " + socketPath);
        }
        UnixDomainSocketAddress address = UnixDomainSocketAddress.of(socketPath);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("id", id);
        req.put("request_id", id);
        req.put("idea", idea);
        // 由后端 ideas.py 校验 request_id + 实际数据快照/规则/引擎版本决定幂等复用或重新计算，不盲目强刷生成重复记录。
        req.put("force_refresh", false);
        String reqJson = JSON.writeValueAsString(req) + "\n";
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(address);
            ByteBuffer out = ByteBuffer.wrap(reqJson.getBytes(StandardCharsets.UTF_8));
            while (out.hasRemaining()) {
                channel.write(out);
            }
            channel.shutdownOutput();
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            ByteBuffer buf = ByteBuffer.allocate(4096);
            while (channel.read(buf) != -1) {
                buf.flip();
                response.write(buf.array(), 0, buf.limit());
                buf.clear();
            }
            String body = response.toString(StandardCharsets.UTF_8).strip();
            if (body.isEmpty()) {
                return new BacktestOutcome.Failed("回测服务返回了空响应");
            }
            return parseEngineResponse(id, body);
        }
    }

    private static BacktestOutcome invokeLocalPython(Path pythonBin, Path workdir, String id, String idea)
            throws IOException, InterruptedException {
        ModelConfig cfg = ModelConfig.quantResearch();
        var interpretation = QuantResearch.interpret(idea, cfg);
        JsonNode rule = interpretation.rule();
        if (rule.path("unsupported").asBoolean(false)) {
            return new BacktestOutcome.Unsupported("仅支持 4 只公开 ETF 与 hold/trend/cross/grid 四种策略，不支持择股/杠杆/实盘条件。");
        }
        ProcessBuilder pb = new ProcessBuilder(pythonBin.toString(), "-B", "-m", "research.ideas");
        if (workdir != null) pb.directory(workdir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("ARENA_LLM_") || k.startsWith("MINIHARNESS_"));
        Process proc = pb.start();
        try (var stdin = proc.getOutputStream()) {
            JSON.writeValue(stdin, Map.of("rule", rule, "model", interpretation.model(), "id", id));
        }
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        boolean finished = proc.waitFor(45, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            return new BacktestOutcome.Failed("本地回测引擎超时（>45s）");
        }
        if (proc.exitValue() != 0) {
            return new BacktestOutcome.Failed("本地回测引擎异常退出 exit=" + proc.exitValue());
        }
        return parseEngineResponse(id, output);
    }

    @FunctionalInterface
    public interface BacktestExecutor {
        BacktestOutcome execute(String id, String idea) throws Exception;
    }

    @FunctionalInterface
    public interface StrategyCatalogSupplier {
        String fetchJson() throws Exception;
    }

    public sealed interface BacktestOutcome permits BacktestOutcome.Success, BacktestOutcome.Unsupported, BacktestOutcome.Failed {
        record Success(
                String id, String symbol, String strategySummary, String dateRange,
                String strategyReturn, String maxDrawdown, String tradingCost,
                String buyHoldReturn, String note) implements BacktestOutcome {}
        record Unsupported(String reason) implements BacktestOutcome {}
        record Failed(String error) implements BacktestOutcome {}
    }
}
