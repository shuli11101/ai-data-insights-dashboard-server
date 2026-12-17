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

    // 复现先给城市、再补技能、最后换城市的连续三轮对话。
    @Test
    void keepsCityWhenUserAddsSkillAfterClarification() throws Exception {
        // 即便助手举例提到深圳、模型仅返回技能，也必须保留用户明确指定的北京。
        var city = new AiChatMessage("user", "我想看北京的");
        var hint = new AiChatMessage("assistant", "例如深圳有哪些 Java 岗位");
        var skill = new AiChatMessage("user", "java");
        when(market.extractCity("北京")).thenReturn("北京");
        when(client.rewriteJobQuery("t", "java", null, List.of(city, hint))).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("Java"), "Java岗位"));
        var first = service.decide(null, 7L, "t", List.of(city, hint, skill), null);
        assertThat(first.city()).isEqualTo("北京");
        assertThat(first.rewrite().keywords()).containsExactly("Java");

        // 换城市时上海优先于旧城市，保留模型从上文识别的技能。
        var answer = new AiChatMessage("assistant", "北京的 Java 岗位");
        var next = new AiChatMessage("user", "那上海呢");
        when(market.extractCity("上海")).thenReturn("上海");
        when(client.rewriteJobQuery("t", "那上海呢", null, List.of(city, hint, skill, answer))).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("Java"), "上海 Java岗位"));
        var second = service.decide(null, 7L, "t", List.of(city, hint, skill, answer, next), first.city());
        assertThat(second.city()).isEqualTo("上海");
        assertThat(second.rewrite().keywords()).containsExactly("Java");
    }

    // 含有城市名的否定条件不能成为强制城市筛选。
    @Test
    void ignoresExcludedCityWhenAddingSkill() throws Exception {
        // 城市词典能找到北京，但用户明确排除北京。
        var old = new AiChatMessage("user", "不考虑北京");
        when(market.extractCity("不考虑北京")).thenReturn("北京");
        when(client.rewriteJobQuery("t", "Java", null, List.of(old))).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("Java"), "Java岗位"));
        var decision = service.decide(null, 7L, "t", List.of(old, new AiChatMessage("user", "Java")), null);
        assertThat(decision.city()).isNull();
        assertThat(decision.rewrite()).isNotNull();
    }

    // 默认六条窗口外消息才触发一次摘要。
    @Test
    void waitsUntilSixMessagesLeaveWindow() throws Exception {
        // 共十一条历史，减去最近六条，只有五条待摘要。
        var conversation = new AiConversation();
        conversation.setId(7L);
        var rows = java.util.stream.IntStream.range(0, 12).mapToObj(this::message).toList();
        when(mapper.findUnsummarized(7L, -1, 11)).thenReturn(rows.subList(0, 11));
        service.refreshSummary(conversation, 11, "t");
        verifyNoInteractions(client, conversations);

        // 达到门槛后只提交前六条，最后一条序号为 5。
        when(mapper.findUnsummarized(7L, -1, 12)).thenReturn(rows);
        when(client.summarizeJobs(eq("t"), eq(null), anyList())).thenReturn("新摘要");
        service.refreshSummary(conversation, 12, "t");
        verify(conversations).advanceSummary(7L, null, 5, "新摘要");
    }

    // 前端只发当前问题时，补齐摘要与窗口之间尚未处理的消息。
    @Test
    void restoresPendingMessagesForRewrite() throws Exception {
        // 模拟窗口两条，另有一条尚未摘要，序号存在跳号。
        properties.setRewriteHistoryMessages(2);
        var conversation = new AiConversation();
        conversation.setId(7L);
        conversation.setSummary("杭州 Java");
        conversation.setSummarySeq(3);
        when(mapper.findRewriteHistory(7L, 3, 10)).thenReturn(List.of(message(4), message(7), message(9)));
        var history = List.of(new AiChatMessage("user", "消息4"), new AiChatMessage("user", "消息7"),
                new AiChatMessage("user", "消息9"));
        var current = new AiChatMessage("user", "最好有 Redis");
        when(client.rewriteJobQuery("t", current.getContent(), "杭州 Java", history)).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("Java"), "杭州 Java Redis"));

        // 旧摘要保留，三条历史均参与改写，当前问题只出现一次。
        var decision = service.decideForConversation(conversation, 10, "t", List.of(current), null);
        assertThat(decision.query()).isEqualTo("杭州 Java Redis");
    }

    // 补查失败时保留客户端窗口，避免影响正常回答。
    @Test
    void fallsBackToClientHistoryOnReadFailure() throws Exception {
        // 模拟数据库读取异常。
        var conversation = new AiConversation();
        conversation.setId(7L);
        when(mapper.findRewriteHistory(7L, -1, 2)).thenThrow(new IllegalStateException());
        var first = new AiChatMessage("user", "杭州 Java");
        var current = new AiChatMessage("user", "最好双休");
        when(client.rewriteJobQuery("t", current.getContent(), null, List.of(first))).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("Java"), "杭州 Java 双休"));

        // 使用历史原文补全用户追问。
        var decision = service.decideForConversation(conversation, 2, "t", List.of(first, current), null);
        assertThat(decision.query()).isEqualTo("杭州 Java 双休");
    }

    // 换方向时不用旧摘要，下一轮也不从助手的候选岗位继承城市。
    @Test
    void isolatesTopicAndFollowUp() throws Exception {
        // 原需求来自上海，切换后用户只表达了设计方向。
        var old = new AiChatMessage("user", "上海 Java");
        var change = new AiChatMessage("user", "换个方向，我想做UI设计");
        var answer = new AiChatMessage("assistant", "找到了上海的 UI 岗位");
        var follow = new AiChatMessage("user", "网页的");
        when(client.rewriteJobQuery("t", change.getContent())).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("UI"), "UI设计"));
        var first = service.decide("上海 Java", 7L, "t", List.of(old, change), null);
        assertThat(first.query()).isEqualTo(change.getContent());

        // 短追问只发送新方向，最终回答保留本话题对话，原始消息不变。
        var messages = List.of(old, change, answer, follow);
        when(client.rewriteJobQuery("t", "网页的", null, List.of(change))).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("网页设计"), "网页UI设计"));
        assertThat(service.decide("上海 Java", 7L, "t", messages, null).query()).isEqualTo("网页UI设计");
        assertThat(service.currentTopic(messages)).containsExactly(change, answer, follow);
        assertThat(messages).hasSize(4);
    }

    // 明确要求条件不变、换城市和助手提议换方向时均保留历史。
    @Test
    void preservesExplicitCarryOverAndCityChanges() {
        // 不将助手的建议视为话题切换。
        var messages = List.of(new AiChatMessage("user", "杭州 Java"),
                new AiChatMessage("assistant", "换个方向试试？"),
                new AiChatMessage("user", "换个方向，城市不变，找设计"),
                new AiChatMessage("user", "那上海呢？"));
        assertThat(service.currentTopic(messages)).isEqualTo(messages);
    }

    // 换方向的消息进入摘要时，旧摘要和同批旧条件均不能留下。
    @Test
    void resetsSummaryAtTopicBoundary() throws Exception {
        // 设置零窗口，使这两条消息同时进入摘要。
        properties.setRewriteHistoryMessages(0);
        var conversation = new AiConversation();
        conversation.setId(7L);
        conversation.setSummary("上海 Java");
        conversation.setSummarySeq(1);
        var change = message(3);
        change.setRole("user");
        change.setContent("换个方向，找设计");
        when(mapper.findUnsummarized(7L, 1, 4)).thenReturn(List.of(message(2), change));

        // 保留原摘要版本号做并发检查，仅重置模型读取的摘要内容。
        var batch = List.of(java.util.Map.of("role", "user", "content", change.getContent()));
        when(client.summarizeJobs("t", null, batch)).thenReturn("设计");
        service.refreshSummary(conversation, 4, "t");
        verify(conversations).advanceSummary(7L, 1, 3, "设计");
    }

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
        assertThat(decide("Java").query()).isEqualTo("Java");
        verifyNoInteractions(client, market);
    }

    // 有历史时用本轮明确提到的城市覆盖旧城市，方向由改写结果保留。
    @Test
    void overridesShanghaiWithBeijingForUiFollowUp() throws Exception {
        // 模拟用户从上海 UI 设计追问北京。
        String question = "那北京的呢";
        var first = new AiChatMessage("user", "我想看上海的UI设计。");
        when(market.extractCity("北京")).thenReturn("北京");
        when(client.rewriteJobQuery("t", question, null, List.of(first))).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("UI设计"), "北京 UI设计"));

        // 即使请求仍带上海，本轮检索也必须指定北京。
        var decision = service.decide(null, 7L, "t", List.of(first, new AiChatMessage("user", question)), "上海");
        assertThat(decision.city()).isEqualTo("北京");
        assertThat(decision.rewrite().keywords()).containsExactly("UI设计");
    }

    // 没有历史窗口时，常见换城说法都应复用同一组缓存条件。
    @Test
    void reusesUiCriteriaWithOptionalCityParticle() {
        // 模拟已保存的上海 UI 设计查询。
        var prior = new AiJobSearchService.SearchCriteria("上海", List.of("ui设计"), false, true);
        when(market.extractCity("北京")).thenReturn("北京");
        when(redis.get(RedisKeyConstant.aiJobSearchCriteria(7L), AiJobSearchIntentService.PreviousSearch.class))
                .thenReturn(Optional.of(new AiJobSearchIntentService.PreviousSearch(3, prior, List.of())));

        // 有无“的”均只替换城市，不调用模型。
        for (String question : List.of("那北京的呢", "那北京呢？", "那么北京的怎么样", "北京 的 呢？")) {
            assertThat(decide(question).criteria()).isEqualTo(prior.inCity("北京"));
        }
        verifyNoInteractions(client);
    }

    // 换城时保留多个必选关键词的匹配方式。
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

    // 验证摘要和窗口一起提交，回顾条件能够从 FastAPI 响应传递到决策对象。
    @Test
    void keepsReviewFromSummaryAndRecentMessages() throws Exception {
        // 按实际响应格式反序列化，模拟最近消息纠正旧城市。
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var result = mapper.readValue("""
                {"intent":"REVIEW","keywords":[],"rewrittenQuery":"","review":{
                "directions":["Java"],"cities":["上海"],"requirements":[],"preferences":["Redis"],
                "exclusions":["外包"],"recommend":true}}
                """, AiStreamClient.JobRewriteResult.class);
        String summary = "杭州 Java，最好用 Redis";
        String query = "总结并推荐岗位";
        var correction = new AiChatMessage("user", "改成上海，不考虑外包");
        when(client.rewriteJobQuery("t", query, summary, List.of(correction))).thenReturn(result);

        // 当前问题不重复放入历史，回顾数据随原改写结果保留。
        var decision = service.decide(summary, 7L, "t",
                List.of(correction, new AiChatMessage("user", query)), null);
        assertThat(decision.isReview()).isTrue();
        var review = decision.rewrite().review();
        assertThat(review.cities()).containsExactly("上海");
        assertThat(review.preferences()).containsExactly("Redis");
        assertThat(review.exclusions()).containsExactly("外包");
        assertThat(review.recommend()).isTrue();

        // 旧缓存缺少 review 字段时仍可读取。
        var cached = mapper.readValue("{\"intent\":\"SEARCH\",\"keywords\":[]}", AiStreamClient.JobRewriteResult.class);
        assertThat(cached.review()).isNull();
    }

    // 验证回顾请求保留原问题并交给回顾服务。
    @Test
    void recognizesReviewAndKeepsQuestion() throws Exception {
        // 模拟 FastAPI 返回没有检索条件的回顾意图。
        String question = "总结一下我刚才问过的岗位";
        when(client.rewriteJobQuery("test", question)).thenReturn(
                new AiStreamClient.JobRewriteResult("REVIEW", List.of(), ""));

        // 回顾服务负责生成回答，意图判断不再提供临时回复。
        var review = decide(question);
        assertThat(review.isReview()).isTrue();
        assertThat(review.query()).isEqualTo(question);
        assertThat(review.reply()).isNull();
    }

    // 验证快速查询和普通搜索均不会被误判为历史回顾。
    @Test
    void excludesDirectAndRewrittenSearchFromReview() throws Exception {
        // 独立技能词跳过改写，判断时要兼容空值。
        assertThat(decide("Java").isReview()).isFalse();

        // 即使存在改写结果，SEARCH 仍然走普通检索。
        when(client.rewriteJobQuery("test", "嵌入式")).thenReturn(
                new AiStreamClient.JobRewriteResult("SEARCH", List.of("嵌入式开发"), "嵌入式开发岗位"));
        assertThat(decide("嵌入式").isReview()).isFalse();
    }

    // 验证分类结果与对应的检索或回复行为一致。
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
    void rewritesNaturalLanguageEvenOnFirstTurn() throws Exception {
        // 完整问句先改写，问候前缀不参与模型分类。
        String question = "深圳有哪些岗位要求 Java？";
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("Java"), "深圳 Java");
        when(client.rewriteJobQuery("test", question)).thenReturn(rewrite);
        var decision = decide("你好，" + question);
        assertThat(decision.query()).isEqualTo(question);
        assertThat(decision.rewrite()).isEqualTo(rewrite);
    }

    private AiJobSearchIntentService.Decision decide(String question) {
        return service.decide(null, 7L, "test", List.of(new AiChatMessage("user", question)), null);
    }
}
