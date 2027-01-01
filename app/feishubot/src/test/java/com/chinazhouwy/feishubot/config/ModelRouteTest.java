package com.chinazhouwy.feishubot.config;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ModelRouteTest {
    @Test void routeOverridesStayLocalToTheTask() {
        var cfg = new ModelConfig("dummy", ModelConfig.OPENCODE_GO_BASE, ModelConfig.OPENCODE_GO_MODEL);
        var env = Map.of("MINIHARNESS_SUBAGENT_PRIMARY", "worker",
                "MINIHARNESS_SUBAGENT_BACKUP", "spare");
        for (var task : ModelConfig.Task.values()) {
            var expected = switch (task) {
                case CHAT -> new ModelConfig.Route("deepseek-v4.1-flash#high","minimax-m4#high");
                case SUBAGENT -> new ModelConfig.Route("worker","spare");
                case SCHEDULED -> new ModelConfig.Route("minimax-m4#high","deepseek-v4-pro#high");
                default -> new ModelConfig.Route("deepseek-v4.1-flash-fast#high","minimax-m4#high");
            };
            assertEquals(expected, cfg.route(task, env));
        }
    }

    @Test void rejectsDuplicateAndExternalRoutes() {
        assertThrows(IllegalArgumentException.class, () -> new ModelConfig.Route("same", "same"));
        assertThrows(IllegalArgumentException.class, () -> new ModelConfig.Route("a", "https://other"));
        assertThrows(IllegalArgumentException.class, () -> new ModelConfig.Route("glm-5.3#low", "glm-5.3#high"));
        assertThrows(IllegalArgumentException.class, () -> ModelConfig.Target.parse("deepseek-v4-pro#low"));
        assertThrows(IllegalArgumentException.class, () -> ModelConfig.Target.parse("kimi-k3.1-pro#medium"));
        assertEquals("high", ModelConfig.Target.parse("minimax-m4#high").effort());
        var external = new ModelConfig("opencode_go", "dummy", "https://other", "flash");
        assertThrows(IllegalArgumentException.class, () -> external.route(ModelConfig.Task.CHAT));
    }

    @Test void scheduledOverridesRequireStableIdsAndAPair() {
        var env = Map.of("MINIHARNESS_TASK_7ABF1357_1111_4444_ABCD_FFFFFFFFFFFF", "one,two");
        assertEquals(new ModelConfig.Route("one", "two"),
                ModelConfig.scheduledOverrides(env).get("7abf1357-1111-4444-abcd-ffffffffffff"));
        assertThrows(IllegalArgumentException.class, () ->
                ModelConfig.scheduledOverrides(Map.of("MINIHARNESS_TASK_typo", "one")));
    }
}
