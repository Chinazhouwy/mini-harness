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

    public Kind classify(String text) {
        try {
            var result = UnixJsonClient.call(Path.of("/run/quant-gemini.sock"),
                    Map.of("kind", "intent", "prompt", text));
            if (result.path("ok").asBoolean(false)) {
                return Kind.valueOf(result.path("text").asText().strip());
            }
            log.warn("Gemini 意图服务暂不可用");
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Gemini 意图识别失败 {}", e.getClass().getSimpleName());
        }
        return Kind.UNAVAILABLE;
    }
}
