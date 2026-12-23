package com.chinazhouwy.feishubot.delivery;

/** 投递状态，IN_FLIGHT仅内部使用，渠道不得返回 */
public enum DeliveryStatus {
    IN_FLIGHT,  // 已登记，发送结果尚未落库
    SUCCESS,
    FAILED,     // 明确失败，停止自动处理
    RETRYABLE,  // 渠道确定未受理，允许下次重试
    UNKNOWN,    // 只能查询，不能重发
    MANUAL      // 等待人工核实
}
