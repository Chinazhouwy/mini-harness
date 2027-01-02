package com.chinazhouwy.feishubot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证 QuantResearchTool.runStudy(idea, jobId) 的 Unix Domain Socket 契约与 retryable 错误分类。 */
class QuantResearchStudySocketTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String VALID_JOB_ID = "0123456789abcdef0123456789abcdef";

    @TempDir
    Path tempDir;

    @Test
    void sends32CharLowercaseHexJobIdAndParsesSuccessReply() throws Exception {
        String okJson = """
                {
                  "ok": true,
                  "model": "deepseek-v4.1-flash",
                  "plan": {"capital": 10000, "cooldown": 5, "series": "", "nav_lag": 0},
                  "results": [
                    {
                      "id": "run-001",
                      "name": "512890 60日均线",
                      "start": "2022-01-04",
                      "end": "2025-12-31",
                      "strategy": {"trades": 12, "gain": 18.5, "cagr": 4.3, "drawdown": -7.2},
                      "hold": {"gain": 15.1}
                    }
                  ]
                }
                """;
        AtomicReference<JsonNode> received = new AtomicReference<>();
        QuantResearchTool.StudyReply reply = callWithMockSocket(okJson, received,
                sock -> QuantResearchTool.runStudy(sock, "自主研究 512890 60日均线", VALID_JOB_ID));

        assertThat(received.get().path("idea").asText()).isEqualTo("自主研究 512890 60日均线");
        assertThat(received.get().path("job_id").asText()).isEqualTo(VALID_JOB_ID);
        assertThat(reply.model()).isEqualTo("deepseek-v4.1-flash");
        assertThat(reply.text()).contains("512890 60日均线").contains("run-001").contains("+18.50%");
    }

    @Test
    void legacyCallWithoutJobIdOmitsJobIdField() throws Exception {
        String okJson = """
                {
                  "ok": true,
                  "model": "deepseek-v4.1-flash-fast",
                  "plan": {"capital": 10000, "cooldown": 3, "series": "", "nav_lag": 0},
                  "results": [
                    {
                      "id": "run-legacy",
                      "name": "510300 基线",
                      "start": "2023-01-03",
                      "end": "2025-12-31",
                      "strategy": {"trades": 4, "gain": 10.0, "cagr": 3.2, "drawdown": -5.0},
                      "hold": {"gain": 9.0}
                    }
                  ]
                }
                """;
        AtomicReference<JsonNode> received = new AtomicReference<>();
        QuantResearchTool.StudyReply reply = callWithMockSocket(okJson, received,
                sock -> QuantResearchTool.runStudy(sock, "自主研究 510300", null));

        assertThat(received.get().path("idea").asText()).isEqualTo("自主研究 510300");
        assertThat(received.get().has("job_id")).isFalse();
        assertThat(reply.model()).isEqualTo("deepseek-v4.1-flash-fast");
    }

    @Test
    void validatesJobIdFormatStrictly() {
        assertThatThrownBy(() -> QuantResearchTool.runStudy("自主研究 512890", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> QuantResearchTool.runStudy("自主研究 512890", "0123456789ABCDEF0123456789ABCDEF"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> QuantResearchTool.runStudy("自主研究 512890", "short-hex"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> QuantResearchTool.runStudy("自主研究 512890", "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void distinguishesRetryableAndNonRetryableSocketErrors() throws Exception {
        AtomicReference<JsonNode> req1 = new AtomicReference<>();
        assertThatThrownBy(() -> callWithMockSocket(
                "{\"ok\":false,\"error\":\"upstream 429\",\"retryable\":true}",
                req1,
                sock -> QuantResearchTool.runStudy(sock, "自主研究 512890", VALID_JOB_ID)))
                .isInstanceOf(QuantResearchTool.StudyException.class)
                .satisfies(ex -> assertThat(((QuantResearchTool.StudyException) ex).retryable()).isTrue());

        AtomicReference<JsonNode> req2 = new AtomicReference<>();
        assertThatThrownBy(() -> callWithMockSocket(
                "{\"ok\":false,\"error\":\"unsupported factor\",\"retryable\":false}",
                req2,
                sock -> QuantResearchTool.runStudy(sock, "自主研究 512890", VALID_JOB_ID)))
                .isInstanceOf(QuantResearchTool.StudyException.class)
                .satisfies(ex -> assertThat(((QuantResearchTool.StudyException) ex).retryable()).isFalse());

        AtomicReference<JsonNode> req3 = new AtomicReference<>();
        assertThatThrownBy(() -> callWithMockSocket(
                "{\"ok\":false,\"error\":\"missing retryable flag\"}",
                req3,
                sock -> QuantResearchTool.runStudy(sock, "自主研究 512890", VALID_JOB_ID)))
                .isInstanceOf(QuantResearchTool.StudyException.class)
                .satisfies(ex -> assertThat(((QuantResearchTool.StudyException) ex).retryable()).isFalse());

        AtomicReference<JsonNode> req4 = new AtomicReference<>();
        assertThatThrownBy(() -> callWithMockSocket(
                "not-valid-json",
                req4,
                sock -> QuantResearchTool.runStudy(sock, "自主研究 512890", VALID_JOB_ID)))
                .isInstanceOf(QuantResearchTool.StudyException.class)
                .satisfies(ex -> assertThat(((QuantResearchTool.StudyException) ex).retryable()).isFalse());

        Path missingSocket = tempDir.resolve("missing.sock");
        assertThatThrownBy(() -> QuantResearchTool.runStudy(missingSocket, "自主研究 512890", VALID_JOB_ID))
                .isInstanceOf(QuantResearchTool.StudyException.class)
                .satisfies(ex -> assertThat(((QuantResearchTool.StudyException) ex).retryable()).isTrue());
    }

    private interface SocketCall<T> {
        T call(Path socketPath) throws Exception;
    }

    private static <T> T callWithMockSocket(String responseBody,
                                            AtomicReference<JsonNode> receivedReq,
                                            SocketCall<T> call) throws Exception {
        Path sock = Path.of("/tmp", "mh-study-test-" + System.nanoTime() + ".sock");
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
                    client.write(ByteBuffer.wrap(responseBody.getBytes(StandardCharsets.UTF_8)));
                } catch (Exception ignored) {
                }
            });
            try {
                return call.call(sock);
            } finally {
                serverThread.join(3_000);
            }
        } finally {
            Files.deleteIfExists(sock);
        }
    }
}
