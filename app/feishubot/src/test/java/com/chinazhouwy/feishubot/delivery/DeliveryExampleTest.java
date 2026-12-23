package com.chinazhouwy.feishubot.delivery;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DeliveryExampleTest {

    @Test
    void 同一订单的同一步骤只发送一次短信() {
        DeliveryService service = new DeliveryService(new DeliveryExampleRecords());
        SmsClient client = new SmsClient();

        // 第一次发送，第二次按订单号和步骤号读取历史响应。
        DeliveryResult first = service.execute(
                "ORDER001", 10, "SEND_SMS", "您的订单已支付", client);
        DeliveryResult second = service.execute(
                "ORDER001", 10, "SEND_SMS", "您的订单已支付", client);

        assertEquals(DeliveryStatus.SUCCESS, first.status());
        assertEquals(first, second);
        assertEquals(1, client.sendCount);
    }

    static class SmsClient implements DeliveryClient {
        private int sendCount;

        @Override
        public String channel() {
            return "SMS";
        }

        @Override
        public DeliveryResult send(String requestId, String requestParams) throws IOException {
            sendCount++;
            System.out.println("模拟发送短信 requestId=" + requestId + " 参数=" + requestParams);
            return new DeliveryResult(DeliveryStatus.SUCCESS, "短信已发送", null);
        }
    }
}
