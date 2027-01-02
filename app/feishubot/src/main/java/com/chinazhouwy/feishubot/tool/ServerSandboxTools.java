package com.chinazhouwy.feishubot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 服务器只读感知（宿主机资源/服务状态、本地行情数据目录）与离线隔离 Python 回测沙箱工具。
 *
 * <p>安全边界采用权限分离设计：
 * <ul>
 *   <li>{@code server_status} / {@code quant_data_catalog} 连接确定性只读套接字（无任意代码执行、无密钥）。</li>
 *   <li>{@code quant_python_sandbox} 连接离线无网、只读数据挂载、零凭据、限内存/CPU/超时的临时 systemd 沙箱套接字。</li>
 * </ul>
 */
@Component
public final class ServerSandboxTools {
    private static final Logger log = LoggerFactory.getLogger(ServerSandboxTools.class);
    private static final int MAX_CODE_CHARS = 24_000;
    private static final int MIN_TIMEOUT_SEC = 3;
    private static final int REVIEWED_TIMEOUT_SEC = 85;
    private static final int DEFAULT_TIMEOUT_SEC = 25;

    private final JsonTransport inspectTransport;
    private final JsonTransport sandboxTransport;
    private final JsonTransport researchSaveTransport;

    @Autowired
    public ServerSandboxTools(
            @Value("${feishu.inspect.socket-path:}") String inspectSocketPath,
            @Value("${feishu.sandbox.socket-path:}") String sandboxSocketPath,
            @Value("${feishu.research-save.socket-path:}") String researchSaveSocketPath) {
        this(socketTransport(inspectSocketPath), socketTransport(sandboxSocketPath), socketTransport(researchSaveSocketPath));
    }

    public ServerSandboxTools(String inspectSocketPath, String sandboxSocketPath) {
        this(socketTransport(inspectSocketPath), socketTransport(sandboxSocketPath), null);
    }

    /** 离线单测可直接注入可控传输替身，不依赖宿主机 systemd。 */
    public ServerSandboxTools(JsonTransport inspectTransport, JsonTransport sandboxTransport) {
        this(inspectTransport, sandboxTransport, null);
    }

    public ServerSandboxTools(JsonTransport inspectTransport,
                              JsonTransport sandboxTransport,
                              JsonTransport researchSaveTransport) {
        this.inspectTransport = inspectTransport;
        this.sandboxTransport = sandboxTransport;
        this.researchSaveTransport = researchSaveTransport;
    }

    @Tool(name = "server_status", readOnly = true,
            description = "只读查询当前云服务器的实时运行状况：主机名、CPU 核数与负载、内存/Swap、磁盘可用空间，以及关键 systemd 服务与定时任务状态。用户询问服务器状态、资源占用或服务是否在线时调用。")
    public ToolResultBlock serverStatus() {
        if (inspectTransport == null) {
            return ToolResultBlock.error("当前未配置服务器只读探查套接字（feishu.inspect.socket-path）。");
        }
        try {
            JsonNode resp = inspectTransport.invoke(Map.of("op", "status"));
            if (!resp.path("ok").asBoolean(false)) {
                return ToolResultBlock.error("读取服务器状态失败：" + resp.path("error").asText("未知错误"));
            }
            return ToolResultBlock.success(formatServerStatus(resp));
        } catch (Exception e) {
            log.warn("server_status 调用失败: {}", e.getMessage());
            return ToolResultBlock.error("读取服务器状态失败：" + e.getMessage());
        }
    }

    @Tool(name = "quant_data_catalog", readOnly = true,
            description = "只读查询服务器本地量化数据仓库（/data/quant-history15）的数据总览与文件明细：包括 etf/fund/stock/bj/sina_flows/extra 各数据集规模与日期范围；传入 query（如 '513100 159941' 或 'cpi'）可检索具体文件路径、Parquet 列名、行数及起止日期。写自定义回测代码前应先调用本工具核实真实文件与列名。")
    public ToolResultBlock quantDataCatalog(
            @ToolParam(name = "query", description = "可选检索关键字（支持空格或逗号分隔多个代码/目录名，如 '513100 159941'、'512890'、'cpi'）；留空则返回总体数据概览", required = false)
                    String query) {
        if (inspectTransport == null) {
            return ToolResultBlock.error("当前未配置数据目录探查套接字（feishu.inspect.socket-path）。");
        }
        String normalized = query == null ? "" : query.strip();
        if (normalized.length() > 64) {
            normalized = normalized.substring(0, 64);
        }
        try {
            JsonNode resp = inspectTransport.invoke(Map.of("op", "catalog", "query", normalized));
            if (!resp.path("ok").asBoolean(false)) {
                return ToolResultBlock.error("读取量化数据目录失败：" + resp.path("error").asText("未知错误"));
            }
            return ToolResultBlock.success(formatCatalog(resp));
        } catch (Exception e) {
            log.warn("quant_data_catalog 调用失败 query={} err={}", normalized, e.getMessage());
            return ToolResultBlock.error("读取量化数据目录失败：" + e.getMessage());
        }
    }

    public ResearchReview reviewer() {
        return new ResearchReview(socketTransport("/run/quant-gemini.sock"));
    }

    @Tool(name = "quant_python_sandbox", readOnly = true,
            description = "在隔离的离线无网 Python 3.11 沙箱中执行自定义量化研究与历史回测脚本。环境特点：只读挂载本地历史行情目录 /data/quant-history15（环境变量 QUANT_DATA_DIR，含 etf/*.parquet、etf/*.factors、fund/*.parquet、stock/*.parquet 等），预装 numpy/pandas/pyarrow/duckdb；完全断网、无任何密钥、内存上限 512MB、普通脚本默认 25 秒、最长 35 秒；审核通过的研究脚本默认及最长 85 秒。每次都是全新环境，/tmp 等文件不能跨调用复用，请在同一脚本内完成检验。仅用于历史数据模拟研究，请打印简洁清晰的结构化统计结果。探索策略时合并试算，复跑完整信号并保存，未获保存回执须说明未保存。ETF factors 第三和第四列为累计份额倍数和累计现金，按相邻比值和差额处理。仅用信号时已公开的数据，收盘信号最早下个交易时点成交，对照同成本持有。")
    public ToolResultBlock runPythonSandbox(RuntimeContext ctx,
            @ToolParam(name = "code", description = "要执行的 Python 3 脚本正文（最多 24000 字符），用 print 输出核心回测指标与校验摘要")
                    String code,
            @ToolParam(name = "timeout_sec", description = "可选超时秒数，普通 3~35，审核通过 3~85，完整检验可省略", required = false)
                    Integer timeoutSec) {
        var verdict = ctx.get(ResearchReview.Verdict.class);
        if (ResearchReview.required(ctx) && (verdict == null || !verdict.accepted())) {
            return ToolResultBlock.error("尚无本轮通过的设计。先调用 quant_review，按意见修订并取得 ACCEPT 后再执行。");
        }
        if (sandboxTransport == null) {
            return ToolResultBlock.error("当前未配置隔离 Python 沙箱套接字（feishu.sandbox.socket-path）。");
        }
        if (code == null || code.isBlank()) {
            return ToolResultBlock.error("请提供非空的 Python 研究脚本。");
        }
        if (code.length() > MAX_CODE_CHARS) {
            return ToolResultBlock.error("Python 脚本过长（最多 " + MAX_CODE_CHARS + " 字符）。");
        }
        int maxSeconds = verdict == null ? 35 : REVIEWED_TIMEOUT_SEC;
        int effectiveTimeout = timeoutSec == null
                ? (verdict == null ? DEFAULT_TIMEOUT_SEC : REVIEWED_TIMEOUT_SEC)
                : Math.max(MIN_TIMEOUT_SEC, Math.min(maxSeconds, timeoutSec));
        try {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("code", code);
            req.put("timeout_sec", effectiveTimeout);
            JsonNode resp = sandboxTransport.invoke(req);
            SandboxOutcome outcome = parseSandboxOutcome(resp);
            return switch (outcome) {
                case SandboxOutcome.Completed c -> {
                    if (verdict != null && verdict.accepted()) {
                        ctx.put(Experiment.class, new Experiment(verdict, code));
                        ctx.put("research.unsaved", true);
                    }
                    yield ToolResultBlock.success(formatSandboxCompleted(c) + (verdict == null ? "" :
                            "\n若已得到检验结果，立即 quant_save_note 保存后再换假设。仅检查文件结构不保存。"));
                }
                case SandboxOutcome.TimedOut t -> ToolResultBlock.error(formatSandboxTimedOut(t));
                case SandboxOutcome.Failed f -> ToolResultBlock.error(formatSandboxFailed(f));
            };
        } catch (Exception e) {
            log.warn("quant_python_sandbox 调用失败: {}", e.getMessage());
            return ToolResultBlock.error("隔离沙箱调用失败：" + e.getMessage());
        }
    }

    private record Experiment(ResearchReview.Verdict verdict, String code) {}

    @Tool(name = "quant_save_note", description = "保存本轮最新成功的因子研究或反证，自动附上实际代码、送审方案和 Gemini 审核。不计分，不需本金、曲线或模拟收益。")
    public ToolResultBlock saveNote(RuntimeContext ctx,
            @ToolParam(name = "name", description = "公开研究标题，最多80字") String name,
            @ToolParam(name = "start", description = "样本起日 YYYY-MM-DD") String start,
            @ToolParam(name = "end", description = "样本止日 YYYY-MM-DD") String end,
            @ToolParam(name = "data_source", description = "公开数据来源与样本范围") String source,
            @ToolParam(name = "summary", description = "真实检验结果与结论，最多2000字") String summary,
            @ToolParam(name = "limitations", description = "局限、反证或后续假设，最多1500字") String risks) {
        var experiment = ctx.get(Experiment.class);
        if (!Boolean.TRUE.equals(ctx.get("research.unsaved")) || experiment == null
                || experiment.verdict() != ctx.get(ResearchReview.Verdict.class)) {
            return ToolResultBlock.error("请先用 quant_review 通过审核，再成功执行本轮沙箱检验。");
        }
        if (researchSaveTransport == null) return ToolResultBlock.error("未配置研究保存服务。");
        try {
            var result = researchSaveTransport.invoke(Map.of(
                    "result_kind", "research_note", "name", name, "start", start, "end", end,
                    "data_source", source, "ai_summary", summary, "risk_warnings", risks,
                    "hypothesis", experiment.verdict().proposal(), "logic", experiment.verdict().response(),
                    "code", experiment.code()));
            String id = result.path("run_id").asText();
            if (!result.path("ok").asBoolean() || !id.matches("[a-f0-9]{24}")) {
                return ToolResultBlock.error("研究笔记保存未确认：" + result.path("error").asText("缺少回执"));
            }
            ctx.put("research.unsaved", false);
            return ToolResultBlock.success("已保存原策略管理页 #research，研究笔记不计分，runId=" + id);
        } catch (Exception e) {
            return ToolResultBlock.error("研究保存未确认，请核对管理页：" + e.getClass().getSimpleName());
        }
    }

    @Tool(name = "quant_save_research",
            description = "将策略研究结果提交至受信任校验与独立计分服务并写入 my-quant 原有「策略管理」页面（沙箱本身无写权限）。"
                    + "无交易曲线的因子检验请改用 quant_save_note。必填 strategy_id(小写字母数字_-共2~48位)、name、version、start/end(YYYY-MM-DD)、capital(正数)、hypothesis、logic、code(至少10字)、data_source、ai_summary、risk_warnings。"
                    + "正式计分另需 symbol 和 rules。严格区分三类 result_kind："
                    + "(1) scored_backtest（正式计分回测）：禁止提交调用方手填 trade_events；必须传 symbol 与受支持的结构化 rules"
                    + "（仅白名单 kind: buy_and_hold / ma_trend / ma_cross，未知或未实现参数如 stop_loss_pct 会被直接拒绝），"
                    + "由可信引擎读取原始行情现场逐时点生成成交、扣成本并独立计分；"
                    + "(2) reproducible_study（可复现/代理研究，scorable=false 不进正式排名）：支持传结构化代理规则（如缺 ^NDX 时的 drawdown_premium_dual_factor）或传带 signal_date 的 trade_events 供独立重放校验；"
                    + "(3) exploratory（自由探索记录，scorable=false 不进正式排名）：记录探索性研究结论与数据缺口。"
                    + "每次不同参数/代码/重跑均生成独立不可变 run_id，严禁覆盖历史实验，严禁设为正式交易提醒。")
    public ToolResultBlock saveResearchRecord(RuntimeContext ctx,
            @ToolParam(name = "record_json", description = "符合策略管理 Schema 的完整脱敏 JSON 字符串（不含任何密钥或个人真实账户明细）")
                    String recordJson) {
        var verdict = ctx.get(ResearchReview.Verdict.class);
        if (ResearchReview.required(ctx) && (verdict == null || !verdict.accepted())) {
            return ToolResultBlock.error("本轮尚无通过的设计，请先调用 quant_review。");
        }
        if (researchSaveTransport == null) {
            return ToolResultBlock.error("当前未配置受信任策略落库套接字（feishu.research-save.socket-path）。");
        }
        if (recordJson == null || recordJson.isBlank()) {
            return ToolResultBlock.error("record_json 不能为空。");
        }
        if (recordJson.length() > 480_000) {
            return ToolResultBlock.error("record_json 过大（超过 480 KB）。");
        }
        try {
            JsonNode parsed = UnixJsonClient.JSON.readTree(recordJson);
            if (parsed == null || !parsed.isObject()) {
                return ToolResultBlock.error("record_json 必须是 JSON 对象。");
            }
            if ("research_note".equals(parsed.path("result_kind").asText())) {
                return ToolResultBlock.error("请使用 quant_save_note 保存因子研究，审核和代码自动附加。");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = UnixJsonClient.JSON.convertValue(parsed, Map.class);
            JsonNode resp = researchSaveTransport.invoke(payload);
            if (!resp.path("ok").asBoolean(false)) {
                return ToolResultBlock.error("策略研究结果校验/计分/落库失败：" + resp.path("error").asText("未知错误"));
            }
            ctx.put("research.unsaved", false);
            JsonNode st = resp.path("strategy");
            JsonNode hd = resp.path("hold");
            JsonNode effRules = resp.path("effective_rules");
            String rulesNote = effRules.isObject() && !effRules.isEmpty()
                    ? "\n生效规则回显：" + effRules
                    : "";
            String metricsSummary = st.isObject() && hd.isObject()
                    ? String.format(Locale.ROOT,
                            "\n可信计分结果：策略期末 %.2f 元（累计 %+.2f%%，年化 %+.2f%%，最大回撤 %.2f%%，成交 %d 笔，总费用 %.2f 元） vs 基准 %.2f 元（%+.2f%%，回撤 %.2f%%）",
                            st.path("final").asDouble(), st.path("gain").asDouble(), st.path("cagr").asDouble(),
                            st.path("drawdown").asDouble(), st.path("trades").asInt(), st.path("costs").asDouble(),
                            hd.path("final").asDouble(), hd.path("gain").asDouble(), hd.path("drawdown").asDouble())
                    : "";
            return ToolResultBlock.success(String.format(Locale.ROOT,
                    "已保存至 my-quant 原策略管理页面（#research）：runId=%s｜strategy=%s｜version=%s｜类型=%s（可计分=%s）｜校验器=%s｜数据截止=%s%s｜正式交易提醒授权=否%s%s",
                    resp.path("run_id").asText(resp.path("id").asText("-")),
                    resp.path("strategy_id").asText("-"),
                    resp.path("strategy_version").asText(resp.path("version").asText("-")),
                    resp.path("result_kind").asText("scored_backtest"),
                    resp.path("scorable").asBoolean(false) ? "是" : "否",
                    resp.path("verified_by").asText("-"),
                    resp.path("data_end").asText("-"),
                    resp.path("data_stale").asBoolean(false) ? "(数据滞后)" : "",
                    rulesNote,
                    metricsSummary));
        } catch (Exception e) {
            log.warn("quant_save_research 调用失败: {}", e.getMessage());
            return ToolResultBlock.error("保存策略研究结果失败：" + e.getMessage());
        }
    }

    static String formatServerStatus(JsonNode root) {
        JsonNode host = root.path("host");
        JsonNode mem = root.path("memory");
        JsonNode disk = root.path("disk_root");
        StringBuilder out = new StringBuilder();
        out.append("### 服务器实时状态（").append(root.path("timestamp").asText("-")).append("）\n");
        out.append("- **主机**：").append(host.path("hostname").asText("-"))
                .append("（").append(host.path("os").asText("-"))
                .append(" / ").append(host.path("arch").asText("-")).append("）\n");
        JsonNode load = host.path("loadavg");
        String loadStr = load.isArray() && load.size() >= 3
                ? String.format(Locale.ROOT, "%.2f / %.2f / %.2f",
                        load.get(0).asDouble(), load.get(1).asDouble(), load.get(2).asDouble())
                : "-";
        long uptimeSec = host.path("uptime_sec").asLong(-1);
        String uptimeStr = uptimeSec >= 0
                ? String.format(Locale.ROOT, "%d天 %d小时", uptimeSec / 86400, (uptimeSec % 86400) / 3600)
                : "-";
        out.append("- **CPU 与负载**：").append(host.path("cpu_cores").asInt(0))
                .append(" 核｜Load(1/5/15m)=").append(loadStr)
                .append("｜运行时间=").append(uptimeStr).append("\n");
        out.append("- **内存 / Swap**：总计 ").append(mem.path("total_mib").asText("-"))
                .append(" MiB｜可用 ").append(mem.path("available_mib").asText("-"))
                .append(" MiB｜Swap 空闲 ").append(mem.path("swap_free_mib").asText("-"))
                .append(" / ").append(mem.path("swap_total_mib").asText("-")).append(" MiB\n");
        out.append("- **根磁盘**：总计 ").append(disk.path("total_gib").asText("-"))
                .append(" GiB｜可用 ").append(disk.path("available_gib").asText("-"))
                .append(" GiB（已用 ").append(disk.path("used_pct").asText("-")).append("%）\n");
        out.append("- **行情数据挂载**：").append(root.path("data_dir_mounted").asBoolean(false) ? "已只读挂载" : "未挂载").append("\n");

        JsonNode units = root.path("units");
        if (units.isArray() && !units.isEmpty()) {
            out.append("\n### 关键服务与定时任务状态（仅列白名单，未列出不代表停服，监听不代表推理成功）\n");
            for (JsonNode u : units) {
                out.append("- `").append(u.path("unit").asText("-")).append("`：")
                        .append(u.path("active").asText("-")).append("/")
                        .append(u.path("sub").asText("-"));
                if (u.hasNonNull("memory_mib")) {
                    out.append("（内存 ").append(u.path("memory_mib").asText()).append(" MiB）");
                }
                if (u.hasNonNull("next_run") && !u.path("next_run").asText("").isBlank()) {
                    out.append("｜下次触发 ").append(u.path("next_run").asText());
                }
                out.append("\n");
            }
        }
        return out.toString().strip();
    }

    static String formatCatalog(JsonNode root) {
        StringBuilder out = new StringBuilder();
        out.append("### 本地量化数据仓库（只读路径：`").append(root.path("data_dir").asText("/data/quant-history15")).append("`）\n");
        JsonNode summary = root.path("summary");
        if (summary.hasNonNull("as_of")) {
            out.append("- 盘点时间：").append(summary.path("as_of").asText()).append("\n");
        }
        JsonNode datasets = summary.path("datasets");
        if (datasets.isArray() && !datasets.isEmpty()) {
            out.append("\n#### 数据集概览\n");
            for (JsonNode ds : datasets) {
                out.append("- **").append(ds.path("kind").asText("-")).append("**：")
                        .append(ds.path("saved").asText("-")).append("/").append(ds.path("expected").asText("-"))
                        .append(" 文件｜区间 ").append(ds.path("start").asText("-"))
                        .append(" ~ ").append(ds.path("end").asText("-")).append("\n");
            }
        }
        JsonNode extra = root.path("extra_subdirs");
        if (extra.isArray() && !extra.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < extra.size(); i++) {
                if (i > 0) names.append(", ");
                names.append(extra.get(i).asText());
            }
            out.append("- **extra 子目录**：").append(names).append("\n");
        }

        String query = root.path("query").asText("");
        if (!query.isBlank()) {
            JsonNode matches = root.path("matches");
            out.append("\n#### 检索匹配（query=`").append(query).append("`，共 ")
                    .append(root.path("match_count").asInt(0)).append(" 项）\n");
            if (matches.isArray() && !matches.isEmpty()) {
                for (JsonNode m : matches) {
                    out.append("- `").append(m.path("rel_path").asText("-")).append("`");
                    if (m.has("rows")) {
                        out.append("｜行数=").append(m.path("rows").asLong());
                    }
                    if (m.has("date_start") || m.has("date_end")) {
                        out.append("｜日期=").append(m.path("date_start").asText("-"))
                                .append(" ~ ").append(m.path("date_end").asText("-"));
                    }
                    if (m.has("columns") && m.path("columns").isArray()) {
                        StringBuilder cols = new StringBuilder();
                        for (int i = 0; i < m.path("columns").size(); i++) {
                            if (i > 0) cols.append(", ");
                            cols.append(m.path("columns").get(i).asText());
                        }
                        out.append("｜列=[").append(cols).append("]");
                    }
                    out.append("\n");
                }
            } else {
                out.append("- 未找到匹配文件（说明本地仓库当前没有该标的/关键字对应的文件）。\n");
            }
        }
        return out.toString().strip();
    }

    static SandboxOutcome parseSandboxOutcome(JsonNode resp) {
        long durationMs = resp.path("duration_ms").asLong(0);
        String stdout = resp.path("stdout").asText("");
        String stderr = resp.path("stderr").asText("");
        String dataDir = resp.path("data_dir").asText("/data/quant-history15");
        boolean truncated = resp.path("truncated").asBoolean(false);
        if (resp.path("timed_out").asBoolean(false)) {
            return new SandboxOutcome.TimedOut(durationMs, resp.path("error").asText("执行超时"), stdout, stderr);
        }
        if (resp.path("ok").asBoolean(false)) {
            return new SandboxOutcome.Completed(durationMs, dataDir, stdout, stderr, truncated);
        }
        int exitCode = resp.path("exit_code").asInt(-1);
        String error = resp.path("error").asText("");
        return new SandboxOutcome.Failed(exitCode, durationMs, error, stdout, stderr);
    }

    private static String formatSandboxCompleted(SandboxOutcome.Completed c) {
        StringBuilder out = new StringBuilder();
        out.append("沙箱执行成功（耗时 ").append(c.durationMs()).append(" ms，数据目录 `")
                .append(c.dataDir()).append("`，离线只读沙箱）\n");
        if (!c.stdout().isBlank()) {
            out.append("\n【stdout】\n").append(c.stdout().strip());
        } else {
            out.append("\n（脚本无标准输出，请用 print 打印结果）");
        }
        if (!c.stderr().isBlank()) {
            out.append("\n\n【stderr】\n").append(c.stderr().strip());
        }
        if (c.truncated()) {
            out.append("\n\n（注：输出较长已截断）");
        }
        return out.toString();
    }

    private static String formatSandboxTimedOut(SandboxOutcome.TimedOut t) {
        StringBuilder out = new StringBuilder();
        out.append("沙箱执行超时（耗时 ").append(t.durationMs()).append(" ms）：").append(t.reason());
        if (!t.stdout().isBlank()) {
            out.append("\n【已输出 stdout】\n").append(t.stdout().strip());
        }
        if (!t.stderr().isBlank()) {
            out.append("\n【stderr】\n").append(t.stderr().strip());
        }
        return out.toString();
    }

    private static String formatSandboxFailed(SandboxOutcome.Failed f) {
        StringBuilder out = new StringBuilder();
        out.append("沙箱执行失败（exit=").append(f.exitCode()).append("，耗时 ").append(f.durationMs()).append(" ms）");
        if (!f.error().isBlank()) {
            out.append("：").append(f.error());
        }
        if (!f.stderr().isBlank()) {
            out.append("\n【stderr】\n").append(f.stderr().strip());
        }
        if (!f.stdout().isBlank()) {
            out.append("\n【stdout】\n").append(f.stdout().strip());
        }
        return out.toString();
    }

    private static JsonTransport socketTransport(String socketPath) {
        if (socketPath == null || socketPath.isBlank()) {
            return null;
        }
        Path path = Path.of(socketPath.trim());
        return payload -> UnixJsonClient.call(path, payload);
    }

    @FunctionalInterface
    public interface JsonTransport {
        JsonNode invoke(Map<String, Object> payload) throws Exception;
    }

    public sealed interface SandboxOutcome permits SandboxOutcome.Completed, SandboxOutcome.TimedOut, SandboxOutcome.Failed {
        record Completed(long durationMs, String dataDir, String stdout, String stderr, boolean truncated) implements SandboxOutcome {}
        record TimedOut(long durationMs, String reason, String stdout, String stderr) implements SandboxOutcome {}
        record Failed(int exitCode, long durationMs, String error, String stdout, String stderr) implements SandboxOutcome {}
    }
}
