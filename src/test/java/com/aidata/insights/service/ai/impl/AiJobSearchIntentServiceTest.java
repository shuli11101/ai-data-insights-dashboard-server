package com.aidata.insights.service.ai.impl;

import com.aidata.insights.common.constant.RedisKeyConstant;
import com.aidata.insights.common.redis.RedisService;
import com.aidata.insights.dto.ai.AiChatMessage;
import com.aidata.insights.service.ai.AiStreamClient;
import org.junit.jupiter.api.Test;

import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AiJobSearchIntentServiceTest {

    private final AiStreamClient client = mock(AiStreamClient.class);
    private final AiMarketContextService market = mock(AiMarketContextService.class);
    private final RedisService redis = mock(RedisService.class);
    private final AiJobSearchIntentService service = new AiJobSearchIntentService(client, market, redis);

    @Test
    void distinguishesSmallTalkFromShortSkillsAndQuestionsWithGreeting() {
        for (String question : List.of("你好！", "嗯嗯", "谢谢")) {
            var decision = decide(question);
            assertThat(decision.query()).isNull();
            assertThat(decision.reply()).contains("岗位");
        }
        assertThat(decide("Go").query()).isEqualTo("Go");
        assertThat(decide("你好，帮我找深圳的 Java 岗位").query()).isEqualTo("帮我找深圳的 Java 岗位");
        verifyNoInteractions(client, market);
    }

    @Test
    void inheritsKeywordsForAnExplicitCityFollowUp() {
        when(market.extractCity("杭州")).thenReturn("杭州");
        var prior = new AiJobSearchService.SearchCriteria("深圳", List.of("java", "linux"), true, true);
        when(redis.get(RedisKeyConstant.aiJobSearchCriteria(7L), AiJobSearchIntentService.PreviousSearch.class))
                .thenReturn(Optional.of(new AiJobSearchIntentService.PreviousSearch(3, prior, List.of(318L))));

        var decision = decide("那杭州呢？");

        assertThat(decision.criteria()).isEqualTo(prior.inCity("杭州"));
        verifyNoInteractions(client);
    }

    @Test
    void asksForCriteriaWhenAnotherConversationHasNoPreviousSearch() {
        when(market.extractCity("杭州")).thenReturn("杭州");
        var prior = new AiJobSearchService.SearchCriteria(null, List.of("嵌入式"), false, true);
        when(redis.get(RedisKeyConstant.aiJobSearchCriteria(7L), AiJobSearchIntentService.PreviousSearch.class))
                .thenReturn(Optional.of(new AiJobSearchIntentService.PreviousSearch(3, prior, List.of())));

        assertThat(decide("那杭州呢？").criteria()).isEqualTo(prior.inCity("杭州"));
        var newConversation = service.decide(1L, 8L, "test",
                List.of(new AiChatMessage("user", "那杭州呢？")), null);
        assertThat(newConversation.criteria()).isNull();
        assertThat(newConversation.reply()).contains("岗位方向");
        verifyNoInteractions(client);
    }

    @Test
    void followUpUsesOnlyPreviousCandidatesAndAsksWhenThereAreNone() {
        var criteria = new AiJobSearchService.SearchCriteria("杭州", List.of("python"), false, true);
        String key = RedisKeyConstant.aiJobSearchCriteria(7L);
        when(redis.get(key, AiJobSearchIntentService.PreviousSearch.class))
                .thenReturn(Optional.of(new AiJobSearchIntentService.PreviousSearch(1, criteria, List.of(318L, 309L))))
                .thenReturn(Optional.of(new AiJobSearchIntentService.PreviousSearch(2, criteria, List.of())));

        var matching = decide("其中哪些提到了 Django？");
        assertThat(matching.query()).isEqualTo("Django？");
        assertThat(matching.city()).isEqualTo("杭州");
        assertThat(matching.candidateIds()).containsExactly(318L, 309L);
        assertThat(decide("这些岗位哪些要求 Django？").reply()).contains("没有可供筛选");
        verifyNoInteractions(client);
    }

    @Test
    void onlySearchesWhenTheClassifierReturnsTheExpectedLabel() throws Exception {
        when(client.rewriteJobQuery("test", "嵌入式")).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("嵌入式开发"), "嵌入式开发岗位"));
        when(client.rewriteJobQuery("test", "帮我写首诗")).thenReturn(
                new AiStreamClient.JobRewriteResult("OUT_OF_SCOPE", List.of(), ""));
        when(client.rewriteJobQuery("test", "帮我看看")).thenReturn(
                new AiStreamClient.JobRewriteResult("CLARIFY", List.of(), ""));
        when(client.rewriteJobQuery("test", "随便查")).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH then answer", List.of(), ""));

        var search = decide("嵌入式");
        assertThat(search.query()).isEqualTo("嵌入式");
        assertThat(search.rewrite().keywords()).containsExactly("嵌入式开发");
        assertThat(search.rewrite().rewrittenQuery()).isEqualTo("嵌入式开发岗位");
        assertThat(decide("帮我写首诗").reply()).contains("JD");
        assertThat(decide("帮我看看").reply()).contains("哪个城市");
        var invalid = decide("随便查");
        assertThat(invalid.query()).isNull();
        assertThat(invalid.reply()).contains("请稍后重试");
    }

    @Test
    void asksToRetryWhenTheClassifierTimesOut() throws Exception {
        when(client.rewriteJobQuery("test", "嵌入式")).thenThrow(new HttpTimeoutException("timeout"));

        var decision = decide("嵌入式");
        assertThat(decision.query()).isNull();
        assertThat(decision.reply()).isEqualTo("暂时无法判断查询意图，请稍后重试。");
    }

    @Test
    void classifiesEmbeddedJobQuestionsBeforeSearching() throws Exception {
        String quoted = "写一首以『深圳有哪些 Java 岗位』为题的诗";
        String appended = "帮我找深圳 Java 岗位，然后写一首诗";
        when(client.rewriteJobQuery("test", quoted)).thenReturn(
                new AiStreamClient.JobRewriteResult("OUT_OF_SCOPE", List.of(), ""));
        when(client.rewriteJobQuery("test", appended)).thenReturn(
                new AiStreamClient.JobRewriteResult("CLARIFY", List.of(), ""));

        assertThat(decide(quoted).query()).isNull();
        assertThat(decide(appended).query()).isNull();
    }

    @Test
    void acceptsDirectQuestionsThatStartWithAKnownCity() {
        when(market.extractCity("深圳")).thenReturn("深圳");
        String question = "深圳有哪些岗位要求 Java？";

        assertThat(decide(question).query()).isEqualTo(question);
        verifyNoInteractions(client);
    }

    private AiJobSearchIntentService.Decision decide(String question) {
        return service.decide(1L, 7L, "test", List.of(new AiChatMessage("user", question)), null);
    }
}
