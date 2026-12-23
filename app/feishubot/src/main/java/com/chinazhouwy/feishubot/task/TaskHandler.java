package com.chinazhouwy.feishubot.task;

/** 业务执行入口，在事务外调用。返回枚举决定回写，抛异常时由引擎记录并视为 RETRY。 */
public interface TaskHandler {

    String taskType();

    TaskResult handle(TaskJob job) throws Exception;

    enum TaskResult { SUCCESS, RETRY, FAILED }
}
