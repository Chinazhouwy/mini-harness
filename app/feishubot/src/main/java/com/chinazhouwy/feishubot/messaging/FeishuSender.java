package com.chinazhouwy.feishubot.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.Client;
import com.lark.oapi.service.im.v1.resource.MessageReaction;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionReqBody;
import com.lark.oapi.service.im.v1.model.DeleteMessageReactionReq;
import com.lark.oapi.service.im.v1.model.Emoji;
import com.lark.oapi.service.im.v1.enums.MsgTypeEnum;
import com.lark.oapi.service.im.v1.enums.ReceiveIdTypeEnum;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageResp;
import com.lark.oapi.service.im.v1.model.ext.MessageText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 通过官方 SDK 将 AI 回复渲染为飞书 Card JSON 2.0（{@code interactive} + {@code markdown} 组件）发回原会话。
 * 原生支持加粗、标题、代码块与 GFM 表格；若卡片接口返回非 0 状态码或超长，自动降级为纯文本保证不丢回复。
 */
public final class FeishuSender {
    private static final Logger log = LoggerFactory.getLogger(FeishuSender.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_CARD_MARKDOWN_CHARS = 24_000;
    private static final Pattern LEADING_BOT_PREFIX = Pattern.compile("^【[^】]{1,16}】\\s*");
    private static final Pattern BOLD_WITH_PADDING = Pattern.compile("\\*\\*\\s*([^\\n*]+?)\\s*\\*\\*");

    private final MessageReaction reactions;
    private final Delivery delivery;
    private final IdempotentDelivery idempotentDelivery;
    private final RawDelivery rawDelivery;

    public FeishuSender(Client client) {
        Objects.requireNonNull(client, "client 不能为空");
        this.reactions = client.im().v1().messageReaction();
        this.delivery = (chatId, text) -> sendViaClient(client, chatId, text, null);
        this.idempotentDelivery = (chatId, text, uuid) -> sendViaClient(client, chatId, text, uuid);
        this.rawDelivery = (chatId, msgType, content, uuid) -> sendRawViaClient(client, chatId, msgType, content, uuid);
    }

    /** 离线测试可直接注入记录器，无需 mock 飞书 SDK 或发真实网络请求。 */
    public FeishuSender(Delivery delivery) {
        this(delivery, null);
    }

    FeishuSender(Delivery delivery, MessageReaction reactions) {
        this.reactions = reactions;
        this.delivery = Objects.requireNonNull(delivery, "delivery 不能为空");
        this.idempotentDelivery = (chatId, text, uuid) -> delivery.send(chatId, text);
        this.rawDelivery = (chatId, msgType, content, uuid) -> {
            delivery.send(chatId, content);
            return "test-msg-" + (uuid == null ? UUID.randomUUID() : uuid);
        };
    }

    private FeishuSender(IdempotentDelivery idempotentDelivery, MessageReaction reactions) {
        this.reactions = reactions;
        this.idempotentDelivery = Objects.requireNonNull(idempotentDelivery, "delivery 不能为空");
        this.delivery = (chatId, text) -> idempotentDelivery.send(chatId, text, null);
        this.rawDelivery = (chatId, msgType, content, uuid) -> {
            idempotentDelivery.send(chatId, content, uuid);
            return "test-msg-" + (uuid == null ? UUID.randomUUID() : uuid);
        };
    }

    /** 离线测试可注入支持幂等 UUID 观测的发送替身（可选注入 Typing 反应替身）。 */
    public static FeishuSender withIdempotentDelivery(IdempotentDelivery delivery) {
        return new FeishuSender(delivery, null);
    }

    public static FeishuSender withIdempotentDelivery(IdempotentDelivery delivery, MessageReaction reactions) {
        return new FeishuSender(delivery, reactions);
    }

    /** Tie the native typing reaction to one inbound message, never to a whole chat. */
    public AutoCloseable typing(String messageId) {
        if (reactions == null) return null;
        try {
            var result = reactions.create(CreateMessageReactionReq.newBuilder().messageId(messageId)
                    .createMessageReactionReqBody(CreateMessageReactionReqBody.newBuilder()
                            .reactionType(Emoji.newBuilder().emojiType("Typing").build()).build()).build());
            if (!result.success()) {
                log.warn("飞书运行标识添加失败 code={}", result.getCode());
                return null;
            }
            String id = result.getData().getReactionId();
            return () -> {
                try {
                    var removed = reactions.delete(DeleteMessageReactionReq.newBuilder()
                            .messageId(messageId).reactionId(id).build());
                    if (!removed.success()) log.warn("飞书运行标识撤回失败 code={}", removed.getCode());
                } catch (Exception e) {
                    log.warn("飞书运行标识撤回异常 {}", e.getClass().getSimpleName());
                }
            };
        } catch (Exception e) {
            log.warn("飞书运行标识添加异常 {}", e.getClass().getSimpleName());
            return null;
        }
    }

    public void sendText(String chatId, String text) throws Exception {
        String safeText = text == null || text.isBlank() ? "（空消息）" : text;
        delivery.send(chatId, safeText);
    }

    /** 带稳定飞书幂等 UUID 发送卡片/文本消息，重试时传相同 UUID 避免重复投递。 */
    public void sendText(String chatId, String text, String idempotencyUuid) throws Exception {
        String safeText = text == null || text.isBlank() ? "（空消息）" : text;
        idempotentDelivery.send(chatId, safeText, idempotencyUuid);
    }

    /** 发送原始交互卡片 JSON 并返回飞书 message_id（用于卡片回调溯源登记）。 */
    public String sendRawCard(String chatId, String cardJson, String idempotencyUuid) throws Exception {
        return rawDelivery.send(chatId, MsgTypeEnum.MSG_TYPE_INTERACTIVE, cardJson, idempotencyUuid);
    }

    /** 发送纯文本消息并返回飞书 message_id（用于尾盘简短提醒等无需卡片的场景）。 */
    public String sendPlainText(String chatId, String text, String idempotencyUuid) throws Exception {
        String safeText = text == null || text.isBlank() ? "（空消息）" : text;
        String content = MessageText.newBuilder()
                .text(FeishuMessageCodec.escapeJsonString(safeText))
                .build();
        return rawDelivery.send(chatId, MsgTypeEnum.MSG_TYPE_TEXT, content, idempotencyUuid);
    }

    /** 将模型回复规范化为飞书 Card JSON 2.0，去除多余机器人前缀并修正模型常见加粗空格瑕疵。 */
    static String normalizeMarkdown(String raw) {
        String stripped = LEADING_BOT_PREFIX.matcher(raw.strip()).replaceFirst("");
        // 修正 LLM 偶尔输出 `**1. 标题 **`（末尾带空格导致飞书不识别加粗）的情况。
        return BOLD_WITH_PADDING.matcher(stripped).replaceAll("**$1**");
    }

    static String buildCardJson(String rawText) {
        String markdown = normalizeMarkdown(rawText);
        String[] parts = markdown.split("\n──────────\n", 2);
        var elements = parts.length == 2 && parts[0].startsWith("模型 · ")
                ? List.of(Map.of("tag", "markdown", "content", "**" + parts[0] + "**"),
                          Map.of("tag", "hr"),
                          Map.of("tag", "markdown", "content", parts[1]))
                : List.of(Map.of("tag", "markdown", "content", markdown));
        Map<String, Object> card = Map.of(
                "schema", "2.0",
                "config", Map.of(
                        "wide_screen_mode", true,
                        "update_multi", true
                ),
                "body", Map.of(
                        "elements", elements
                )
        );
        try {
            return JSON.writeValueAsString(card);
        } catch (Exception e) {
            throw new IllegalStateException("序列化飞书卡片 JSON 失败", e);
        }
    }

    private static void sendViaClient(Client client, String chatId, String safeText, String idempotencyUuid)
            throws Exception {
        String effectiveUuid = (idempotencyUuid == null || idempotencyUuid.isBlank()) ? null : idempotencyUuid;
        String textUuid = effectiveUuid;
        if (safeText.length() <= MAX_CARD_MARKDOWN_CHARS) {
            String cardJson = buildCardJson(safeText);
            CreateMessageResp cardResp = createMessage(client, chatId, MsgTypeEnum.MSG_TYPE_INTERACTIVE, cardJson, effectiveUuid);
            if (cardResp != null && cardResp.success()) {
                return;
            }
            String code = cardResp == null ? "null" : String.valueOf(cardResp.getCode());
            String msg = cardResp == null ? "null response" : cardResp.getMsg();
            log.warn("飞书交互卡片发送失败（code={}, msg={}），自动降级为纯文本", code, msg);
            if (effectiveUuid != null) {
                textUuid = UUID.nameUUIDFromBytes((effectiveUuid + ":text").getBytes(StandardCharsets.UTF_8)).toString();
            }
        }
        String content = MessageText.newBuilder()
                .text(FeishuMessageCodec.escapeJsonString(safeText))
                .build();
        CreateMessageResp resp = createMessage(client, chatId, MsgTypeEnum.MSG_TYPE_TEXT, content, textUuid);
        if (resp == null || !resp.success()) {
            String code = resp == null ? "null" : String.valueOf(resp.getCode());
            String msg = resp == null ? "null response" : resp.getMsg();
            String requestId = resp == null ? "" : resp.getRequestId();
            throw new IllegalStateException("飞书发送消息失败 code=" + code + ", msg=" + msg + ", requestId=" + requestId);
        }
    }

    private static String sendRawViaClient(Client client, String chatId, MsgTypeEnum type,
                                           String content, String idempotencyUuid) throws Exception {
        CreateMessageResp resp = createMessage(client, chatId, type, content, idempotencyUuid);
        if (resp == null || !resp.success()) {
            String code = resp == null ? "null" : String.valueOf(resp.getCode());
            String msg = resp == null ? "null response" : resp.getMsg();
            String requestId = resp == null ? "" : resp.getRequestId();
            throw new IllegalStateException("飞书发送消息失败 code=" + code + ", msg=" + msg + ", requestId=" + requestId);
        }
        return resp.getData() == null ? "" : resp.getData().getMessageId();
    }

    private static CreateMessageResp createMessage(Client client, String chatId, MsgTypeEnum type,
                                                   String content, String idempotencyUuid)
            throws Exception {
        CreateMessageReq req = CreateMessageReq.newBuilder()
                .receiveIdType(ReceiveIdTypeEnum.CHAT_ID.getValue())
                .createMessageReqBody(CreateMessageReqBody.newBuilder()
                        .receiveId(chatId)
                        .msgType(type.getValue())
                        .content(content)
                        .uuid(idempotencyUuid == null || idempotencyUuid.isBlank()
                                ? UUID.randomUUID().toString() : idempotencyUuid)
                        .build())
                .build();
        return client.im().v1().message().create(req);
    }

    @FunctionalInterface
    public interface Delivery {
        void send(String chatId, String text) throws Exception;
    }

    @FunctionalInterface
    public interface IdempotentDelivery {
        void send(String chatId, String text, String idempotencyUuid) throws Exception;
    }

    @FunctionalInterface
    private interface RawDelivery {
        String send(String chatId, MsgTypeEnum type, String content, String idempotencyUuid) throws Exception;
    }
}
