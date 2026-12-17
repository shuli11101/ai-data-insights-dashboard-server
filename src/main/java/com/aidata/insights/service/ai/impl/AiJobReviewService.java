package com.aidata.insights.service.ai.impl;

import com.aidata.insights.service.ai.AiStreamClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

// 用本轮提取的画像生成总结，只有用户明确要求时才附上新推荐。
@Service
@RequiredArgsConstructor
class AiJobReviewService {
    private final AiStreamClient client;
    private final AiJobSearchService searchService;
    private final ObjectMapper objectMapper;

    // 将总结和岗位清单依次交给聊天服务的 SSE 回调。
    void stream(Long userId, String conversationId, String traceId,
                AiJobSearchIntentService.Decision intent, Consumer<String> emit) throws Exception {
        // 没有历史或没有有效条件时直接引导用户补充需求。
        var review = intent.rewrite().review();
        if (review == null || !hasConditions(review)) {
            emit.accept("这段对话里还没有足够的求职信息。你可以先告诉我想找的岗位方向或城市。");
            return;
        }

        // 只总结时不调用检索服务。没有匹配结果时仍把原因交给模型一起说明。
        String evidence = "";
        String sources = "";
        if (review.recommend()) {
            var result = searchService.searchForReview(review);
            evidence = result.emptyResponse() == null ? result.context() : result.emptyResponse();
            sources = result.sources();
        }

        // 画像已综合摘要和窗口，不再把历史回答和旧岗位清单重复发给模型。
        String content = objectMapper.writeValueAsString(Map.of(
                "question", intent.query(), "review", review, "evidence", evidence));
        client.stream(userId, conversationId, traceId, "jobReview",
                List.of(Map.of("role", "user", "content", content)), emit);

        // 只有本轮确实找到岗位时才追加可跳转的清单。
        if (!sources.isBlank()) {
            emit.accept(sources);
        }
    }

    // 城市、偏好或排除条件也可以单独总结，不强制要求已有岗位方向。
    private boolean hasConditions(AiStreamClient.JobReview review) {
        // 兼容旧响应中未提供的列表。
        return !CollectionUtils.isEmpty(review.directions()) || !CollectionUtils.isEmpty(review.cities())
                || !CollectionUtils.isEmpty(review.requirements()) || !CollectionUtils.isEmpty(review.preferences())
                || !CollectionUtils.isEmpty(review.exclusions());
    }
}
