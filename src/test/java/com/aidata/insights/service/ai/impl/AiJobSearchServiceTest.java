package com.aidata.insights.service.ai.impl;

import com.aidata.insights.mapper.ai.AiJobSearchMapper;
import com.aidata.insights.service.ai.AiStreamClient;
import com.aidata.insights.vo.ai.AiJobEvidence;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class AiJobSearchServiceTest {

    @Test
    void matchesRadicalsInLongJdAndKeepsOriginalEvidence() throws Exception {
        String jd = "说明".repeat(400) + "爬⾍开发" + "说明".repeat(400) + "⼤语言模型";
        var job = new AiJobEvidence(1, "开发", "公司", "杭州", jd);
        when(mapper.search("杭州", List.of("爬虫", "大语言模型"), true, null)).thenReturn(List.of(job));
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), "爬虫和大语言模型");
        var result = service.search("爬⾍和大语言模型", "杭州", null, null, rewrite);
        assertThat(excerptFrom(result)).contains("爬⾍开发", "⼤语言模型").hasSizeLessThanOrEqualTo(640);
    }

    @Test
    void ranksAllCandidatesBeforeTakingFiveAndCountsEachGroupOnce() throws Exception {
        var groups = List.of(List.of("python"), List.of("大语言模型", "llm", "大模型"));
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), "开发", groups);
        var original = new AiJobEvidence(1, "Python开发", "公司", "杭州", "Python 大语言模型");
        var extra = new java.util.ArrayList<AiJobEvidence>();
        extra.add(new AiJobEvidence(2, "LLM大模型", "公司", "杭州", "Python LLM"));
        for (int id = 3; id <= 5; id++) {
            extra.add(new AiJobEvidence(id, "开发", "公司", "杭州", "Python LLM"));
        }
        extra.add(new AiJobEvidence(6, "Python转大模型工程师", "公司", "杭州", "Python LLM"));
        when(mapper.search("杭州", List.of("python", "大语言模型"), true, null)).thenReturn(List.of(original));
        when(mapper.searchByKeywordGroups("杭州", groups, null)).thenReturn(extra);

        var result = service.search("Python 和大语言模型", "杭州", null, null, rewrite);
        assertThat(result.candidateIds()).containsExactly(6L, 1L, 2L, 3L, 4L);
        assertThat(result.sources()).containsSubsequence("Python转大模型工程师", "Python开发", "LLM大模型");
        assertThat(excerptFrom(result)).contains("Python LLM");
    }

    @Test
    void addsDistinctExpandedJobsAfterOriginalHits() throws Exception {
        var first = new AiJobEvidence(1, "开发", "公司", "杭州", "大语言模型" + "说明".repeat(400) + "LLM");
        var second = new AiJobEvidence(2, "开发", "公司", "杭州", "LLM");
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("LLM"), "大模型");
        when(mapper.search("杭州", List.of("大语言模型"), false, null)).thenReturn(List.of(first));
        when(mapper.search("杭州", List.of("llm"), false, null)).thenReturn(List.of(second, first));

        var result = service.search("大语言模型", "杭州", null, null, rewrite);
        assertThat(result.candidateIds()).containsExactly(1L, 2L);
        assertThat(excerptFrom(result)).contains("大语言模型");
        verifyNoMoreInteractions(aiStreamClient);
    }

    @Test
    void fillsOnlyRemainingSlotsWithConjoinedGroups() throws Exception {
        var groups = List.of(List.of("python"), List.of("大语言模型", "llm"));
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), "岗位", groups);
        var first = new AiJobEvidence(1, "开发", "公司", "杭州", "Python 大语言模型");
        var extra = new java.util.ArrayList<AiJobEvidence>();
        for (int id = 2; id <= 6; id++) {
            extra.add(new AiJobEvidence(id, "开发", "公司", "杭州", "Python LLM"));
        }
        when(mapper.search("杭州", List.of("python", "大语言模型"), true, null)).thenReturn(List.of(first));
        when(mapper.searchByKeywordGroups("杭州", groups, null)).thenReturn(extra);

        var result = service.search("Python 和大语言模型", "杭州", null, null, rewrite);
        assertThat(result.candidateIds()).containsExactly(1L, 2L, 3L, 4L, 5L);
        verifyNoMoreInteractions(aiStreamClient);
    }

    @Test
    void expandsEachRequiredTermAndShowsBothMatches() throws Exception {
        var groups = List.of(List.of("网页抓取", "爬虫"), List.of("数据可视化", "数据看板"));
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), "岗位", groups);
        var job = new AiJobEvidence(1, "开发", "公司", "杭州", "爬虫" + "其他内容".repeat(200) + "数据看板");
        when(mapper.searchByKeywordGroups("杭州", groups, null)).thenReturn(List.of(job));

        var result = service.search("有哪些岗位同时要求网页抓取和数据可视化？", "杭州", null, null, rewrite);
        verify(mapper).search("杭州", List.of("网页抓取", "数据可视化"), true, null);
        assertThat(excerptFrom(result)).contains("爬虫", "数据看板");
        verifyNoMoreInteractions(aiStreamClient);
    }

    @Test
    void missingRequiredGroupCannotFallBackToVectorSearch() throws Exception {
        var groups = List.of(List.of("Python"), List.of("网页抓取", "爬虫"));
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), "岗位", groups);
        var result = service.search("Python 和网页抓取和 Redis", "杭州", null, null, rewrite);

        assertThat(result.emptyResponse()).contains("同时");
        verify(mapper).search("杭州", List.of("python", "网页抓取", "redis"), true, null);
        verifyNoMoreInteractions(mapper, aiStreamClient);
    }

    @Test
    void conversationParticipantsAreNotTwoRequiredSkills() throws Exception {
        String question = "我想做一个能让用户和人工智能对话的系统，有相关岗位吗？";
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("聊天机器人"), "人工智能对话系统");
        var job = new AiJobEvidence(1, "AI开发", "公司", "杭州", "开发聊天机器人");
        when(mapper.search("杭州", List.of("聊天机器人"), false, null)).thenReturn(List.of(job));

        var result = service.search(question, "杭州", null, null, rewrite);

        verify(mapper).search("杭州", List.of("我想做一个能让用户与人工智能对话"), false, null);
        assertThat(result.candidateIds()).containsExactly(1L);
    }

    @Test
    void filtersGenericTermsOnlyInAutomaticQueries() throws Exception {
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("数据可视化"), "图表制作");
        service.search("我想找一份把复杂的数据做成直观图表的工作。", "杭州", null, null, rewrite);
        verify(mapper).search("杭州", List.of("我想找一份把复杂", "数据做成直观图表"), false, null);
        verify(mapper).search("杭州", List.of("数据可视化"), false, null);

        service.search("开发对话的系统", "杭州", null, null, rewrite);
        verify(mapper).search("杭州", List.of("开发对话"), false, null);
        service.search("操作系统", "杭州", null, null, rewrite);
        verify(mapper).search("杭州", List.of("操作系统"), false, null);
        service.search("查岗位", "杭州", List.of("系统", "工作"));
        verify(mapper).search("杭州", List.of("系统", "工作"), false, null);
    }

    @Test
    void reusesRewriteBeforeVectorFallback() throws Exception {
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("爬虫"), "网页数据采集");
        service.search("自动收集信息", "杭州", null, null, rewrite);

        verify(mapper).search("杭州", List.of("自动收集信息"), false, null);
        verify(mapper).search("杭州", List.of("爬虫"), false, null);
        verify(aiStreamClient).searchJobVectors("网页数据采集", "杭州");
        verifyNoMoreInteractions(aiStreamClient);
    }

    @Test
    void rewritesDirectQuestionAfterSqlMiss() throws Exception {
        String question = "有没有自动收集信息的岗位";
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("爬虫", " 爬虫 "), "网页采集");
        when(aiStreamClient.rewriteJobQuery(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(question))).thenReturn(rewrite);
        var job = new AiJobEvidence(4609, "爬虫开发", "公司", "杭州", "开发爬虫");
        when(mapper.search("杭州", List.of("爬虫"), false, null)).thenReturn(List.of(job));

        var result = service.search(question, "杭州", null);
        assertThat(result.candidateIds()).containsExactly(4609L);
        verify(aiStreamClient).rewriteJobQuery(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(question));
        verifyNoMoreInteractions(aiStreamClient);
    }

    private final AiJobSearchMapper mapper = mock(AiJobSearchMapper.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AiStreamClient aiStreamClient = mock(AiStreamClient.class);
    private final AiJobSearchService service =
            new AiJobSearchService(mapper, objectMapper, mock(AiMarketContextService.class), aiStreamClient);

    @Test
    void usesFallbackTermToFindAndExtractEvidence() throws Exception {
        var job = new AiJobEvidence(1249, "客服专员", "公司", "武汉", "说明。".repeat(300) + "不打电话。");
        when(mapper.search("武汉", List.of("不打电话"), false, null)).thenReturn(List.of(job));

        var result = service.search("武汉有哪些岗位提到不用打电话？", "武汉", null);

        var queries = inOrder(mapper);
        queries.verify(mapper).search("武汉", List.of("不用打电话"), false, null);
        queries.verify(mapper).search("武汉", List.of("不打电话"), false, null);
        assertThat(result.emptyResponse()).isNull();
        assertThat(result.context()).contains("不打电话");
    }

    @Test
    void doesNotFallbackForExplicitKeywordsOrExistingResults() throws Exception {
        var explicit = service.search("找客服岗位", "武汉", List.of("不用打电话"));
        assertThat(explicit.emptyResponse()).isNotBlank();

        var original = new AiJobEvidence(1, "客服", "公司", "武汉", "不用打电话。");
        when(mapper.search("武汉", List.of("不用打电话"), false, null)).thenReturn(List.of(original));
        var automatic = service.search("武汉有哪些岗位提到不用打电话？", "武汉", null);

        assertThat(automatic.context()).contains("不用打电话");
        verify(mapper, times(2)).search("武汉", List.of("不用打电话"), false, null);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void distinguishesConjunctionAndDisjunction() throws Exception {
        var terms = List.of("python", "django");

        var and = service.search("北京有哪些岗位要求 Python 和 Django？", "北京", null);
        assertThat(and.emptyResponse()).contains("同时提到");
        verify(mapper).search("北京", terms, true, null);

        service.search("北京有哪些岗位要求 Python或Django？", "北京", null);
        service.search("北京有哪些岗位要求 Python 和 Django？", "北京", terms);
        verify(mapper, times(2)).search("北京", terms, false, null);

        verifyNoMoreInteractions(mapper);
    }

    @Test
    void asksToClarifyMixedConnectorsAndLimitsKeywordCount() throws Exception {
        var mixed = service.search("北京有哪些岗位要求 Python 和 Django 或 Flask？", "北京", null);
        var tooMany = service.search("Python 和 Django 和 Flask 和 Redis 和 MySQL 和 Linux 和 Java", "北京", null);

        assertThat(mixed.emptyResponse()).contains("请明确");
        assertThat(tooMany.emptyResponse()).contains("6 个关键词");
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void includesEvidenceForSixConjoinedTermsWithinBudget() throws Exception {
        var terms = List.of("python", "django", "flask", "redis", "mysql", "linux");
        String jd = String.join("其他职责。".repeat(180), terms);
        var job = new AiJobEvidence(1, "开发", "公司", "北京", jd);
        when(mapper.search("北京", terms, true, null)).thenReturn(List.of(job));

        var result = service.search("北京有哪些岗位要求熟悉 Python 和 Django 和 Flask 和 Redis、MySQL 以及 Linux？", "北京", null);
        String evidence = excerptFrom(result);
        assertThat(evidence).contains(terms.toArray(String[]::new));
        assertThat(evidence.length()).isLessThanOrEqualTo(640);
    }

    @Test
    void preservesConjunctionWhenTryingAliases() throws Exception {
        service.search("武汉哪些岗位提到不用打电话和宽带？", "武汉", null);

        var queries = inOrder(mapper);
        queries.verify(mapper).search("武汉", List.of("不用打电话", "宽带"), true, null);
        queries.verify(mapper).search("武汉", List.of("不打电话", "宽带"), true, null);
    }

    @Test
    void keepsOriginalCriteriaAfterNoResultsAndRetriesAliasesInTheNewCity() throws Exception {
        var result = service.search("武汉哪些岗位提到不用打电话和宽带？", "武汉", null);
        assertThat(result.emptyResponse()).isNotBlank();
        assertThat(result.criteria().terms()).containsExactly("不用打电话", "宽带");

        service.search(result.criteria().inCity("杭州"));

        var queries = inOrder(mapper);
        queries.verify(mapper).search("武汉", List.of("不用打电话", "宽带"), true, null);
        queries.verify(mapper).search("武汉", List.of("不打电话", "宽带"), true, null);
        queries.verify(mapper).search("杭州", List.of("不用打电话", "宽带"), true, null);
        queries.verify(mapper).search("杭州", List.of("不打电话", "宽带"), true, null);
    }

    @Test
    void includesDistantConjunctionEvidenceInOriginalJdOrder() throws Exception {
        var terms = List.of("linux", "java");
        String jd = "熟悉 Java。".concat("其他职责。".repeat(140)).concat("熟悉 Linux。");
        var job = new AiJobEvidence(4248, "后端开发", "公司", "深圳", jd);
        when(mapper.search("深圳", terms, true, null)).thenReturn(List.of(job));
        when(mapper.search("深圳", terms, false, null)).thenReturn(List.of(job));

        String conjunction = excerptFrom(service.search("深圳有哪些岗位要求 Linux 和 Java？", "深圳", null));
        assertThat(conjunction.length()).isLessThanOrEqualTo(640);
        assertThat(conjunction).startsWith("熟悉 Java。").contains("…\n…").endsWith("熟悉 Linux。");

        String disjunction = excerptFrom(service.search("深圳有哪些岗位要求 Linux 或 Java？", "深圳", null));
        assertThat(disjunction).contains("熟悉 Java。").doesNotContain("Linux", "\n");
    }

    @Test
    void keepsNearbyConjunctionEvidenceTogether() throws Exception {
        var terms = List.of("python", "django");
        var job = new AiJobEvidence(318, "开发实习生", "公司", "北京", "熟悉 Python，了解 Django。");
        when(mapper.search("北京", terms, true, null)).thenReturn(List.of(job));

        assertThat(excerptFrom(service.search("北京有哪些岗位要求 Python 和 Django？", "北京", null)))
                .isEqualTo(job.jd());
    }

    private String excerptFrom(AiJobSearchService.SearchResult result) throws Exception {
        return objectMapper.readTree(result.context().substring(result.context().indexOf('\n') + 1))
                .get(0).get("excerpt").asText();
    }

    @Test
    void returnsTheCurrentCandidateIdsAndKeepsAnEmptyScopedResult() throws Exception {
        var candidates = List.of(309L, 318L);
        var job = new AiJobEvidence(318, "开发实习生", "公司", "北京", "熟悉 Python 和 Django");
        when(mapper.search("北京", List.of("django"), false, candidates)).thenReturn(List.of(job));

        var result = service.search("Django？", "北京", null, candidates);
        assertThat(result.candidateIds()).containsExactly(318L);

        var noMatch = service.search("Redis？", "北京", null, result.candidateIds());
        assertThat(noMatch.emptyResponse()).contains("上一轮返回的岗位");
        assertThat(noMatch.candidateIds()).isEmpty();
        assertThat(noMatch.criteria()).isNotNull();
        verify(mapper).search("北京", List.of("redis"), false, List.of(318L));
    }

    @Test
    void acceptsVectorMatchesOnlyWhenTheExcerptStillExistsInMysql() throws Exception {
        String query = "有没有开发可视化仪表盘的岗位？";
        String excerpt = "负责搭建数据看板";
        when(aiStreamClient.searchJobVectors("开发可视化仪表盘", "杭州")).thenReturn(List.of(
                new AiStreamClient.VectorHit(4597, excerpt, 0.8),
                new AiStreamClient.VectorHit(4635, "过期的旧正文", 0.7)));
        when(mapper.findCurrentEvidence(List.of(4597L, 4635L), "杭州")).thenReturn(List.of(
                new AiJobEvidence(4597, "开发工程师", "公司", "杭州", "职责：" + excerpt + "。"),
                new AiJobEvidence(4635, "开发工程师", "公司", "杭州", "已更新的 JD")));

        var result = service.search(query, "杭州", null);

        assertThat(result.candidateIds()).containsExactly(4597L);
        assertThat(excerptFrom(result)).isEqualTo(excerpt);
    }

    @Test
    void cleansOnlyTheOuterJobPhrasesBeforeVectorSearch() throws Exception {
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), "查找负责火星轨道勘测的岗位");
        service.search("有没有负责火星轨道勘测的岗位？", "杭州", null, null, rewrite);
        verify(aiStreamClient).searchJobVectors("火星轨道勘测", "杭州");

        service.search("查找负责人不需要出差的岗位", "杭州", null);
        verify(aiStreamClient).searchJobVectors("负责人不需要出差", "杭州");
    }
}
