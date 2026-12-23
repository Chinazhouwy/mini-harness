package com.chinazhouwy.feishubot.task;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/** 所有 SQL 以数据库 UTC_TIMESTAMP(3) 为时钟；租约时长用毫秒入参但以微秒(INTERVAL ... MICROSECOND)计算。 */
@Mapper
public interface TaskJobMapper {

    @Insert("""
            INSERT INTO task_jobs (id, task_type, task_params, status, worker_id, fencing_token,
                lease_expires_time, execute_count, max_execute_count, next_execute_time, created_time, updated_time)
            VALUES (#{id}, #{taskType}, #{taskParams}, 'WAITING', NULL, 0, NULL, 0,
                COALESCE(#{maxExecuteCount}, DEFAULT(max_execute_count)),
                COALESCE(#{nextTime}, UTC_TIMESTAMP(3)), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
            """)
    int insert(@Param("id") String id, @Param("taskType") String taskType, @Param("taskParams") String taskParams,
               @Param("maxExecuteCount") Integer maxExecuteCount, @Param("nextTime") LocalDateTime nextTime);

    /** 行锁独占: 选租约过期的 RUNNING（未耗尽）。 */
    @Select("""
            SELECT id FROM task_jobs
            WHERE status = 'RUNNING' AND lease_expires_time <= UTC_TIMESTAMP(3) AND execute_count < max_execute_count
            ORDER BY lease_expires_time, id
            LIMIT 1 FOR UPDATE SKIP LOCKED
            """)
    String lockExpiredRunning();

    /** 行锁独占: 选到期的 WAITING（未耗尽）。 */
    @Select("""
            SELECT id FROM task_jobs
            WHERE status = 'WAITING' AND next_execute_time <= UTC_TIMESTAMP(3) AND execute_count < max_execute_count
            ORDER BY next_execute_time, id
            LIMIT 1 FOR UPDATE SKIP LOCKED
            """)
    String lockDueWaiting();

    /** 领取：调用方已持行锁，按 id 原子递增任期并写租约，每领取一次 execute_count+1。 */
    @Update("""
            UPDATE task_jobs
            SET status = 'RUNNING', worker_id = #{workerId}, fencing_token = fencing_token + 1,
                lease_expires_time = UTC_TIMESTAMP(3) + INTERVAL (#{leaseMillis} * 1000) MICROSECOND,
                execute_count = execute_count + 1, updated_time = UTC_TIMESTAMP(3)
            WHERE id = #{id}
            """)
    int claimUpdate(@Param("id") String id, @Param("workerId") String workerId, @Param("leaseMillis") long leaseMillis);

    /** 在领取事务内读取本次任期，避免读到接管者的版本。 */
    @Select("""
            SELECT id, task_type, task_params, worker_id, fencing_token, execute_count
            FROM task_jobs WHERE id = #{id}
            """)
    TaskJob selectSnapshot(@Param("id") String id);

    @Update("""
            UPDATE task_jobs
            SET lease_expires_time = UTC_TIMESTAMP(3) + INTERVAL (#{leaseMillis} * 1000) MICROSECOND,
                updated_time = UTC_TIMESTAMP(3)
            WHERE id = #{id} AND status = 'RUNNING' AND worker_id = #{workerId}
              AND fencing_token = #{token} AND lease_expires_time > UTC_TIMESTAMP(3)
            """)
    int renew(@Param("id") String id, @Param("workerId") String workerId, @Param("token") long token,
              @Param("leaseMillis") long leaseMillis);

    /**
     * 统一回写：仅匹配有效租约与任期。status 由调用方传入(SUCCESS/FAILED/WAITING)。
     * WAITING(重试)只清归属并延后 next_execute_time；耗尽判定不做，交由独立扫描处理。
     */
    @Update("""
            UPDATE task_jobs
            SET status = #{status},
                next_execute_time = CASE WHEN #{status} = 'WAITING'
                                         THEN UTC_TIMESTAMP(3) + INTERVAL (#{retryDelayMillis} * 1000) MICROSECOND
                                         ELSE next_execute_time END,
                worker_id = NULL, lease_expires_time = NULL, updated_time = UTC_TIMESTAMP(3)
            WHERE id = #{job.id} AND status = 'RUNNING' AND worker_id = #{job.workerId}
              AND fencing_token = #{job.fencingToken} AND lease_expires_time > UTC_TIMESTAMP(3)
            """)
    int finish(@Param("job") TaskJob job, @Param("status") String status,
               @Param("retryDelayMillis") long retryDelayMillis);

    /** 耗尽扫描: WAITING 且次数耗尽且到期，限量转 FAILED。 */
    @Update("""
            UPDATE task_jobs
            SET status = 'FAILED', worker_id = NULL, lease_expires_time = NULL, updated_time = UTC_TIMESTAMP(3)
            WHERE status = 'WAITING' AND execute_count >= max_execute_count
              AND next_execute_time <= UTC_TIMESTAMP(3)
            ORDER BY next_execute_time, id
            LIMIT #{limit}
            """)
    int failExhaustedWaiting(@Param("limit") int limit);

    /** 耗尽扫描: 租约过期 RUNNING 且次数耗尽，限量转 FAILED，不误伤有效运行任务。 */
    @Update("""
            UPDATE task_jobs
            SET status = 'FAILED', worker_id = NULL, lease_expires_time = NULL, updated_time = UTC_TIMESTAMP(3)
            WHERE status = 'RUNNING' AND execute_count >= max_execute_count
              AND lease_expires_time <= UTC_TIMESTAMP(3)
            ORDER BY lease_expires_time, id
            LIMIT #{limit}
            """)
    int failExhaustedExpired(@Param("limit") int limit);
}
