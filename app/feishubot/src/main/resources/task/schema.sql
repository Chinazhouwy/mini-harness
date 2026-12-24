CREATE TABLE IF NOT EXISTS task_jobs (
    id                 VARCHAR(128)  NOT NULL COMMENT '任务唯一标识(UUID)',
    task_type          VARCHAR(128)  NOT NULL COMMENT '任务类型,用于路由处理器',
    task_params        TEXT          NULL     COMMENT '业务处理器接收的任务参数',
    status             VARCHAR(16)   NOT NULL DEFAULT 'WAITING' COMMENT '状态:WAITING/RUNNING/SUCCESS/FAILED',
    worker_id          VARCHAR(64)   NULL     COMMENT '预留或执行任务的机器ID,回写后清空',
    fencing_token      BIGINT        NOT NULL DEFAULT 0 COMMENT '任期号,每次领取递增,回写需匹配',
    lease_expires_time DATETIME(3)   NULL     COMMENT '预留或执行租约过期时间(UTC),回写后清空',
    execution_deadline DATETIME(3)   NULL     COMMENT '本次领取最大执行截止时间(UTC),领取/接管时重置,完成或耗尽后清空',
    execute_count      INT           NOT NULL DEFAULT 0 COMMENT '累计领取次数，包含首次及接管',
    max_execute_count  INT           NOT NULL DEFAULT 3 COMMENT '最多领取次数，包含首次',
    next_execute_time  DATETIME(3)   NOT NULL COMMENT '下次可领取时间(UTC)',
    created_time       DATETIME(3)   NOT NULL COMMENT '创建时间(UTC)',
    updated_time       DATETIME(3)   NOT NULL COMMENT '更新时间(UTC)',
    PRIMARY KEY (id),
    KEY idx_task_jobs_due (status, next_execute_time, id),
    KEY idx_task_jobs_reserved (worker_id, status, next_execute_time),
    KEY idx_task_jobs_lease (status, lease_expires_time, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS task_plans (
    id                VARCHAR(128)  NOT NULL COMMENT '计划唯一标识(UUID)',
    task_type         VARCHAR(128)  NOT NULL COMMENT '任务类型,用于路由处理器',
    task_params       TEXT          NULL     COMMENT '业务处理器接收的任务参数',
    max_execute_count INT           NULL     COMMENT '最多领取次数,为空时沿用任务默认',
    cron              VARCHAR(128)  NOT NULL COMMENT 'Spring 六段 cron 表达式',
    zone_id           VARCHAR(64)   NOT NULL COMMENT '计算 cron 使用的时区 ID',
    next_time         DATETIME(3)   NOT NULL COMMENT '下次生成时间(UTC)',
    PRIMARY KEY (id),
    KEY idx_task_plans_next (next_time, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
