package com.aidata.insights.service.ai.impl;

import com.aidata.insights.service.ai.AiStreamClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AiJobReviewServiceTest {
    private final AiStreamClient client = mock(AiStreamClient.class);
    private final AiJobSearchService search = mock(AiJobSearchService.class);
    private final AiJobReviewService service = new AiJobReviewService(client, search, new ObjectMapper());
    private final StringBuilder answer = new StringBuilder();

    // 构造回顾决策，模拟聊天服务逐段接收回复。
    private void runReview(AiStreamClient.JobReview review) throws Exception {
        // 复用真实决策结构，不连接外部模型。
        var rewrite = new AiStreamClient.JobRewriteResult("REVIEW", List.of(), "", List.of(), review);
        var decision = new AiJobSearchIntentService.Decision("总结", null, null, null, null, rewrite);
        service.stream(1L, "c", "t", decision, answer::append);
    }

    // 模拟模型收到本轮证据并输出两段文字。
    private void mockStream(String expected) throws Exception {
        // 核对内部场景和输入，验证回调顺序。
        doAnswer(call -> {
            assertThat(call.getArgument(4, List.class).toString()).contains(expected);
            Consumer<String> emit = call.getArgument(5);
            emit.accept("总结");
            emit.accept("完成");
            return null;
        }).when(client).stream(eq(1L), eq("c"), eq("t"), eq("jobReview"), anyList(), any());
    }

    // 空历史和空画像均直接提示补充信息。
    @Test
    void skipsEmptyReview() throws Exception {
        // 两种情况都不应调用模型和检索。
        runReview(null);
        runReview(new AiStreamClient.JobReview(List.of(), null, null, null, null, true));
        assertThat(answer.toString()).contains("求职信息");
        verifyNoInteractions(client, search);
    }

    // 只有城市也能总结，无需检索。
    @Test
    void summarizesWithoutSearch() throws Exception {
        // 确认模型收到城市信息且没有追加清单。
        mockStream("上海");
        runReview(new AiStreamClient.JobReview(null, List.of("上海"), null, null, null, false));
        assertThat(answer.toString()).isEqualTo("总结完成");
        verifyNoInteractions(search);
    }

    // 没有匹配结果时继续总结并传递原因。
    @Test
    void summarizesWithoutMatches() throws Exception {
        // 模拟检索返回空结果提示。
        mockStream("无匹配");
        when(search.searchForReview(any())).thenReturn(new AiJobSearchService.SearchResult("", "", "无匹配"));
        runReview(new AiStreamClient.JobReview(List.of("Java"), null, null, null, null, true));
        assertThat(answer.toString()).isEqualTo("总结完成");
    }

    // 有结果时在最后追加一次清单。
    @Test
    void appendsSourcesAfterSummary() throws Exception {
        // 证据供模型使用，清单通过回调单独追加。
        mockStream("岗位证据");
        when(search.searchForReview(any())).thenReturn(new AiJobSearchService.SearchResult("岗位证据", "清单", null));
        runReview(new AiStreamClient.JobReview(List.of("Java"), null, null, null, null, true));
        assertThat(answer.toString()).isEqualTo("总结完成清单");
    }
}
