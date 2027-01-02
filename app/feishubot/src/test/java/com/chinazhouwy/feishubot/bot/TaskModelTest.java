package com.chinazhouwy.feishubot.bot;

import com.chinazhouwy.feishubot.config.ModelConfig.Task;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskModelTest {
    @Test
    void studyLabelsIdentifyTheActualProvider() {
        assertTrue(ReplyModelMiddleware.formatGo("gemini-4-neon-xhigh", "OK")
                .startsWith("模型 · Google Antigravity · Gemini Neon XHigh"));
        assertTrue(ReplyModelMiddleware.formatGo("minimax-m4", "OK").contains("OpenCode Go"));
    }

    final Model primary = mock(Model.class);
    final Model backup = mock(Model.class);
    final ChatResponse chunk = ChatResponse.builder().id("test").build();
    final TaskModel route = new TaskModel(Task.CHAT, primary, backup, Duration.ofSeconds(1));

    private RuntimeException http(int status) {
        return OpenAIException.create(status, "test", null, null);
    }

    @Test void timeoutBeforeFirstChunk() {
        when(primary.stream(null,null,null)).thenReturn(Flux.never());
        when(backup.stream(null,null,null)).thenReturn(Flux.just(chunk));
        assertSame(chunk, route.stream(null,null,null).blockLast(Duration.ofSeconds(3)));
        verify(backup).stream(null,null,null);
    }

    @Test void stalledBackupRetriesOnlyThePendingInference() {
        var shortRoute = new TaskModel(Task.CHAT, primary, backup, Duration.ofMillis(60));
        when(primary.stream(null,null,null)).thenReturn(Flux.error(http(503)));
        when(backup.stream(null,null,null)).thenReturn(Flux.never(),Flux.just(chunk));
        assertSame(chunk, shortRoute.stream(null,null,null).blockLast(Duration.ofSeconds(2)));
        verify(primary).stream(null,null,null);
        verify(backup,times(2)).stream(null,null,null);
    }

    @Test void partialBackupCannotReplay() {
        when(primary.stream(null,null,null)).thenReturn(Flux.error(http(503)));
        var error = new java.net.SocketTimeoutException();
        when(backup.stream(null,null,null)).thenReturn(Flux.just(chunk).concatWith(Flux.error(error)));
        assertThrows(RuntimeException.class, () -> route.stream(null,null,null).blockLast());
        verify(backup).stream(null,null,null);
    }

    @Test void noReplayAfterFirstChunk() {
        var error = http(503);
        when(primary.stream(null,null,null)).thenReturn(Flux.just(chunk).concatWith(Flux.error(error)));
        assertSame(error, assertThrows(RuntimeException.class, () -> route.stream(null,null,null).blockLast()));
        verifyNoInteractions(backup);
    }

    @Test void failoverIsLazyAndScopedToOneTurn() {
        when(primary.stream(null,null,null)).thenThrow(http(429)).thenReturn(Flux.just(chunk));
        when(backup.stream(null,null,null)).thenReturn(Flux.just(chunk));
        Set<Task> turn = new HashSet<>();
        var stream = route.stream(null,null,null);
        verifyNoInteractions(backup);
        for (int i=0; i<2; i++) assertSame(chunk,
                stream.contextWrite(ctx -> ctx.put(TaskModel.Turn.class, new TaskModel.Turn("", turn))).blockLast());
        verify(primary).stream(null,null,null);
        verify(backup,times(2)).stream(null,null,null);
        assertSame(chunk, stream.blockLast());
        verify(primary,times(2)).stream(null,null,null);
    }

    @Test void backupFailureIsFinal() {
        when(primary.stream(null,null,null)).thenReturn(Flux.error(http(502)));
        var error = http(429);
        when(backup.stream(null,null,null)).thenReturn(Flux.error(error));
        assertSame(error, assertThrows(RuntimeException.class, () -> route.stream(null,null,null).blockLast()));
        verify(primary).stream(null,null,null);
        verify(backup).stream(null,null,null);
    }

    @Test void rejectsAuthAndInvalidRequestsWithoutSwitching() {
        for (int code : new int[]{400,401,403}) {
            var error = http(code);
            when(primary.stream(null,null,null)).thenReturn(Flux.error(error));
            assertSame(error, assertThrows(RuntimeException.class, () -> route.stream(null,null,null).blockLast()));
        }
        verifyNoInteractions(backup);
    }

    @Test void scheduledOverrideDoesNotAffectAnotherTask() {
        var custom = mock(Model.class);
        when(custom.stream(null,null,null)).thenReturn(Flux.just(chunk));
        when(primary.stream(null,null,null)).thenReturn(Flux.just(chunk));
        var selected = new TaskModel(Task.SCHEDULED, custom, backup, Duration.ofSeconds(1));
        var scheduled = new TaskModel(Task.SCHEDULED, primary, backup, Duration.ofSeconds(1),
                java.util.Map.of("one", selected));
        for (var id : new String[]{"one", "two"}) {
            scheduled.stream(null,null,null).contextWrite(ctx -> ctx.put(TaskModel.Turn.class,
                    new TaskModel.Turn(id, new HashSet<>()))).blockLast();
        }
        verify(custom).stream(null,null,null);
        verify(primary).stream(null,null,null);
        verifyNoInteractions(backup);
    }

    @Test void sdkHttpRateLimitFallsBackOnce() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        var requestBody = new java.util.concurrent.atomic.AtomicReference<byte[]>();
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            requestBody.set(exchange.getRequestBody().readAllBytes());
            var bytes = "{\"error\":{\"message\":\"busy\"}}".getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(429, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var sdk = OpenAIChatModel.builder().apiKey("dummy").modelName("mock-primary")
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1").stream(true)
                    .generateOptions(io.agentscope.core.model.GenerateOptions.builder().reasoningEffort("medium").executionConfig(
                            io.agentscope.core.model.ExecutionConfig.builder().maxAttempts(1).build()).build())
                    .build();
            when(backup.stream(any(),any(),any())).thenReturn(Flux.just(chunk));
            var routed = new TaskModel(Task.CHAT, sdk, backup, Duration.ofSeconds(10));
            var question = io.agentscope.core.message.Msg.builder().name("owner")
                    .role(io.agentscope.core.message.MsgRole.USER).textContent("test").build();
            assertSame(chunk, routed.stream(List.of(question), List.of(), null).blockLast(Duration.ofSeconds(5)));
            assertEquals(1, requests.get());
            var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(requestBody.get());
            assertEquals("medium", payload.path("reasoning_effort").asText());
            verify(backup).stream(any(),any(),any());
        } finally {
            server.stop(0);
        }
    }
}
