package com.chinazhouwy.feishubot.task;

/** 领取后返回的任期快照:select 列顺序固定为 id, task_type, task_params, worker_id, fencing_token, execute_count。 */
public record TaskJob(String id, String taskType, String taskParams, String workerId, long fencingToken, int executeCount) {
}
