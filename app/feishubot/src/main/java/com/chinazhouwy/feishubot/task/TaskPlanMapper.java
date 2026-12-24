package com.chinazhouwy.feishubot.task;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface TaskPlanMapper {

    /** 数据库 UTC 时钟，作为计划计算的基准。 */
    @Select("SELECT UTC_TIMESTAMP(3)")
    LocalDateTime selectNowUtc();

    @Insert("""
            INSERT INTO task_plans (id, task_type, task_params, max_execute_count, cron, zone_id, next_time)
            VALUES (#{id}, #{taskType}, #{taskParams}, #{maxExecuteCount}, #{cron}, #{zoneId}, #{nextTime})
            """)
    int insert(TaskPlan plan);

    /** 在事务内锁住计划，其他执行机跳过已锁定的行。 */
    @Select("""
            SELECT id, task_type, task_params, max_execute_count, cron, zone_id, next_time
            FROM task_plans
            WHERE next_time <= TIMESTAMPADD(MICROSECOND, #{windowMillis} * 1000, UTC_TIMESTAMP(3))
            ORDER BY next_time, id LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<TaskPlan> lockDue(@Param("limit") int limit, @Param("windowMillis") long windowMillis);

    @Update("UPDATE task_plans SET next_time = #{nextTime} WHERE id = #{id}")
    int updateNextTime(@Param("id") String id, @Param("nextTime") LocalDateTime nextTime);
}
