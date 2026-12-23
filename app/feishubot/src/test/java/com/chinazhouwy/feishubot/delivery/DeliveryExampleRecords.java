package com.chinazhouwy.feishubot.delivery;

/** 每个短信示例只保存一个业务步骤，真实数据库并发行为由 DeliveryMySqlTest 验证。 */
public final class DeliveryExampleRecords implements DeliveryRecordMapper {
    private volatile DeliveryRecord row;

    @Override
    public int insert(String requestId, String businessId, int stepNo, String actionType,
                      String channel, String requestParams) {
        row = new DeliveryRecord(requestId, businessId, stepNo, actionType, channel, requestParams,
                null, DeliveryStatus.IN_FLIGHT, 1, null);
        return 1;
    }

    @Override
    public DeliveryRecord findByBusinessStep(String businessId, int stepNo) {
        return row != null && row.businessId().equals(businessId) && row.stepNo() == stepNo ? row : null;
    }

    @Override
    public DeliveryRecord findByRequestId(String requestId) {
        return row != null && row.requestId().equals(requestId) ? row : null;
    }

    @Override
    public int casResult(String requestId, DeliveryStatus expected, int attempts, DeliveryResult result) {
        if (findByRequestId(requestId) == null || row.status() != expected || row.attempts() != attempts) {
            return 0;
        }
        row = new DeliveryRecord(requestId, row.businessId(), row.stepNo(), row.actionType(),
                row.channel(), row.requestParams(), result.responseResult(), result.status(), attempts, result.lastError());
        return 1;
    }

    @Override
    public int claimRetry(String requestId, int attempts) {
        throw new AssertionError("示例只允许查询原流水，不能重新发送短信");
    }
}
