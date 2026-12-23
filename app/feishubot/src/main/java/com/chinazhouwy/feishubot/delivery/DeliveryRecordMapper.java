package com.chinazhouwy.feishubot.delivery;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 投递记录Mapper，单语句自动提交 */
@Mapper
public interface DeliveryRecordMapper {

    String COLUMNS = """
            request_id AS requestId, business_id AS businessId, step_no AS stepNo,
            action_type AS actionType, channel, request_params AS requestParams,
            response_result AS responseResult, status, attempts, last_error AS lastError
            """;

    /** 首次发送前登记为 IN_FLIGHT，尝试次数从 1 开始。 */
    @Insert("""
            INSERT INTO delivery_records
                (request_id, business_id, step_no, action_type, channel, request_params,
                 response_result, status, attempts, last_error, created_time, updated_time)
            VALUES (#{requestId}, #{businessId}, #{stepNo}, #{actionType}, #{channel}, #{requestParams},
                    NULL, 'IN_FLIGHT', 1, NULL, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """)
    int insert(@Param("requestId") String requestId, @Param("businessId") String businessId,
               @Param("stepNo") int stepNo, @Param("actionType") String actionType,
               @Param("channel") String channel, @Param("requestParams") String requestParams);

    @Select("SELECT " + COLUMNS + " FROM delivery_records WHERE request_id = #{requestId}")
    DeliveryRecord findByRequestId(@Param("requestId") String requestId);

    @Select("SELECT " + COLUMNS + " FROM delivery_records WHERE business_id = #{businessId} AND step_no = #{stepNo}")
    DeliveryRecord findByBusinessStep(@Param("businessId") String businessId, @Param("stepNo") int stepNo);

    /** 只有明确未受理的请求可以登记下一次发送，清空旧响应与错误。 */
    @Update("""
            UPDATE delivery_records
            SET status = 'IN_FLIGHT', attempts = attempts + 1, response_result = NULL, last_error = NULL,
                updated_time = UTC_TIMESTAMP(3)
            WHERE request_id = #{requestId} AND status = 'RETRYABLE' AND attempts = #{expectAttempts}
            """)
    int claimRetry(@Param("requestId") String requestId, @Param("expectAttempts") int expectAttempts);

    /** 状态和次数必须同时匹配，防止旧查询覆盖新一轮的结果。 */
    @Update("""
            UPDATE delivery_records
            SET status = #{result.status},
                response_result = CASE WHEN #{result.status} IN ('UNKNOWN', 'MANUAL')
                    THEN COALESCE(#{result.responseResult}, response_result) ELSE #{result.responseResult} END,
                last_error = CASE WHEN #{result.status} IN ('UNKNOWN', 'MANUAL')
                    THEN COALESCE(#{result.lastError}, last_error) ELSE #{result.lastError} END,
                updated_time = UTC_TIMESTAMP(3)
            WHERE request_id = #{requestId}
              AND status = #{expectStatus} AND attempts = #{expectAttempts}
            """)
    int casResult(@Param("requestId") String requestId,
                  @Param("expectStatus") DeliveryStatus expectStatus,
                  @Param("expectAttempts") int expectAttempts,
                  @Param("result") DeliveryResult result);
}
