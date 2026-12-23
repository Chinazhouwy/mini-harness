package com.chinazhouwy.feishubot.delivery;

import java.io.IOException;
import java.util.UUID;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 独立提交发送记录，调用渠道时挂起上层事务。业务步骤以 (businessId, stepNo) 为幂等键。 */
@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class DeliveryService {

    private static final Logger log = LoggerFactory.getLogger(DeliveryService.class);

    private final DeliveryRecordMapper mapper;

    public DeliveryService(DeliveryRecordMapper mapper) {
        this.mapper = mapper;
    }

    /** 步骤按需创建：首次登记成功后才发送，后续调用按已保存状态恢复。 */
    public DeliveryResult execute(String businessId, int stepNo, String actionType,
                                  String requestParams, DeliveryClient client) {
        String channel = client.channel();
        if (StringUtils.isBlank(businessId)
                || StringUtils.isBlank(actionType)
                || requestParams == null
                || StringUtils.isBlank(channel)
           ) {
            throw new IllegalArgumentException("参数不能为空");
        }
        DeliveryRecord rec = mapper.findByBusinessStep(businessId, stepNo);
        if (rec == null) {
            String requestId = UUID.randomUUID().toString();
            try {
                mapper.insert(requestId, businessId, stepNo, actionType, channel, requestParams);
            } catch (DuplicateKeyException e) {
                DeliveryRecord concurrent = mapper.findByBusinessStep(businessId, stepNo);
                if (concurrent == null) {
                    throw e;
                }
                return resume(concurrent, actionType, requestParams, client);
            }
            return send(requestId, requestParams, 1, client);
        }
        return resume(rec, actionType, requestParams, client);
    }

    /** 仅原发送线程已停止后人工调用：核验指定尝试并查询，按 requestId 主键更新。 */
    public DeliveryResult reconcile(String requestId, DeliveryClient client, int attempts) {
        DeliveryRecord rec = reload(requestId);
        if (!client.channel().equals(rec.channel())) {
            throw new IllegalArgumentException("渠道不一致:" + requestId);
        }
        if (rec.status() != DeliveryStatus.IN_FLIGHT || rec.attempts() != attempts) {
            throw new IllegalStateException("状态或次数不匹配:" + requestId);
        }
        if (mapper.casResult(requestId, DeliveryStatus.IN_FLIGHT, attempts,
                new DeliveryResult(DeliveryStatus.UNKNOWN, rec.responseResult(), rec.lastError())) == 0) {
            return toResult(reload(requestId));
        }
        return query(requestId, attempts, client);
    }

    /** 同一步骤必须对应相同的动作、渠道和请求内容。 */
    private DeliveryResult resume(DeliveryRecord rec, String actionType, String requestParams,
                                  DeliveryClient client) {
        if (!actionType.equals(rec.actionType()) || !client.channel().equals(rec.channel())
                || !requestParams.equals(rec.requestParams())) {
            throw new IllegalArgumentException("步骤参数不一致:" + rec.businessId() + "#" + rec.stepNo());
        }
        return switch (rec.status()) {
            case RETRYABLE -> retry(rec, client); // 上次失败了，可以重试
            case UNKNOWN -> query(rec.requestId(), rec.attempts(), client); // 对方返回的结果未知，如果对方有查询接口，可以查询
            case IN_FLIGHT, SUCCESS, FAILED, MANUAL -> toResult(rec); // 直接返回结果
        };
    }

    /** 只有抢到本次重试权的线程才能发送，沿用原 requestId。 */
    private DeliveryResult retry(DeliveryRecord rec, DeliveryClient client) {
        if (mapper.claimRetry(rec.requestId(), rec.attempts()) == 0) {
            return toResult(reload(rec.requestId()));
        }
        return send(rec.requestId(), rec.requestParams(), rec.attempts() + 1, client);
    }

    /** 发送后按 IN_FLIGHT 条件落库；UNKNOWN 时继续查询，避免重复发送。 */
    private DeliveryResult send(String requestId, String requestParams, int attempts, DeliveryClient client) {
        DeliveryResult result = invoke("send", requestId, () -> client.send(requestId, requestParams));
        if (mapper.casResult(requestId, DeliveryStatus.IN_FLIGHT, attempts, result) == 0) {
            return toResult(reload(requestId));
        }
        if (result.status() == DeliveryStatus.UNKNOWN) {
            return query(requestId, attempts, client);
        }
        return result;
    }

    /** 查询可能与其他执行机并发，返回数据库中已确认的结果。 */
    private DeliveryResult query(String requestId, int attempts, DeliveryClient client) {
        DeliveryResult result = invoke("query", requestId, () -> client.query(requestId));
        if (result.status() != DeliveryStatus.UNKNOWN || result.responseResult() != null
                || result.lastError() != null) {
            mapper.casResult(requestId, DeliveryStatus.UNKNOWN, attempts, result);
        }
        return toResult(reload(requestId));
    }

    /** 共用调用逻辑：仅捕获 IOException 并保存类别，空结果视为异常。 */
    private DeliveryResult invoke(String phase, String requestId, Call call) {
        try {
            DeliveryResult result = call.run();
            if (result == null || result.status() == null) {
                throw new IllegalStateException("渠道返回空结果:" + requestId);
            }
            if (result.status() == DeliveryStatus.IN_FLIGHT) {
                throw new IllegalStateException("渠道不可返回IN_FLIGHT:" + requestId);
            }
            return result;
        } catch (IOException e) {
            log.warn("{}异常 requestId={} err={}", phase, requestId, e.getClass().getSimpleName());
            return new DeliveryResult(DeliveryStatus.UNKNOWN, null, phase + " IO异常:" + e.getClass().getSimpleName());
        }
    }

    private DeliveryRecord reload(String requestId) {
        DeliveryRecord rec = mapper.findByRequestId(requestId);
        if (rec == null) {
            throw new IllegalStateException("投递记录不存在:" + requestId);
        }
        return rec;
    }

    private DeliveryResult toResult(DeliveryRecord rec) {
        return new DeliveryResult(rec.status(), rec.responseResult(), rec.lastError());
    }

    @FunctionalInterface
    private interface Call {
        DeliveryResult run() throws IOException;
    }
}
