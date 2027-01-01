package com.chinazhouwy.feishubot.tool;

import com.chinazhouwy.feishubot.config.ModelConfig;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuantModelRouteTest {
    final ModelConfig config = new ModelConfig("dummy", ModelConfig.OPENCODE_GO_BASE, "flash");
    final HttpClient client = mock(HttpClient.class);

    @Test void reportsModelActuallyUsed() throws Exception {
        var busy = mock(HttpResponse.class);
        when(busy.statusCode()).thenReturn(503);
        var ok = mock(HttpResponse.class);
        when(ok.statusCode()).thenReturn(200);
        when(ok.body()).thenReturn("{\"choices\":[{\"message\":{\"content\":\"{}\"}}]}");
        when(client.send(any(), any())).thenReturn(busy, ok);
        var result = QuantResearch.interpret("模拟", config, client);
        assertEquals(config.route(ModelConfig.Task.QUANT).backup().id(), result.model());
        verify(client, times(2)).send(any(), any());
    }

    @Test void badContentIsNotAProviderOutage() throws Exception {
        var invalid = mock(HttpResponse.class);
        when(invalid.statusCode()).thenReturn(200);
        when(invalid.body()).thenReturn("bad");
        when(client.send(any(), any())).thenReturn(invalid);
        assertThrows(IOException.class, () -> QuantResearch.interpret("模拟", config, client));
        verify(client).send(any(), any());
    }
}
