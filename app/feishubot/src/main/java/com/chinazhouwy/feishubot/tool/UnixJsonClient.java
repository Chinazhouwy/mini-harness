package com.chinazhouwy.feishubot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** 基于 Java 21 原生 Unix Domain Socket 的单次 JSON 请求/响应客户端（带响应体大小上限保护）。 */
final class UnixJsonClient {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;

    private UnixJsonClient() {}

    static JsonNode call(Path socketPath, Map<String, Object> payload) throws IOException {
        if (!Files.exists(socketPath)) {
            throw new IOException("Unix 套接字不存在: " + socketPath);
        }
        String reqJson = JSON.writeValueAsString(payload) + "\n";
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(socketPath));
            ByteBuffer out = ByteBuffer.wrap(reqJson.getBytes(StandardCharsets.UTF_8));
            while (out.hasRemaining()) {
                channel.write(out);
            }
            channel.shutdownOutput();

            ByteArrayOutputStream response = new ByteArrayOutputStream();
            ByteBuffer buf = ByteBuffer.allocate(4096);
            int total = 0;
            while (true) {
                int n = channel.read(buf);
                if (n == -1) break;
                total += n;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("Unix 套接字响应超过上限 " + MAX_RESPONSE_BYTES + " 字节");
                }
                buf.flip();
                response.write(buf.array(), 0, buf.limit());
                buf.clear();
            }
            String body = response.toString(StandardCharsets.UTF_8).strip();
            if (body.isEmpty()) {
                throw new IOException("Unix 套接字返回了空响应");
            }
            JsonNode node = JSON.readTree(body);
            if (node == null || !node.isObject()) {
                throw new IOException("Unix 套接字返回了非 JSON 对象");
            }
            return node;
        }
    }
}
