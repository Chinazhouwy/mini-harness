package com.chinazhouwy.feishubot.delivery;

import java.io.IOException;

/** 渠道客户端 */
public interface DeliveryClient {

    /** 渠道标识 */
    String channel();

    /** 使用同一业务流水发送，只有明确未受理时才能返回 RETRYABLE。 */
    DeliveryResult send(String requestId, String requestParams) throws IOException;

    /** 按流水号查询。暂时查不到应返回 UNKNOWN，渠道不支持查询时返回 MANUAL。 */
    default DeliveryResult query(String requestId) throws IOException {
        return new DeliveryResult(DeliveryStatus.MANUAL, null, null);
    }
}
