package com.aidata.insights.service.ai.impl;

import com.aidata.insights.common.trace.TraceContext;
import com.aidata.insights.mapper.ai.AiJobSearchMapper;
import com.aidata.insights.service.ai.AiStreamClient;
import com.aidata.insights.service.ai.AiStreamClient.JobFilters;
import com.aidata.insights.vo.ai.AiJobEvidence;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class AiJobSearchService {

    private static final int MAX_TERMS = 6;
    private static final int MAX_JOBS = 5;
    // 需要过滤或排序时先扩大候选范围。
    private static final int FILTER_CANDIDATES = 30;
    private static final Pattern KANGXI_RADICAL = Pattern.compile("[⼀-⿕]");

    /** 只转换一对一的康熙部首（如“⾍”转“虫”），匹配位置可直接用于原文截取。 */
    private static String normalizeRadicals(String text) {
        return KANGXI_RADICAL.matcher(text).replaceAll(
                match -> Normalizer.normalize(match.group(), Normalizer.Form.NFKC));
    }
    private static final int MAX_TERM_LENGTH = 32;
    private static final int EXCERPT_LENGTH = 640;
    private static final int EXCERPT_LEAD = 100;
    private static final Map<String, String> SEARCH_ALIASES = Map.of(
            "不用打电话", "不打电话",
            "开发可视化仪表盘", "数据看板");
    // 仅过滤自动拆出的独立泛词，保留“操作系统”“工作流”等完整词。
    private static final Set<String> GENERIC_TERMS = Set.of("工作", "系统", "同时", "最好", "查找", "希望", "优先", "寻找");
    private static final Pattern QUERY_SEPARATORS = Pattern.compile(
            "帮我|找一下|找一找|看一下|看看|有哪些|哪里有|哪个|哪些|有没有|是否|提到|要求|需要|经验|职位描述|岗位|职位|"
                    + "熟悉|掌握|精通|相关|关于|的|和|以及|或者|或(?!许)|[\\s,.!?;:()，。！？、；：（）]+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DISJUNCTION = Pattern.compile("或者|或(?!许)");
    private static final Pattern CONJUNCTION = Pattern.compile("和|以及");
    // “用户和 AI 对话”中的“和”表示互动对象。遇到其他并列词或标点就停止匹配。
    private static final Pattern INTERACTION_WITH = Pattern.compile(
            "(用户|客户|客服|人类|机器人|AI|人工智能)(\\s*)和(?=[^和及，。！？、,!?；;]{1,16}(?:对话|交流|沟通|互动))",
            Pattern.CASE_INSENSITIVE);

    private final AiJobSearchMapper mapper;
    private final ObjectMapper objectMapper;
    private final AiMarketContextService marketContextService;
    private final AiStreamClient aiStreamClient;

    public SearchResult search(String question, String requestedCity, List<String> keywords) throws JsonProcessingException {
        return search(question, requestedCity, keywords, null);
    }

    SearchResult search(String question, String requestedCity, List<String> keywords, List<Long> candidateIds)
            throws JsonProcessingException {
        return search(question, requestedCity, keywords, candidateIds, null);
    }

    SearchResult search(String question, String requestedCity, List<String> keywords, List<Long> candidateIds,
                        AiStreamClient.JobRewriteResult rewrite) throws JsonProcessingException {
        String city = StringUtils.hasText(requestedCity) ? requestedCity.trim() : marketContextService.extractCity(question);
        String query = city == null ? question : question.replace(city, " ");

        // 没有额外条件的旧请求仍可直接使用关键词检索。
        JobFilters filters = rewrite == null ? null : normalizeFilters(rewrite.filters());
        boolean automaticTerms = keywords == null || keywords.isEmpty();
        // 仅调整拆词用的文本，保留用户原话用于查询改写和向量检索。
        String keywordQuery = INTERACTION_WITH.matcher(normalizeRadicals(query)).replaceAll("$1$2与");

        // 首问与追问共用结构化条件。手动关键词和限定候选的筛选仍走原逻辑。
        if (automaticTerms && candidateIds == null && rewrite != null && "SEARCH".equals(rewrite.intent())) {
            boolean and = CONJUNCTION.matcher(keywordQuery).find();
            boolean or = DISJUNCTION.matcher(keywordQuery).find();
            if (and && or && filters == null) {
                return new SearchResult("", "", "请明确哪些关键词必须同时出现，或把条件拆成两次查询。");
            }
            // 必选组首词用于首次 SQL，其余别名由 validatedGroups 校验后再补查。
            if ((!or || filters != null) && !rewrite.keywordGroups().isEmpty()) {
                List<String> required = requiredKeywords(rewrite.keywordGroups(), keywordQuery);
                if (!required.isEmpty()) {
                    return search(new SearchCriteria(city, required, true, true, filters), null, query.trim(), rewrite);
                }
                // 筛选句混有其他连接词时，无法校验的分组不能降级成任选匹配。
                if (filters != null) {
                    return new SearchResult("", "", "请明确哪些技能必须同时满足，再补充其他筛选条件。");
                }
            } else if (!and || filters != null) {
                keywords = searchKeywords(rewrite.keywords());
                // 不把“必须双休”“排除外包”等筛选词当作独立岗位方向。
                if (filters != null && keywords.isEmpty()) {
                    return new SearchResult("", "", "请补充希望从事的岗位方向或技能。");
                }
            }
        }

        // 没有可用的改写词时沿用原来的拆词方式。
        List<String> terms = (keywords == null || keywords.isEmpty()
                ? QUERY_SEPARATORS.splitAsStream(keywordQuery)
                : keywords.stream())
                .map(term -> normalizeRadicals(term.trim()).toLowerCase(Locale.ROOT))
                .filter(term -> !automaticTerms || !GENERIC_TERMS.contains(term))
                .filter(term -> term.length() >= 2 && term.length() <= MAX_TERM_LENGTH)
                .distinct()
                .limit(MAX_TERMS + 1L)
                .toList();
        if (terms.isEmpty()) {
            return new SearchResult("", "", "请提供岗位方向、技能或职责关键词，例如 Python、数据看板。");
        }

        if (terms.size() > MAX_TERMS) {
            return new SearchResult("", "", "请将检索条件缩小到 6 个关键词以内，再试一次。");
        }
        // 明确并列的技能仍按原句校验，避免漏掉必选关系。
        boolean hasConjunction = automaticTerms && CONJUNCTION.matcher(keywordQuery).find();
        if (terms.size() > 1 && hasConjunction && DISJUNCTION.matcher(keywordQuery).find()) {
            return new SearchResult("", "", "请明确哪些关键词必须同时出现，或把条件拆成两次查询。");
        }
        boolean requireAllInJd = hasConjunction && requiresAllTerms(keywordQuery, terms);
        return search(new SearchCriteria(city, terms, requireAllInJd, automaticTerms, filters), candidateIds, query.trim(), rewrite);
    }

    // 仅在用户明确要求推荐时按画像召回岗位，不再调用模型改写。
    SearchResult searchForReview(AiStreamClient.JobReview review) throws JsonProcessingException {
        // 只总结时返回空证据，缺少岗位方向时避免用偏好进行宽泛检索。
        if (review == null || !review.recommend()) {
            return new SearchResult("", "", null, null, List.of());
        }
        List<String> directions = searchKeywords(review.directions());
        if (directions.isEmpty()) {
            return new SearchResult("", "", "请补充希望从事的岗位方向。", null, List.of());
        }

        // 去掉重复城市；没有城市限制时只查一次全国范围。
        List<String> cities = conditionTerms(review.cities());
        if (cities.isEmpty()) {
            cities.add(null);
        }
        // 画像已经由模型提取，直接复用方向作为召回词，无需再次改写。
        var filters = normalizeFilters(new JobFilters(review.requirements(), review.preferences(), review.exclusions()));
        var criteria = new SearchCriteria(null, directions, false, true, filters);
        String query = String.join(" ", directions);
        var rewrite = new AiStreamClient.JobRewriteResult("SEARCH", directions, query);
        return executeSearch(criteria, cities, null, query, rewrite);
    }

    // 清理两种入口的条件，空条件使用原来的轻量检索。
    private JobFilters normalizeFilters(JobFilters filters) {
        // 兼容旧接口返回值。
        if (filters == null) {
            return null;
        }
        // 每项只计一次，空列表不触发扩大召回。
        var required = conditionTerms(filters.requirements());
        var preferred = conditionTerms(filters.preferences());
        var excluded = conditionTerms(filters.exclusions());
        if (required.isEmpty() && preferred.isEmpty() && excluded.isEmpty()) {
            return null;
        }
        return new JobFilters(required, preferred, excluded);
    }

    // 必须满足全部硬条件，命中任意排除项就淘汰。
    private List<AiJobEvidence> filterJobs(List<AiJobEvidence> jobs, JobFilters filters) {
        // 无硬条件和排除项时不扫描正文。
        if (filters == null || (filters.requirements().isEmpty() && filters.exclusions().isEmpty())) {
            return jobs;
        }
        // 两种召回方式使用同一套条件判断。
        List<AiJobEvidence> matches = new ArrayList<>();
        for (AiJobEvidence job : jobs) {
            String text = matchingText(job);
            if (filters.requirements().stream().allMatch(term -> JobConditionMatcher.matches(job, text, term))
                    && filters.exclusions().stream().noneMatch(term -> JobConditionMatcher.matches(job, text, term))) {
                matches.add(job);
            }
        }
        return matches;
    }

    // 每命中一项偏好加一分，未命中时仍保留岗位。
    private int preferenceScore(AiJobEvidence job, List<String> preferred) {
        // 标题和正文重复出现同一偏好时只加一次。
        String text = matchingText(job);
        return (int) preferred.stream().filter(term -> JobConditionMatcher.matches(job, text, term)).count();
    }

    // 只规范化用于匹配的文本，展示证据仍保留原始 JD。
    private String matchingText(AiJobEvidence job) {
        // 用句号分隔标题与正文，避免标题末尾的否定词影响正文。
        String text = normalizeRadicals(job.jobName() + "。" + job.jd()).toLowerCase(Locale.ROOT);
        return JobConditionMatcher.normalize(text);
    }

    // 保留全部有效限制，不对硬性要求和排除项套用检索词数量上限。
    private List<String> conditionTerms(List<String> values) {
        // 兼容未提供条件的旧数据。
        List<String> terms = new ArrayList<>();
        if (values == null) {
            return terms;
        }
        // 统一大小写和部首，防止同一偏好重复计分。
        for (String value : values) {
            if (StringUtils.hasText(value)) {
                String term = JobConditionMatcher.normalize(normalizeRadicals(value.trim()).toLowerCase(Locale.ROOT));
                if (!terms.contains(term)) {
                    terms.add(term);
                }
            }
        }
        return terms;
    }

    /** 使用已解析的条件重新查询，让换城追问保留匹配方式及同义词回退规则。 */
    SearchResult search(SearchCriteria criteria) throws JsonProcessingException {
        return search(criteria, null, String.join(" ", criteria.terms()), null);
    }

    /** 追问传入候选 ID 后，原词和同义词都只在这批岗位的正文中查找。 */
    private SearchResult search(SearchCriteria criteria, List<Long> candidateIds, String semanticQuery,
                                AiStreamClient.JobRewriteResult rewrite)
            throws JsonProcessingException {
        // 空城市表示全国，singletonList 允许这一个空元素。
        return executeSearch(criteria, java.util.Collections.singletonList(criteria.city()), candidateIds,
                semanticQuery, rewrite);
    }

    // 两个业务入口统一按城市召回，跨城市去重和排序后才截取前五条。
    private SearchResult executeSearch(SearchCriteria criteria, List<String> cities, List<Long> candidateIds,
                                       String query, AiStreamClient.JobRewriteResult rewrite) throws JsonProcessingException {
        // 各城市使用相同的检索条件，保留每个岗位的首次命中证据。
        Map<Long, AiJobEvidence> candidates = new LinkedHashMap<>();
        Map<Long, String> excerpts = new LinkedHashMap<>();
        for (String city : cities) {
            var jobs = recall(criteria.inCity(city), candidateIds, query, rewrite, excerpts);
            for (AiJobEvidence job : jobs) {
                candidates.putIfAbsent(job.id(), job);
            }
        }

        // 没有合格结果时说明检索范围，不向用户展示被淘汰的岗位。
        if (candidates.isEmpty()) {
            String scope = cities.get(0) == null ? "当前范围" : String.join("、", cities);
            String words = String.join("、", criteria.terms());
            String message = "在" + scope + "已收录正文的岗位中，暂未找到匹配「" + words + "」的结果。";
            if (candidateIds != null) {
                message = "上一轮返回的岗位中，没有找到正文符合这次条件的岗位。";
            } else if (criteria.filters() != null) {
                message = "在" + scope + "的「" + words + "」候选中，没有找到符合筛选条件的岗位。";
            } else if (criteria.requireAllInJd()) {
                message = "在" + scope + "内，暂未找到正文同时提到「" + words + "」的岗位。";
            }
            return new SearchResult("", "", message, criteria, List.of());
        }

        // 偏好只影响次序，同分保留原召回顺序，每个候选只计算一次偏好分。
        List<AiJobEvidence> ranked = new ArrayList<>(candidates.values());
        JobFilters filters = criteria.filters();
        if (filters != null && !filters.preferences().isEmpty()) {
            Map<Long, Integer> scores = new LinkedHashMap<>();
            for (AiJobEvidence job : ranked) {
                scores.put(job.id(), preferenceScore(job, filters.preferences()));
            }
            ranked.sort(Comparator.comparingInt(job -> -scores.get(job.id())));
        }

        // 最终清单与模型证据始终来自同一批岗位。
        var top = ranked.subList(0, Math.min(MAX_JOBS, ranked.size()));
        return renderJobs(top, criteria.terms(), criteria.requireAllInJd(), excerpts, criteria);
    }

    // 同一城市的原词、同义词检索共用候选上限及条件过滤。
    private List<AiJobEvidence> lookup(SearchCriteria criteria, List<String> terms, List<Long> ids) {
        // 无条件时沿用五条查询，避免普通技能搜索额外加载正文。
        if (criteria.filters() == null) {
            return mapper.search(criteria.city(), terms, criteria.requireAllInJd(), ids);
        }
        // 先过滤再判断是否需要补查，防止不合格记录占满前五条。
        var pool = mapper.searchCandidates(criteria.city(), terms, criteria.requireAllInJd(), ids, FILTER_CANDIDATES);
        return filterJobs(pool, criteria.filters());
    }

    // 共享单城召回路径，必选分组和指定候选范围不能被向量兜底放宽。
    private List<AiJobEvidence> recall(SearchCriteria criteria, List<Long> candidateIds, String semanticQuery,
                                       AiStreamClient.JobRewriteResult rewrite, Map<Long, String> matchedExcerpts) {
        // 优先查询原词，未命中后再尝试固定别名。
        String city = criteria.city();
        List<String> terms = criteria.terms();
        boolean requireAllInJd = criteria.requireAllInJd();
        List<AiJobEvidence> jobs = lookup(criteria, terms, candidateIds);
        if (jobs.isEmpty() && criteria.automaticTerms()) {

            // 如果 jobs 为空，则回滚一波，判断 term 是否在 SEARCH_ALIASES 中，如果在则用 SEARCH_ALIASES 中的值替换 term，然后重新查询
            List<String> fallbackTerms = terms.stream()
                    .map(term -> SEARCH_ALIASES.getOrDefault(term, term))
                    .distinct()
                    .toList();

            // 在 fallbackTerms 和 terms 不相等的情况下，重新查询
            if (!fallbackTerms.equals(terms)) {
                jobs = lookup(criteria, fallbackTerms, candidateIds);
                terms = fallbackTerms;
            }
        }
        // 结果不足时补查一次。指定关键词和限定候选的追问仍按原范围检索。
        boolean canExpand = criteria.automaticTerms() && candidateIds == null;
        boolean needsMore = canExpand && jobs.size() < MAX_JOBS;
        // 同一岗位也可能被扩展词命中，优先展示原词所在的正文。
        if (needsMore || !terms.equals(criteria.terms())) {
            for (AiJobEvidence job : jobs) {
                matchedExcerpts.put(job.id(), excerpt(job.jd(), terms, requireAllInJd));
            }
        }
        // 独立技能词已足够明确，SQL 不足时直接走向量兜底。
        if (needsMore && rewrite == null && criteria.filters() == null
                && !AiJobSearchIntentService.isSkillQuery(semanticQuery)) {
            rewrite = tryRewrite(semanticQuery);
        }
        // 多个必选条件只能用分组 SQL 补充。
        if (needsMore && requireAllInJd) {
            List<List<String>> groups = validatedGroups(criteria.terms(), rewrite);
            if (!groups.isEmpty()) {
                // 分组同义词也要过滤，避免排除项通过扩展查询重新出现。
                var pool = criteria.filters() == null ? mapper.searchByKeywordGroups(city, groups, null)
                        : mapper.searchGroupCandidates(city, groups, null, FILTER_CANDIDATES);
                var extra = filterJobs(pool, criteria.filters());
                for (AiJobEvidence job : extra) {
                    matchedExcerpts.putIfAbsent(job.id(), groupedExcerpt(job.jd(), groups));
                }
                jobs = mergeJobs(jobs, extra, groups);
            }
        }

        // 普通查询才允许用扩展词任选匹配。
        boolean allowExpansion = canExpand && !requireAllInJd;
        if (needsMore && allowExpansion) {
            if (rewrite != null && "SEARCH".equals(rewrite.intent())) {
                List<String> expanded = searchKeywords(rewrite.keywords());
                if (!expanded.isEmpty() && !expanded.equals(terms) && !expanded.equals(criteria.terms())) {
                    var extra = lookup(criteria, expanded, null);
                    for (AiJobEvidence job : extra) {
                        matchedExcerpts.putIfAbsent(job.id(), excerpt(job.jd(), expanded, false));
                    }
                    // 普通扩展词是任选关系，合为一组，避免同义词重复加分。
                    List<String> titleTerms = new ArrayList<>(terms);
                    titleTerms.addAll(expanded);
                    jobs = mergeJobs(jobs, extra, List.of(titleTerms));
                }
                if (StringUtils.hasText(rewrite.rewrittenQuery())) {
                    semanticQuery = rewrite.rewrittenQuery().trim();
                }
            }
        }

        // 扩展词仍未命中时，再查向量索引。
        if (jobs.isEmpty() && allowExpansion && (rewrite == null || "SEARCH".equals(rewrite.intent()))) {
            jobs = filterJobs(vectorJobs(semanticQuery, city, matchedExcerpts), criteria.filters());
        }
        return jobs;
    }

    // 根据向量命中的岗位 ID 回查 MySQL，排除已失效的正文片段。
    private List<AiJobEvidence> vectorJobs(String query, String city, Map<Long, String> excerpts) {
        // 没有向量结果时避免执行空 IN 查询。
        var hits = aiStreamClient.searchJobVectors(vectorQuery(query), city);
        if (hits.isEmpty()) {
            return List.of();
        }
        // 按向量返回顺序保留每个岗位首个仍有效的片段。
        Map<Long, AiJobEvidence> current = mapper.findCurrentEvidence(
                        hits.stream().map(AiStreamClient.VectorHit::jobId).distinct().toList(), city)
                .stream().collect(Collectors.toMap(AiJobEvidence::id, job -> job));
        List<AiJobEvidence> jobs = new ArrayList<>();
        for (var hit : hits) {
            AiJobEvidence job = current.get(hit.jobId());
            if (job != null && StringUtils.hasText(hit.excerpt()) && job.jd().contains(hit.excerpt())
                    && excerpts.putIfAbsent(hit.jobId(), hit.excerpt()) == null) {
                jobs.add(job);
            }
        }
        return jobs;
    }

    // 将候选岗位转换为模型证据和前端可识别的岗位清单。
    private SearchResult renderJobs(List<AiJobEvidence> jobs, List<String> matchedTerms, boolean requireAllInJd,
                                    Map<Long, String> matchedExcerpts, SearchCriteria criteria) throws JsonProcessingException {
        // 优先使用已经核对过的片段。
        String evidence = objectMapper.writeValueAsString(jobs.stream().map(job -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("jobId", job.id());
            item.put("title", job.jobName());
            item.put("company", job.company());
            item.put("city", job.city());
            // 两个入口均展示数据库实际薪资范围。
            if (job.salaryMin() != null && job.salaryMax() != null) {
                item.put("salary", job.salaryMin() + "K-" + job.salaryMax() + "K");
            }
            String evidenceText = matchedExcerpts.get(job.id());
            item.put("excerpt", evidenceText == null ? excerpt(job.jd(), matchedTerms, requireAllInJd) : evidenceText);
            return item;
        }).toList());
        // 岗位清单和证据使用相同顺序。
        StringBuilder sources = new StringBuilder("\n\n**检索到的岗位**\n");
        for (AiJobEvidence job : jobs) {
            sources.append("\n- 岗位 #").append(job.id()).append(" · ")
                    .append(job.jobName().replaceAll("\\s+", " ").trim());
        }
        return new SearchResult("岗位候选证据（JSON）：\n" + evidence, sources.toString(), null, criteria,
                jobs.stream().map(AiJobEvidence::id).toList());
    }

    /** 先合并两批候选再排序。同分时保留原顺序，原词命中的岗位在前。 */
    private List<AiJobEvidence> mergeJobs(List<AiJobEvidence> original, List<AiJobEvidence> extra,
                                         List<List<String>> groups) {
        if (extra.isEmpty()) {
            return original;
        }
        Map<Long, AiJobEvidence> jobs = new LinkedHashMap<>();
        for (AiJobEvidence job : original) {
            jobs.put(job.id(), job);
        }
        for (AiJobEvidence job : extra) {
            jobs.putIfAbsent(job.id(), job);
        }
        List<AiJobEvidence> ranked = new ArrayList<>(jobs.values());
        ranked.sort(Comparator.comparingInt((AiJobEvidence job) -> titleScore(job, groups)).reversed());
        // 保留所有合格候选，等待统一的偏好排序。
        return ranked;
    }

    /** 标题每覆盖一个条件加一分，同一组的多个同义词只算一次。 */
    private int titleScore(AiJobEvidence job, List<List<String>> groups) {
        if (!StringUtils.hasText(job.jobName())) {
            return 0;
        }
        String title = normalizeRadicals(job.jobName()).toLowerCase(Locale.ROOT);
        int score = 0;
        for (List<String> group : groups) {
            for (String term : group) {
                if (title.contains(term)) {
                    score++;
                    break;
                }
            }
        }
        return score;
    }

    /** 只清理向量查询两端的求职套话，保留正文中的专业词和否定条件。 */
    private String vectorQuery(String query) {
        String text = query.trim().replaceFirst("[？?。！!]+$", "");
        text = text.replaceFirst("^(?:我想找一份|帮我找|查找|有没有|有哪些)\\s*", "");
        // “负责人工智能开发”中的“人”属于“人工智能”，而“负责人”是岗位称谓。
        if (!text.startsWith("负责人") || text.startsWith("负责人工智能")) {
            text = text.replaceFirst("^负责\\s*", "");
        }
        text = text.replaceFirst("的(?:岗位|职位|工作)(?:吗)?$", "").trim();
        return text.isEmpty() ? query : text;
    }

    /** 每组首词必须对应原条件。缺组、换词或没有新增同义词时跳过查询。 */
    private List<List<String>> validatedGroups(List<String> original, AiStreamClient.JobRewriteResult rewrite) {
        if (rewrite == null || !"SEARCH".equals(rewrite.intent())
                || rewrite.keywordGroups().size() != original.size()) {
            return List.of();
        }
        List<List<String>> groups = new ArrayList<>();
        boolean hasAlias = false;
        for (int i = 0; i < original.size(); i++) {
            List<String> group = expandedTerms(rewrite.keywordGroups().get(i));
            if (group.isEmpty() || !original.get(i).equals(group.get(0))) {
                return List.of();
            }
            if (group.size() > 1) {
                hasAlias = true;
            }
            groups.add(group);
        }
        return hasAlias ? groups : List.of();
    }

    /** 不同岗位可能命中不同同义词，按本条 JD 的实际命中词截取证据。 */
    private String groupedExcerpt(String jd, List<List<String>> groups) {
        String lower = normalizeRadicals(jd).toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (List<String> group : groups) {
            for (String term : group) {
                if (lower.contains(term)) {
                    matches.add(term);
                    break;
                }
            }
        }
        return excerpt(jd, matches, true);
    }

    /** 改写服务不可用时，仅普通查询可继续走向量检索。 */
    private AiStreamClient.JobRewriteResult tryRewrite(String question) {
        try {
            return aiStreamClient.rewriteJobQuery(TraceContext.currentOrNew(), question);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    // 必选组不能缺项，也不能用改写出的少数组替代原句中更多的并列条件。
    private List<String> requiredKeywords(List<List<String>> groups, String query) {
        if (groups.size() < 2 || groups.size() > MAX_TERMS) {
            return List.of();
        }
        List<String> required = new ArrayList<>();
        for (List<String> group : groups) {
            if (group == null || group.isEmpty() || !StringUtils.hasText(group.get(0))) {
                return List.of();
            }
            String term = normalizeRadicals(group.get(0).trim()).toLowerCase(Locale.ROOT);
            if (term.length() < 2 || term.length() > MAX_TERM_LENGTH || GENERIC_TERMS.contains(term)
                    || required.contains(term)) {
                return List.of();
            }
            required.add(term);
        }
        // 存在显式并列时，组首词需按原顺序覆盖每个条件。
        long connectors = CONJUNCTION.matcher(query).results().count();
        long separators = query.chars().filter(c -> c == '、').count();
        if (connectors + separators >= required.size()
                || (connectors > 0 && !requiresAllTerms(query, required))) {
            return List.of();
        }
        return required;
    }

    // 首次检索和补查共用过滤规则，避免补查重新引入无关词。
    private List<String> searchKeywords(List<String> keywords) {
        return expandedTerms(keywords).stream()
                .filter(term -> !GENERIC_TERMS.contains(term))
                .toList();
    }

    // 模型生成的词同样需要去重、限制长度和数量。
    private List<String> expandedTerms(List<String> keywords) {
        List<String> terms = new ArrayList<>();
        if (keywords == null) {
            return terms;
        }
        for (String keyword : keywords) {
            if (!StringUtils.hasText(keyword)) {
                continue;
            }
            String term = normalizeRadicals(keyword.trim()).toLowerCase(Locale.ROOT);
            if (term.length() >= 2 && term.length() <= MAX_TERM_LENGTH && !terms.contains(term)) {
                terms.add(term);
            }
            if (terms.size() == MAX_TERMS) {
                break;
            }
        }
        return terms;
    }

    private boolean requiresAllTerms(String query, List<String> terms) {
        if (terms.size() < 2) {
            return false;
        }
        String joinedTerms = terms.stream().map(Pattern::quote)
                .collect(Collectors.joining("\\s*(?:和|以及|[、，,])\\s*"));
        return Pattern.compile(joinedTerms).matcher(query.toLowerCase(Locale.ROOT)).find();
    }

    // 提取关键词所在的片段
    private String excerpt(String text, List<String> terms, boolean requireAllInJd) {
        // 将 text 转换为小写
        String lower = normalizeRadicals(text).toLowerCase(Locale.ROOT);

        // 找到关键词在 text 中第一次出现的位置
        int hit = terms.stream().mapToInt(lower::indexOf).filter(index -> index >= 0).min().orElse(0);
        int start = Math.max(0, hit - EXCERPT_LEAD);
        int length = requireAllInJd ? EXCERPT_LENGTH - 2 : EXCERPT_LENGTH;
        String firstExcerpt = renderExcerpt(text, start, Math.min(text.length(), start + length));
        if (!requireAllInJd || terms.size() < 2) {
            return firstExcerpt;
        }

        String lowerExcerpt = normalizeRadicals(firstExcerpt).toLowerCase(Locale.ROOT);
        if (terms.stream().allMatch(lowerExcerpt::contains)) {
            return firstExcerpt;
        }

        String excerpts = excerptsForAllTerms(text, terms);
        return excerpts.isEmpty() ? firstExcerpt : excerpts;
    }

    private String excerptsForAllTerms(String text, List<String> terms) {
        // 为每段的两个省略号及段间换行预留空间。
        int windowLength = EXCERPT_LENGTH / terms.size() - 3;
        List<ExcerptRange> ranges = new ArrayList<>();
        String normalized = normalizeRadicals(text);
        for (String term : terms) {
            var match = Pattern.compile(Pattern.quote(term), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                    .matcher(normalized);
            if (match.find()) {
                int lead = Math.min(EXCERPT_LEAD, (windowLength - (match.end() - match.start())) / 2);
                int start = Math.max(0, match.start() - lead);
                ranges.add(new ExcerptRange(start, Math.min(text.length(), start + windowLength)));
            }
        }
        ranges.sort(Comparator.comparingInt(ExcerptRange::start));

        List<ExcerptRange> merged = new ArrayList<>();
        for (ExcerptRange range : ranges) {
            int last = merged.size() - 1;
            if (last >= 0 && range.start() <= merged.get(last).end()) {
                ExcerptRange previous = merged.get(last);
                merged.set(last, new ExcerptRange(previous.start(), Math.max(previous.end(), range.end())));
            } else {
                merged.add(range);
            }
        }

        return merged.stream().map(range -> renderExcerpt(text, range.start(), range.end()))
                .collect(Collectors.joining("\n"));
    }

    private String renderExcerpt(String text, int start, int end) {
        return (start > 0 ? "…" : "") + text.substring(start, end).trim()
                + (end < text.length() ? "…" : "");
    }

    private record ExcerptRange(int start, int end) {
    }

    record SearchCriteria(String city, List<String> terms, boolean requireAllInJd, boolean automaticTerms,
                          JobFilters filters) {
        // 兼容没有筛选条件的历史查询。
        SearchCriteria(String city, List<String> terms, boolean requireAllInJd, boolean automaticTerms) {
            // 无额外条件时不扩大候选集。
            this(city, terms, requireAllInJd, automaticTerms, null);
        }

        // 换城市时只替换城市，保留所有有效筛选条件。
        SearchCriteria inCity(String city) {
            return new SearchCriteria(city, terms, requireAllInJd, automaticTerms, filters);
        }
    }

    public record SearchResult(String context, String sources, String emptyResponse, SearchCriteria criteria,
                               List<Long> candidateIds) {
        SearchResult(String context, String sources, String emptyResponse) {
            this(context, sources, emptyResponse, null, List.of());
        }
    }
}
