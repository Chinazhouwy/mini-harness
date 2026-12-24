package com.chinazhouwy.feishubot.task;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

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

    /** 批量锁行: 选租约过期的 RUNNING（未耗尽）。 */
    @Select("""
            SELECT id FROM task_jobs
            WHERE status = 'RUNNING' AND lease_expires_time <= UTC_TIMESTAMP(3)
              AND execute_count < max_execute_count
            ORDER BY lease_expires_time, id
            LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<String> lockExpiredRunningBatch(@Param("limit") int limit);

    /** 批量锁行: 选到期的 WAITING（未耗尽）；自己预留的到点可领，他人仅预留过期可领。 */
    @Select("""
            SELECT id FROM task_jobs
            WHERE status = 'WAITING' AND next_execute_time <= UTC_TIMESTAMP(3)
              AND execute_count < max_execute_count
              AND (worker_id IS NULL OR worker_id = #{workerId} OR lease_expires_time <= UTC_TIMESTAMP(3))
            ORDER BY next_execute_time, id
            LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<String> lockDueWaitingBatch(@Param("workerId") String workerId, @Param("limit") int limit);

    /** 批量领取：调用方已持行锁，递增任期与执行次数并重置租约和截止时间。 */
    @Update("""
            <script>
            UPDATE task_jobs
            SET status = 'RUNNING', worker_id = #{workerId}, fencing_token = fencing_token + 1,
                lease_expires_time = UTC_TIMESTAMP(3) + INTERVAL (LEAST(#{leaseMillis}, #{executionTimeoutMillis}) * 1000) MICROSECOND,
                execution_deadline = UTC_TIMESTAMP(3) + INTERVAL (#{executionTimeoutMillis} * 1000) MICROSECOND,
                execute_count = execute_count + 1, updated_time = UTC_TIMESTAMP(3)
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int claimBatch(@Param("ids") List<String> ids, @Param("workerId") String workerId,
                   @Param("leaseMillis") long leaseMillis, @Param("executionTimeoutMillis") long executionTimeoutMillis);

    /** 批量读取本次任期快照，按领取优先级顺序返回。 */
    @Select("""
            <script>
            SELECT id, task_type, task_params, worker_id, fencing_token, execute_count
            FROM task_jobs
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY FIELD(id<foreach collection="ids" item="id">, #{id}</foreach>)
            </script>
            """)
    List<TaskJob> selectSnapshots(@Param("ids") List<String> ids);

    /** 本机当前有效预留数（WAITING 且预留租约未过期）。 */
    @Select("""
            SELECT COUNT(*) FROM task_jobs
            WHERE status = 'WAITING' AND worker_id = #{workerId}
              AND lease_expires_time > UTC_TIMESTAMP(3)
              AND execute_count < max_execute_count
            """)
    int countActiveReserved(@Param("workerId") String workerId);

    /** 批量锁行: 选窗口内未来且未被有效预留的 WAITING（未耗尽）。 */
    @Select("""
            SELECT id FROM task_jobs
            WHERE status = 'WAITING'
              AND next_execute_time > UTC_TIMESTAMP(3)
              AND next_execute_time <= UTC_TIMESTAMP(3) + INTERVAL (#{windowMillis} * 1000) MICROSECOND
              AND execute_count < max_execute_count
              AND (lease_expires_time IS NULL OR lease_expires_time <= UTC_TIMESTAMP(3))
            ORDER BY next_execute_time, id
            LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<String> lockPrefetchable(@Param("windowMillis") long windowMillis, @Param("limit") int limit);

    /**
     * 批量预留：仅写归属与预留租约，不动任期、执行次数和 execution_deadline。
     * 预留截止 = min(now + leaseMillis, next_execute_time + graceMillis)，不无限续期。
     */
    @Update("""
            <script>
            UPDATE task_jobs
            SET worker_id = #{workerId},
                lease_expires_time = LEAST(
                    UTC_TIMESTAMP(3) + INTERVAL (#{leaseMillis} * 1000) MICROSECOND,
                    next_execute_time + INTERVAL (#{graceMillis} * 1000) MICROSECOND),
                updated_time = UTC_TIMESTAMP(3)
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int reserveBatch(@Param("ids") List<String> ids, @Param("workerId") String workerId,
                     @Param("leaseMillis") long leaseMillis, @Param("graceMillis") long graceMillis);

    /** 本机最近一个有效未来预留距数据库当前时间的毫秒数，无则 null。 */
    @Select("""
            SELECT TIMESTAMPDIFF(MICROSECOND, UTC_TIMESTAMP(3), MIN(next_execute_time)) DIV 1000
            FROM task_jobs
            WHERE status = 'WAITING' AND worker_id = #{workerId}
              AND next_execute_time > UTC_TIMESTAMP(3)
              AND lease_expires_time > UTC_TIMESTAMP(3)
              AND execute_count < max_execute_count
            """)
    Long selectNearestReservedDelayMillis(@Param("workerId") String workerId);

    record LeaseKey(String id, String workerId, long fencingToken) {}

    // 更新和复查使用相同条件，避免同一任务的不同任期相互干扰。
    String RENEWABLE = """
            WHERE (id, worker_id, fencing_token) IN
            <foreach collection="jobs" item="job" open="(" separator="," close=")">
                (#{job.id}, #{job.workerId}, #{job.fencingToken})
            </foreach>
              AND status = 'RUNNING' AND lease_expires_time > UTC_TIMESTAMP(3)
              AND execution_deadline > UTC_TIMESTAMP(3)
            """;

    @Update("""
            <script>
            UPDATE task_jobs
            SET lease_expires_time = LEAST(
                    UTC_TIMESTAMP(3) + INTERVAL (#{leaseMillis} * 1000) MICROSECOND,
                    execution_deadline),
                updated_time = UTC_TIMESTAMP(3)
            """ + RENEWABLE + "</script>")
    int renewBatch(@Param("jobs") List<TaskJob> jobs, @Param("leaseMillis") long leaseMillis);

    @Select("<script>SELECT id, worker_id, fencing_token FROM task_jobs " + RENEWABLE + "</script>")
    Set<LeaseKey> selectRenewable(@Param("jobs") List<TaskJob> jobs);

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
                worker_id = NULL, lease_expires_time = NULL, execution_deadline = NULL, updated_time = UTC_TIMESTAMP(3)
            WHERE id = #{job.id} AND status = 'RUNNING' AND worker_id = #{job.workerId}
              AND fencing_token = #{job.fencingToken} AND lease_expires_time > UTC_TIMESTAMP(3)
            """)
    int finish(@Param("job") TaskJob job, @Param("status") String status,
               @Param("retryDelayMillis") long retryDelayMillis);

    /** 耗尽扫描: WAITING 且次数耗尽且到期，限量转 FAILED。 */
    @Update("""
            UPDATE task_jobs
            SET status = 'FAILED', worker_id = NULL, lease_expires_time = NULL, execution_deadline = NULL,
                updated_time = UTC_TIMESTAMP(3)
            WHERE status = 'WAITING' AND execute_count >= max_execute_count
              AND next_execute_time <= UTC_TIMESTAMP(3)
            ORDER BY next_execute_time, id
            LIMIT #{limit}
            """)
    int failExhaustedWaiting(@Param("limit") int limit);

    /** 耗尽扫描: 租约过期 RUNNING 且次数耗尽，限量转 FAILED，不误伤有效运行任务。 */
    @Update("""
            UPDATE task_jobs
            SET status = 'FAILED', worker_id = NULL, lease_expires_time = NULL, execution_deadline = NULL,
                updated_time = UTC_TIMESTAMP(3)
            WHERE status = 'RUNNING' AND execute_count >= max_execute_count
              AND lease_expires_time <= UTC_TIMESTAMP(3)
            ORDER BY lease_expires_time, id
            LIMIT #{limit}
            """)
    int failExhaustedExpired(@Param("limit") int limit);
}
