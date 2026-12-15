package com.aidata.insights.service.ai.impl;

import com.aidata.insights.common.constant.RedisKeyConstant;
import com.aidata.insights.common.redis.RedisService;
import com.aidata.insights.config.properties.AiProperties;
import com.aidata.insights.dto.ai.AiChatMessage;
import com.aidata.insights.entity.AiConversation;
import com.aidata.insights.entity.AiMessage;
import com.aidata.insights.mapper.ai.AiMessageMapper;
import com.aidata.insights.mapper.ai.AiConversationMapper;
import com.aidata.insights.service.ai.AiStreamClient;
import org.junit.jupiter.api.Test;

import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AiJobSearchIntentServiceTest {

    // 不依赖上次搜索缓存也能换城，当前指定的上海优先于旧筛选杭州。
    @Test
    void changesCityFromSummaryWithoutCachedCriteria() throws Exception {
        when(market.extractCity("上海")).thenReturn("上海");
        when(client.rewriteJobQuery("t", "那上海呢", "杭州 Java 不外包", List.of())).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("Java"), "上海 Java 不外包"));
        var decision = service.decide("杭州 Java 不外包", 7L, "t",
                List.of(new AiChatMessage("user", "那上海呢")), "杭州");
        assertThat(decision.city()).isEqualTo("上海");
        assertThat(decision.query()).isEqualTo("上海 Java 不外包");
    }

    // 改写的输入完全相同才复用；切换历史、摘要或单轮请求时缓存键不同。
    @Test
    void separatesRewriteCacheByHistoryAndSummary() throws Exception {
        var gateway = new AiStreamClient(properties, new com.fasterxml.jackson.databind.ObjectMapper(), redis);
        var hit = new AiStreamClient.JobRewriteResult("SEARCH", List.of("UI"), "网页UI");
        when(redis.get(org.mockito.ArgumentMatchers.anyString(), eq(AiStreamClient.JobRewriteResult.class)))
                .thenReturn(Optional.of(hit));
        var ui = List.of(new AiChatMessage("user", "设计"));
        gateway.rewriteJobQuery("a", "网页的", "杭州", ui);
        gateway.rewriteJobQuery("b", "网页的", "杭州", ui);
        gateway.rewriteJobQuery("c", "网页的", "上海", ui);
        gateway.rewriteJobQuery("d", "网页的", "杭州", List.of(new AiChatMessage("user", "测试")));
        gateway.rewriteJobQuery("e", "网页的");
        var keys = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(redis, org.mockito.Mockito.times(5)).get(keys.capture(), eq(AiStreamClient.JobRewriteResult.class));
        var values = keys.getAllValues();
        assertThat(values.get(0)).isEqualTo(values.get(1));
        assertThat(values.subList(1, 5)).doesNotHaveDuplicates();
    }

    // 当前追问与历史分开发送，使用补全后的问题检索。
    @Test
    void rewritesShortFollowUpWithHistoryAndSummary() throws Exception {
        var history = List.of(new AiChatMessage("user", "我喜欢做网站UI"),
                new AiChatMessage("assistant", "有游戏UI岗位"));
        var messages = new java.util.ArrayList<>(history);
        messages.add(new AiChatMessage("user", "网页的"));
        when(client.rewriteJobQuery("t", "网页的", "杭州", history)).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("网页设计"), "杭州网页UI设计岗位"));
        assertThat(service.decide("杭州", 7L, "t", messages, null).query()).isEqualTo("杭州网页UI设计岗位");
    }

    // 转到 UI 话题后，只保留最近一轮正文，不修改原消息。
    @Test
    void extractsPreviousTurnWithoutSources() {
        var question = new AiChatMessage("user", "我喜欢做网站UI，有什么推荐吗");
        var answer = new AiChatMessage("assistant", "有游戏UI岗位\n\n**检索到的岗位**\n- 游戏UI");
        var current = new AiChatMessage("user", "网页的");
        properties.setRewriteHistoryMessages(2);
        var history = service.recentHistory(List.of(
                new AiChatMessage("user", "采集商品价格"), new AiChatMessage("assistant", "爬虫"),
                question, answer, current));
        assertThat(history).extracting(AiChatMessage::getContent)
                .containsExactly(question.getContent(), "有游戏UI岗位");
        assertThat(answer.getContent()).contains("检索到的岗位");
    }

    // 连续提问按条保留，窗口关闭时只处理当前问题。
    @Test
    void skipsIncompleteTurn() {
        var user = new AiChatMessage("user", "网页的");
        assertThat(service.recentHistory(List.of(user))).isEmpty();
        assertThat(service.recentHistory(List.of(user, user, user))).hasSize(2);
        properties.setRewriteHistoryMessages(0);
        assertThat(service.recentHistory(List.of(user, user))).isEmpty();
    }

    // 默认窗口滑动时淘汰最早一轮，截断长回答时保留完整表情。
    @Test
    void slidesSixMessagesAndLimitsAnswers() {
        var messages = new java.util.ArrayList<AiChatMessage>();
        for (int i = 1; i <= 4; i++) {
            messages.add(new AiChatMessage("user", "问题" + i));
            messages.add(new AiChatMessage("assistant", "答".repeat(299) + "😀结尾"));
        }
        messages.add(new AiChatMessage("user", "当前问题"));
        var history = service.recentHistory(messages);
        assertThat(history).hasSize(6);
        assertThat(history.get(0).getContent()).isEqualTo("问题2");
        assertThat(history.get(5).getContent()).isEqualTo("答".repeat(299) + "😀");
    }

    private final AiStreamClient client = mock(AiStreamClient.class);
    private final AiMarketContextService market = mock(AiMarketContextService.class);
    private final RedisService redis = mock(RedisService.class);
    private final AiProperties properties = new AiProperties();
    private final AiMessageMapper mapper = mock(AiMessageMapper.class);
    private final AiConversationMapper conversations = mock(AiConversationMapper.class);
    private final AiJobSearchIntentService service = new AiJobSearchIntentService(
            client, market, redis, properties, mapper, conversations);

    // 17 条历史减去窗口 6 条，分成 10 条和 1 条两批。
    @Test
    void savesSummaryInOrderAndStopsOnConflict() throws Exception {
        var conversation = new AiConversation();
        conversation.setId(7L);
        var history = java.util.stream.IntStream.range(0, 17).mapToObj(this::message).toList();
        when(mapper.findUnsummarized(7L, -1, 17)).thenReturn(history);
        when(client.summarizeJobs(eq("t"), eq(null), anyList())).thenReturn("杭州");
        when(client.summarizeJobs(eq("t"), eq("杭州"), anyList())).thenReturn("上海");
        when(conversations.advanceSummary(7L, null, 9, "杭州")).thenReturn(1, 0);
        service.refreshSummary(conversation, 17, "t");
        verify(conversations).advanceSummary(7L, 9, 10, "上海");

        // 再用同一旧版本启动时，第一批写入冲突后不再生成第二批。
        service.refreshSummary(conversation, 17, "t");
        verify(client, org.mockito.Mockito.times(2)).summarizeJobs(eq("t"), eq(null), anyList());
        verify(client).summarizeJobs(eq("t"), eq("杭州"), anyList());
        verifyNoMoreInteractions(client);
    }

    // 摘要服务超时时不推进截止序号。
    @Test
    void retainsSummaryOnTimeout() throws Exception {
        var conversation = new AiConversation();
        conversation.setId(7L);
        properties.setRewriteHistoryMessages(0);
        when(mapper.findUnsummarized(7L, -1, 1)).thenReturn(List.of(message(0)));
        when(client.summarizeJobs(eq("t"), eq(null), anyList())).thenThrow(new HttpTimeoutException("timeout"));
        service.refreshSummary(conversation, 1, "t");
        verify(client).summarizeJobs(eq("t"), eq(null), anyList());
        verifyNoInteractions(conversations);
    }

    // 首次摘要从 0 开始，序号不连续时仍保留最后两条。
    @Test
    void skipsWindowByCountEvenWithSequenceGaps() {
        var conversation = new AiConversation();
        conversation.setId(7L);
        properties.setRewriteHistoryMessages(2);
        var history = List.of(message(0), message(1), message(4), message(8));
        when(mapper.findUnsummarized(7L, -1, 9)).thenReturn(history);
        assertThat(service.pendingSummaryMessages(conversation, 9))
                .extracting(AiMessage::getSeq).containsExactly(0, 1);
    }

    // 已总结到第 0 条时不能重新读取它，窗口恰好占满时无需生成摘要。
    @Test
    void resumesAfterSummaryAndExcludesCurrentQuestion() {
        var conversation = new AiConversation();
        conversation.setId(7L);
        conversation.setSummarySeq(0);
        when(mapper.findUnsummarized(7L, 0, 3)).thenReturn(List.of(message(1), message(2)));
        properties.setRewriteHistoryMessages(2);
        assertThat(service.pendingSummaryMessages(conversation, 3)).isEmpty();
        properties.setRewriteHistoryMessages(0);
        assertThat(service.pendingSummaryMessages(conversation, 3))
                .extracting(AiMessage::getSeq).containsExactly(1, 2);
    }

    // 构造只含序号的测试消息。
    private AiMessage message(int seq) {
        var message = new AiMessage();
        message.setSeq(seq);
        message.setRole("user");
        message.setContent("消息" + seq);
        return message;
    }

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
        var newConversation = service.decide(null, 8L, "test",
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
        return service.decide(null, 7L, "test", List.of(new AiChatMessage("user", question)), null);
    }
}
