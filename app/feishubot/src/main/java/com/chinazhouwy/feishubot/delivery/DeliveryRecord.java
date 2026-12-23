package com.chinazhouwy.feishubot.delivery;

/** 投递记录，字段顺序与SELECT列顺序一致 */
public record DeliveryRecord(String requestId, String businessId, int stepNo,
                             String actionType, String channel, String requestParams,
                             String responseResult, DeliveryStatus status, int attempts,
                             String lastError) {
}
