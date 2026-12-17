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

    // 使用真实 MyBatis 解析动态 SQL，确认分组和候选数量都以参数绑定。
    @Test
    void bindsGroupedCandidateLimit() {
        // 只生成 SQL，不连接数据库。
        var config = new org.apache.ibatis.session.Configuration();
        config.addMapper(AiJobSearchMapper.class);
        var statement = config.getMappedStatement(AiJobSearchMapper.class.getName() + ".searchGroupCandidates");
        var params = new java.util.HashMap<String, Object>();
        params.put("city", "杭州");
        params.put("keywordGroups", List.of(List.of("python"), List.of("爬虫", "采集")));
        params.put("limit", 30);
        var bound = statement.getBoundSql(params);

        // 两组之间取交集，同组别名取并集，最后一个参数为候选上限。
        String sql = bound.getSql().replaceAll("\\s+", " ").trim();
        assertThat(sql).contains("AND city = ?", ") AND (", " OR ").endsWith("LIMIT ?");
        assertThat(bound.getParameterMappings()).hasSize(5);
        assertThat(bound.getParameterMappings().get(4).getProperty()).isEqualTo("limit");
    }

    // 两种入口使用同一批候选时，硬条件、排除项、偏好以及最终清单必须一致。
    @Test
    void returnsSameEvidenceForSearchAndReview() throws Exception {
        // 模拟 FastAPI 的真实 JSON，偏好命中的岗位排在原始前五之外。
        var rewrite = new ObjectMapper().readValue("""
                {"intent":"SEARCH","keywords":["Java"],"rewrittenQuery":"杭州 Java 双休，优先 Redis，不考虑外包",
                 "filters":{"requirements":["双休"],"preferences":["Redis"],"exclusions":["外包"]}}
                """, AiStreamClient.JobRewriteResult.class);
        var pool = new java.util.ArrayList<AiJobEvidence>();
        for (int i = 1; i <= 5; i++) {
            pool.add(new AiJobEvidence(i, "Java", "甲", "杭州", "周六日休息"));
        }
        pool.add(new AiJobEvidence(6, "Java", "乙", "杭州", "双休 Redis 非外包"));
        pool.add(new AiJobEvidence(7, "Java", "丙", "杭州", "双休 Redis 外包"));
        pool.add(new AiJobEvidence(8, "Java", "丁", "杭州", "单休 Redis"));
        when(mapper.searchCandidates("杭州", List.of("java"), false, null, 30)).thenReturn(pool);

        // 普通搜索和画像推荐必须先打分再取前五。
        var search = service.search("杭州 Java 双休，优先 Redis，不考虑外包", "杭州", null, null, rewrite);
        var review = service.searchForReview(new AiStreamClient.JobReview(List.of("Java"), List.of("杭州"),
                List.of("双休"), List.of("Redis"), List.of("外包"), true));
        assertThat(search.candidateIds()).containsExactly(6L, 1L, 2L, 3L, 4L);
        assertThat(review.context()).isEqualTo(search.context());
        assertThat(review.sources()).isEqualTo(search.sources());
        verifyNoMoreInteractions(aiStreamClient);
    }

    // 缓存恢复后换城市，SQL 和向量都不能绕过用户排除项。
    @Test
    void preservesFiltersWhenChangingCityAndUsingVectors() throws Exception {
        // 序列化后再读取，模拟 Redis 保存条件后换城。
        var filters = new AiStreamClient.JobFilters(List.of(), List.of(), List.of("外包"));
        var criteria = new AiJobSearchService.SearchCriteria("杭州", List.of("java"), false, true, filters);
        var json = new ObjectMapper();
        var saved = json.readValue(json.writeValueAsBytes(criteria), AiJobSearchService.SearchCriteria.class);
        var excluded = new AiJobEvidence(1, "Java", "甲", "北京", "外包开发");
        var accepted = new AiJobEvidence(2, "Java", "乙", "北京", "自研开发");
        when(mapper.searchCandidates("北京", List.of("java"), false, null, 30)).thenReturn(List.of(excluded));
        when(aiStreamClient.searchJobVectors("java", "北京")).thenReturn(List.of(
                new AiStreamClient.VectorHit(1, "开发", 0.9), new AiStreamClient.VectorHit(2, "开发", 0.8)));
        when(mapper.findCurrentEvidence(List.of(1L, 2L), "北京")).thenReturn(List.of(excluded, accepted));

        // 即使向量分更高，外包岗位也不能进入清单。
        var result = service.search(saved.inCity("北京"));
        assertThat(result.candidateIds()).containsExactly(2L);
        assertThat(result.sources()).doesNotContain("#1");
    }

    // 额外筛选不能将必选技能改成任选，同义词补查也执行过滤。
    @Test
    void filtersRequiredGroupExpansion() throws Exception {
        // 用技能分组扩展别名，再排除不满足双休的岗位。
        var groups = List.of(List.of("python"), List.of("爬虫", "采集"));
        var filters = new AiStreamClient.JobFilters(List.of("双休"), List.of(), List.of());
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), "Python 和爬虫", groups, null, filters);
        when(mapper.searchGroupCandidates("杭州", groups, null, 30)).thenReturn(List.of(
                new AiJobEvidence(1, "开发", "甲", "杭州", "Python 采集 单休"),
                new AiJobEvidence(2, "开发", "乙", "杭州", "Python 采集 周末双休")));

        // 先查同时包含原词的 JD，分组兜底时不调用向量服务。
        var result = service.search("Python 和爬虫，必须双休", "杭州", null, null, rewrite);
        verify(mapper).searchCandidates("杭州", List.of("python", "爬虫"), true, null, 30);
        assertThat(result.candidateIds()).containsExactly(2L);
        verifyNoMoreInteractions(aiStreamClient);
    }

    // 未命中时明确展示城市与关键词，并限定在已有正文的岗位中。
    @Test
    void showsCityAndSkillOnEmptySearch() throws Exception {
        // 模拟上海没有可用的 Java 岗位正文。
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("Java"), "上海 Java岗位");
        var result = service.search("上海 Java岗位", "上海", null, null, rewrite);
        assertThat(result.emptyResponse()).contains("上海", "java", "已收录正文");
    }

    // 仅总结、无历史或缺失方向时不能触发岗位查询。
    @Test
    void skipsReviewSearchWithoutPermissionOrDirection() throws Exception {
        // 分别模拟缺失画像、明确只总结和仅有技能偏好。
        var summary = new AiStreamClient.JobReview(List.of("Java"), null, null, null, null, false);
        var missing = new AiStreamClient.JobReview(null, null, null, List.of("Redis"), null, true);
        assertThat(service.searchForReview(null).candidateIds()).isEmpty();
        assertThat(service.searchForReview(summary).sources()).isEmpty();
        assertThat(service.searchForReview(missing).emptyResponse()).contains("岗位方向");
        verifyNoMoreInteractions(mapper, aiStreamClient);
    }

    // 多城市先筛硬条件，再让命中偏好的岗位排在前面。
    @Test
    void ranksReviewJobsAcrossCities() throws Exception {
        // 排除外包和未提及双休的候选。
        var review = new AiStreamClient.JobReview(List.of("Java"), List.of("杭州", "上海"),
                List.of("双休"), List.of("Redis"), List.of("外包"), true);
        when(mapper.searchCandidates("杭州", List.of("java"), false, null, 30)).thenReturn(List.of(
                new AiJobEvidence(1, "Java", "甲", "杭州", "双休"),
                new AiJobEvidence(2, "外包 Java", "乙", "杭州", "双休 Redis"),
                new AiJobEvidence(3, "Java", "丙", "杭州", "Redis")));
        when(mapper.searchCandidates("上海", List.of("java"), false, null, 30)).thenReturn(List.of(
                new AiJobEvidence(4, "Java", "丁", "上海", "双休 Redis")));

        // 有合格 SQL 结果时不用再查向量或调用模型。
        var result = service.searchForReview(review);
        assertThat(result.candidateIds()).containsExactly(4L, 1L);
        assertThat(result.sources()).doesNotContain("#2", "#3");
        verifyNoMoreInteractions(aiStreamClient);
    }

    // SQL 候选全部被排除时，向量兜底仍需遵守相同限制。
    @Test
    void checksReviewExclusionsAfterVectorFallback() throws Exception {
        // 不限城市时仅查一次，向量命中后回查数据库。
        var review = new AiStreamClient.JobReview(List.of("Java"), List.of(), null, null, List.of("外包"), true);
        var job = new AiJobEvidence(5, "Java", "甲", "杭州", "外包开发");
        when(mapper.searchCandidates(null, List.of("java"), false, null, 30)).thenReturn(List.of(job));
        when(aiStreamClient.searchJobVectors("java", null)).thenReturn(List.of(
                new AiStreamClient.VectorHit(5L, "开发", 0.8)));
        when(mapper.findCurrentEvidence(List.of(5L), null)).thenReturn(List.of(job));

        // 排除项不能因改用向量查询而失效。
        var result = service.searchForReview(review);
        verify(mapper).findCurrentEvidence(List.of(5L), null);
        assertThat(result.candidateIds()).isEmpty();
        assertThat(result.emptyResponse()).contains("没有找到");
    }

    // 独立技能即使没有 SQL 结果也不调用大模型改写。
    @Test
    void skipsRewriteForSingleSkill() throws Exception {
        service.search("Java", "杭州", null);
        verify(mapper).search("杭州", List.of("java"), false, null);
        verify(aiStreamClient).searchJobVectors("Java", "杭州");
        verifyNoMoreInteractions(aiStreamClient);
    }

    // 同时满足多个条件时，即使没有“和”字也按必选组检索。
    @Test
    void usesStructuredGroupsWithoutConnector() throws Exception {
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), "Java、Redis 都要",
                List.of(List.of("Java"), List.of("Redis")));
        service.search("想找同时使用 Java、Redis 的岗位", "杭州", null, null, rewrite);
        verify(mapper).search("杭州", List.of("java", "redis"), true, null);
        verifyNoMoreInteractions(mapper, aiStreamClient);
    }

    // 模型漏掉顿号前的技能时，仍保留原句里的三个必选项。
    @Test
    void preservesLeadingSkillWhenGroupIsMissing() throws Exception {
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), "Python 和 Redis",
                List.of(List.of("Python"), List.of("Redis")));
        service.search("Java、Python 和 Redis", "杭州", null, null, rewrite);
        verify(mapper).search("杭州", List.of("java", "python", "redis"), true, null);
        verifyNoMoreInteractions(mapper, aiStreamClient);
    }

    // 任选条件使用模型给出的词，去掉用户的请求前缀。
    @Test
    void usesStructuredAlternatives() throws Exception {
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("Python", "Java"), "Python 或 Java");
        service.search("倾向于 Python 或 Java 的岗位", "杭州", null, null, rewrite);
        verify(mapper).search("杭州", List.of("python", "java"), false, null);
        verifyNoMoreInteractions(mapper);
    }

    // 前五条不合格时仍能选出后续候选，否定词不应造成误删或加分。
    @Test
    void filtersReviewConditionsBeforeLimitingResults() throws Exception {
        // 非外包应保留，明确有外包项目或不保证双休的应排除。
        var review = new AiStreamClient.JobReview(List.of("Java"), null,
                List.of("双休", "10K以上"), List.of("Redis"), List.of("外包"), true);
        var pool = List.of(
                new AiJobEvidence(1, "Java", "甲", "上海", "不保证双休", 10, 12),
                new AiJobEvidence(2, "Java", "乙", "上海", "非外包，另有外包岗位，双休", 10, 12),
                new AiJobEvidence(3, "Java", "丙", "上海", "周末休息"),
                new AiJobEvidence(4, "Java", "丁", "上海", "周六日休息", 7, 9),
                new AiJobEvidence(5, "Java", "戊", "上海", "单休", 10, 12),
                new AiJobEvidence(6, "Java", "己", "上海", "非外包，周六日休息，不要求Redis", 8, 10),
                new AiJobEvidence(7, "Java", "庚", "上海", "不是外包，周末双休，Redis", 11, 15));
        when(mapper.searchCandidates(null, List.of("java"), false, null, 30)).thenReturn(pool);

        // Redis 岗位优先，保留数据库原文和实际薪资。
        var result = service.searchForReview(review);
        assertThat(result.candidateIds()).containsExactly(7L, 6L);
        assertThat(result.context()).contains("8K-10K", "周六日休息");
        verifyNoMoreInteractions(aiStreamClient);
    }

    // 验证 K 薪资的上下界、交集和非法区间。
    @Test
    void matchesSalaryOverlap() {
        // 岗位范围为 10K 至 15K。
        var job = new AiJobEvidence(1, "Java", "甲", "杭州", "开发", 10, 15);
        for (String term : List.of("8k-10k", "15k以上", "10k以下", "12k", "8-15k")) {
            assertThat(JobConditionMatcher.matches(job, "开发", term)).as(term).isTrue();
        }
        // 不相交或反向的区间都不满足要求。
        for (String term : List.of("8k-9k", "16k以上", "9k以下", "15k-10k")) {
            assertThat(JobConditionMatcher.matches(job, "开发", term)).as(term).isFalse();
        }
    }

    // 改写句的请求用语不能单独命中岗位，即使模型也返回了这些词。
    @Test
    void searchesOnlyUsefulKeywordsFromRewrittenSentence() throws Exception {
        String query = "查找上海的 Java 后端岗位，最好要求 Redis";
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("最好", "Java", "Redis"), query);
        service.search(query, "上海", null, null, rewrite);
        verify(mapper).search("上海", List.of("java", "redis"), false, null);
        verifyNoMoreInteractions(mapper);
    }

    // 模型没有提供有效关键词时，原句拆词也要过滤请求用语。
    @Test
    void filtersRequestWordsWhenRewriteKeywordsAreEmpty() throws Exception {
        String query = "查找 Java 岗位，最好要求 Redis";
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of(), query);
        service.search(query, "杭州", null, null, rewrite);
        verify(mapper).search("杭州", List.of("java", "redis"), false, null);
        verifyNoMoreInteractions(mapper);
    }

    // 改写结果不能覆盖用户手动指定的检索范围。
    @Test
    void keepsExplicitKeywordsWhenRewriteIsAvailable() throws Exception {
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("Redis"), "Java 开发");
        service.search("Java 开发", "杭州", List.of("Java"), null, rewrite);
        verify(mapper).search("杭州", List.of("java"), false, null);
        verifyNoMoreInteractions(mapper);
    }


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

        when(aiStreamClient.rewriteJobQuery(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq("大语言模型"))).thenReturn(rewrite);
        var result = service.search("大语言模型", "杭州", null);
        assertThat(result.candidateIds()).containsExactly(1L, 2L);
        assertThat(excerptFrom(result)).contains("大语言模型");
        verify(aiStreamClient).rewriteJobQuery(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq("大语言模型"));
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

        verify(mapper).search("杭州", List.of("聊天机器人"), false, null);
        verifyNoMoreInteractions(mapper);
        assertThat(result.candidateIds()).containsExactly(1L);
    }

    @Test
    void filtersGenericTermsOnlyInAutomaticQueries() throws Exception {
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("数据可视化"), "图表制作");
        service.search("我想找一份把复杂的数据做成直观图表的工作。", "杭州", null, null, rewrite);
        // 首轮有结构化词时，不再将自然语言片段送进 SQL。
        verify(mapper).search("杭州", List.of("数据可视化"), false, null);

        verifyNoMoreInteractions(mapper);
        service.search("开发对话的系统", "杭州", null);
        verify(mapper).search("杭州", List.of("开发对话"), false, null);
        service.search("操作系统", "杭州", null);
        verify(mapper).search("杭州", List.of("操作系统"), false, null);
        service.search("查岗位", "杭州", List.of("系统", "工作"));
        verify(mapper).search("杭州", List.of("系统", "工作"), false, null);
    }

    @Test
    void reusesRewriteBeforeVectorFallback() throws Exception {
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", List.of("爬虫"), "网页数据采集");
        service.search("自动收集信息", "杭州", null, null, rewrite);


        verify(mapper).search("杭州", List.of("爬虫"), false, null);
        verifyNoMoreInteractions(mapper);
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
