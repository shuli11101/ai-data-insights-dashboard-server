package com.aidata.insights.service.ai;

import com.aidata.insights.common.redis.RedisService;
import com.aidata.insights.config.properties.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AiStreamClientTimeoutTest {
    // 检查各请求实际携带的时限，并验证超时后的处理方式。
    @Test
    void isolatesRequestTimeouts() throws Exception {
        // 设置不同的时限，避免默认值相同时掩盖接口接错配置的问题。
        var properties = new AiProperties();
        properties.setVectorEnabled(true);
        properties.setRewriteTimeout(Duration.ofSeconds(31));
        properties.setSummaryTimeout(Duration.ofSeconds(32));
        properties.setVectorTimeout(Duration.ofSeconds(7));
        properties.setIntentTimeout(Duration.ofSeconds(9));

        // 只替换网络发送环节，保留真实的 HTTP 请求构建过程。
        var client = new AiStreamClient(properties, new ObjectMapper(), mock(RedisService.class));
        var http = mock(HttpClient.class);
        ReflectionTestUtils.setField(client, "httpClient", http);
        when(http.send(any(), any())).thenThrow(new HttpTimeoutException("模拟超时"));

        // 向量超时返回空结果，其他同步调用保留异常供上层处理。
        assertThrows(HttpTimeoutException.class, () -> client.rewriteJobQuery("t", "Java"));
        assertThrows(HttpTimeoutException.class, () -> client.summarizeJobs("t", null,
                List.of(Map.of("role", "user", "content", "Java"))));
        assertThat(client.searchJobVectors("Java", null)).isEmpty();
        assertThrows(HttpTimeoutException.class, () -> client.classifyJobSearch(1L, "t", "Java"));

        // 逐个核对调用顺序和请求时限，同时确保连接及流式配置未改变。
        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(4)).send(requests.capture(), any());
        assertThat(requests.getAllValues()).extracting(r -> r.timeout().orElseThrow().toSeconds())
                .containsExactly(31L, 32L, 7L, 9L);
        assertThat(properties.getConnectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(properties.getStreamTimeout()).isEqualTo(Duration.ofSeconds(180));
    }
}
