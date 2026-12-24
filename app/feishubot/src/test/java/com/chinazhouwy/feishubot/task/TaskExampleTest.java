package com.chinazhouwy.feishubot.task;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.Mockito.*;

class TaskExampleTest {

    @Test
    void 提交并执行一条通知任务() {
        TaskJobMapper mapper = mock(TaskJobMapper.class);
        TaskJobService service = new TaskJobService(mapper, 30000, 300000, 1000, 3);
        TaskEngine engine = new TaskEngine(service, List.of(new PrintNotice()), 1, 1, 10, 1000, 30000, "worker",
                mock(TaskPlanService.class), 0);

        try {
            // 最多执行 3 次，null 表示立即可领取。
            String id = service.submit("PRINT_NOTICE", "您的订单已支付", 3, null);

            // 用内存中的任务模拟数据库返回的领取结果。
            TaskJob job = new TaskJob(id, "PRINT_NOTICE", "您的订单已支付", "worker", 1L, 1);
            when(mapper.lockDueWaitingBatch("worker", 1)).thenReturn(List.of(id));
            when(mapper.selectSnapshots(List.of(id))).thenReturn(List.of(job));
            when(mapper.finish(job, "SUCCESS", 1000L)).thenReturn(1);

            // 应用中由 Spring 定时触发，这里手动执行一轮。
            engine.poll();
            verify(mapper, timeout(3000)).finish(job, "SUCCESS", 1000L);
        } finally {
            engine.shutdown();
        }
    }

    static class PrintNotice implements TaskHandler {
        @Override
        public String taskType() {
            return "PRINT_NOTICE"; // 对应提交时的任务类型
        }

        @Override
        public TaskResult handle(TaskJob job) {
            System.out.println(job.taskParams());
            return TaskResult.SUCCESS;
        }
    }
}
