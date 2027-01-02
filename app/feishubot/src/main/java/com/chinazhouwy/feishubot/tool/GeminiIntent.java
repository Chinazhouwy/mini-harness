package com.chinazhouwy.feishubot.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/** Only a routing label crosses the boundary. No tool or order parameters are accepted. */
@Component
public final class GeminiIntent {
    private static final Logger log = LoggerFactory.getLogger(GeminiIntent.class);

    public enum Kind { CHAT, EXPLORE, BACKTEST, STATUS, FOLLOWUP, UNAVAILABLE }

    public static boolean isChannelCheck(String text) {
        String request = text.strip().toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", "");
        return request.matches("gemini(通道)?(状态|自检|可用吗|能用吗|正常吗)[?？。]*")
                || request.matches(".*gemini通道.*(排查|不可用|不通|异常|故障|连不上|能用|可用).*");
    }

    public static String channelReport(Kind result) {
        String live = result == Kind.UNAVAILABLE
                ? "本次 Gemini 意图识别未成功，原因未确认。不能据此判定登录失效或代理故障。"
                : "本次 Gemini Helium High 已返回意图分类，分类通道正常。";
        return live + "\n公开 ETF 回测规划另走 Gemini Neon XHigh，本次未测试。独立审核使用 quant_review，分类成功不代表审核已完成。";
    }

    public Kind classify(String text) {
        try {
            var result = UnixJsonClient.call(Path.of("/run/quant-gemini.sock"),
                    Map.of("kind", "intent", "prompt", text));
            if (result.path("ok").asBoolean(false) && "gemini-helium-high".equals(result.path("model").asText())) {
                return Kind.valueOf(result.path("text").asText().strip());
            }
            log.warn("Gemini 意图服务暂不可用");
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Gemini 意图识别失败 {}", e.getClass().getSimpleName());
        }
        return Kind.UNAVAILABLE;
    }
}
