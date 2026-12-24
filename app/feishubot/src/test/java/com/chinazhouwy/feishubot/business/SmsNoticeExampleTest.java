package com.chinazhouwy.feishubot.business;

import com.chinazhouwy.feishubot.delivery.DeliveryClient;
import com.chinazhouwy.feishubot.delivery.DeliveryExampleRecords;
import com.chinazhouwy.feishubot.delivery.DeliveryResult;
import com.chinazhouwy.feishubot.delivery.DeliveryService;
import com.chinazhouwy.feishubot.delivery.DeliveryStatus;
import com.chinazhouwy.feishubot.task.TaskEngine;
import com.chinazhouwy.feishubot.task.TaskHandler;
import com.chinazhouwy.feishubot.task.TaskJob;
import com.chinazhouwy.feishubot.task.TaskJobService;
import com.chinazhouwy.feishubot.task.TaskPlanService;
import com.chinazhouwy.feishubot.task.TaskHandler.TaskResult;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.SocketTimeoutException;
import java.util.List;

import static org.mockito.Mockito.*;

/** 真实调度引擎和投递服务，任务存取、投递记录和短信渠道用测试替身。 */
class SmsNoticeExampleTest {

    record SmsNoticeHandler(DeliveryService delivery, DeliveryClient sms) implements TaskHandler {
        @Override
        public String taskType() {
            return "SEND_SMS";
        }

        @Override
        public TaskResult handle(TaskJob job) {
            String orderId = job.taskParams();
            DeliveryResult result = delivery.execute(orderId, 10, taskType(), "您的订单已支付", sms);

            return switch (result.status()) {
                case SUCCESS -> TaskResult.SUCCESS;
                case RETRYABLE, PENDING -> TaskResult.RETRY;
                case FAILED, MANUAL -> TaskResult.FAILED;
            };
        }
    }

    @Test
    void 短信发送超时后再次调度只查结果不重发() throws Exception {
        DeliveryClient sms = mock(DeliveryClient.class);
        when(sms.channel()).thenReturn("SMS");
        when(sms.send(anyString(), anyString())).thenThrow(new SocketTimeoutException());
        when(sms.query(anyString())).thenReturn(
                new DeliveryResult(DeliveryStatus.PENDING, null, null),
                new DeliveryResult(DeliveryStatus.SUCCESS, "已送达", null));

        var handler = new SmsNoticeHandler(new DeliveryService(new DeliveryExampleRecords()), sms);
        var first = new TaskJob("T1", "SEND_SMS", "ORDER001", "worker", 1L, 1);
        var retry = new TaskJob("T1", "SEND_SMS", "ORDER001", "worker", 2L, 2);
        TaskJobService tasks = mock(TaskJobService.class);
        when(tasks.getTasks("worker", 1)).thenReturn(List.of(first)).thenReturn(List.of(retry));
        when(tasks.finish(any(), any())).thenReturn(true);

        // 每轮只领一个任务，手动触发两轮调度。
        var engine = new TaskEngine(tasks, List.of(handler), 2, 1, 100, 1000, 30000, "worker",
                mock(TaskPlanService.class), 0);
        try {
            engine.poll(); // 发送超时，第一次查询仍未知
            verify(tasks, timeout(3000)).finish(first, TaskResult.RETRY);
            verify(sms).query(anyString());

            engine.poll(); // 复用原流水号，第二次查询确认成功
            verify(tasks, timeout(3000)).finish(retry, TaskResult.SUCCESS);

            var requestId = ArgumentCaptor.forClass(String.class);
            verify(sms).send(requestId.capture(), eq("您的订单已支付"));
            verify(sms, times(2)).query(requestId.getValue());
        } finally {
            engine.shutdown();
        }
    }
}
