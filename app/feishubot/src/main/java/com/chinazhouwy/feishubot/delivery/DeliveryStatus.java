package com.chinazhouwy.feishubot.delivery;

/** 投递状态 */
public enum DeliveryStatus {
    PENDING,  // 待确认，再次执行只查原流水
    SUCCESS,
    FAILED,     // 明确失败，停止自动处理
    RETRYABLE,  // 渠道确定未受理，允许下次重试
    MANUAL      // 等待人工核实
}
