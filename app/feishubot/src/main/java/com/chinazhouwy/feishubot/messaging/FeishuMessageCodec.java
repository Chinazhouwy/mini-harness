package com.chinazhouwy.feishubot.messaging;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.StringJoiner;

/** 飞书消息 content 是 JSON 字符串；支持 text 纯文本与 post 富文本（桌面端复制/粘贴/带格式输入常见）。 */
public final class FeishuMessageCodec {
    private FeishuMessageCodec() {}

    public static boolean isSupportedMessageType(String messageType) {
        return "text".equals(messageType) || "post".equals(messageType);
    }

    /** 按消息类型提取纯文本：text 读 text 字段，post 提取标题与所有段落文本。 */
    public static String extractMessageText(String messageType, String content) {
        if ("post".equals(messageType)) {
            return extractPostText(content);
        }
        return extractText(content);
    }

    public static String extractText(String content) {
        if (content == null || content.isBlank()) return "";
        try {
            JsonObject object = JsonParser.parseString(content).getAsJsonObject();
            String text = object.has("text") && object.get("text").isJsonPrimitive()
                    ? object.get("text").getAsString() : "";
            return text == null ? "" : text.trim();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("飞书消息 content 不是合法 JSON", e);
        }
    }

    /** 解析飞书富文本（兼容直接 {title, content} 与带语言键 {zh_cn: {title, content}} 两种格式）。 */
    public static String extractPostText(String content) {
        if (content == null || content.isBlank()) return "";
        try {
            JsonObject root = JsonParser.parseString(content).getAsJsonObject();
            JsonObject body = unwrapPostBody(root);
            if (body == null) return "";
            StringJoiner lines = new StringJoiner("\n");
            if (body.has("title") && body.get("title").isJsonPrimitive()) {
                String title = body.get("title").getAsString().trim();
                if (!title.isEmpty()) lines.add(title);
            }
            if (body.has("content") && body.get("content").isJsonArray()) {
                for (JsonElement paraEl : body.getAsJsonArray("content")) {
                    if (!paraEl.isJsonArray()) continue;
                    StringBuilder line = new StringBuilder();
                    JsonArray nodes = paraEl.getAsJsonArray();
                    for (JsonElement nodeEl : nodes) {
                        if (!nodeEl.isJsonObject()) continue;
                        JsonObject node = nodeEl.getAsJsonObject();
                        String tag = node.has("tag") && node.get("tag").isJsonPrimitive()
                                ? node.get("tag").getAsString() : "";
                        switch (tag) {
                            case "text", "md", "code_block" -> appendText(line, node, "text");
                            case "a" -> {
                                appendText(line, node, "text");
                                if (node.has("href") && node.get("href").isJsonPrimitive()) {
                                    String href = node.get("href").getAsString().trim();
                                    if (!href.isEmpty() && !line.toString().contains(href)) {
                                        line.append(" (").append(href).append(")");
                                    }
                                }
                            }
                            case "at" -> {
                                // 跳过 @机器人 占位或保留非空名称，避免多余干扰。
                                if (node.has("user_name") && node.get("user_name").isJsonPrimitive()) {
                                    String name = node.get("user_name").getAsString().trim();
                                    if (!name.isEmpty()) line.append("@").append(name).append(' ');
                                }
                            }
                            default -> appendText(line, node, "text");
                        }
                    }
                    String text = line.toString().trim();
                    if (!text.isEmpty()) lines.add(text);
                }
            }
            return lines.toString().trim();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("飞书富文本 post content 不是合法 JSON", e);
        }
    }

    private static JsonObject unwrapPostBody(JsonObject root) {
        if (root.has("content") && root.get("content").isJsonArray()) {
            return root;
        }
        if (root.has("post") && root.get("post").isJsonObject()) {
            return unwrapPostBody(root.getAsJsonObject("post"));
        }
        for (String key : root.keySet()) {
            JsonElement child = root.get(key);
            if (child != null && child.isJsonObject()) {
                JsonObject obj = child.getAsJsonObject();
                if (obj.has("content") || obj.has("title")) {
                    return obj;
                }
            }
        }
        return null;
    }

    private static void appendText(StringBuilder out, JsonObject node, String field) {
        if (node.has(field) && node.get(field).isJsonPrimitive()) {
            out.append(node.get(field).getAsString());
        }
    }

    /** 转义后再交给官方 MessageText/JSON 构造，避免正文里的引号破坏 content JSON。 */
    public static String escapeJsonString(String text) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (ch < 0x20) out.append(String.format("\\u%04x", (int) ch));
                    else out.append(ch);
                }
            }
        }
        return out.toString();
    }
}
