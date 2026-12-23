package com.chinazhouwy.feishubot.delivery;

/** 投递结果：当前状态、历史响应与最近一次错误 */
public record DeliveryResult(DeliveryStatus status, String responseResult, String lastError) {
    public DeliveryResult {
        if (status == DeliveryStatus.SUCCESS) {
            lastError = null;
        } else if (lastError != null && lastError.codePointCount(0, lastError.length()) > 1000) {
            lastError = lastError.substring(0, lastError.offsetByCodePoints(0, 1000));
        }
    }
}
