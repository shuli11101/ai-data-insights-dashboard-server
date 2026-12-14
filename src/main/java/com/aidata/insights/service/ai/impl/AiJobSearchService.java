package com.aidata.insights.service.ai.impl;

import com.aidata.insights.common.trace.TraceContext;
import com.aidata.insights.mapper.ai.AiJobSearchMapper;
import com.aidata.insights.service.ai.AiStreamClient;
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
    private static final Set<String> GENERIC_TERMS = Set.of("工作", "系统", "同时");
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

        // 提取关键词 keywords
        boolean automaticTerms = keywords == null || keywords.isEmpty();
        // 仅调整拆词用的文本，保留用户原话用于查询改写和向量检索。
        String keywordQuery = INTERACTION_WITH.matcher(normalizeRadicals(query)).replaceAll("$1$2与");

        // 根据 keywords 是否为空，决定选用哪个作为词源
        List<String> terms = (automaticTerms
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
        boolean hasConjunction = automaticTerms && CONJUNCTION.matcher(keywordQuery).find();
        if (terms.size() > 1 && hasConjunction && DISJUNCTION.matcher(keywordQuery).find()) {
            return new SearchResult("", "", "请明确哪些关键词必须同时出现，或把条件拆成两次查询。");
        }
        boolean requireAllInJd = hasConjunction && requiresAllTerms(keywordQuery, terms);
        return search(new SearchCriteria(city, terms, requireAllInJd, automaticTerms), candidateIds, query.trim(), rewrite);
    }

    /** 使用已解析的条件重新查询，让换城追问保留匹配方式及同义词回退规则。 */
    SearchResult search(SearchCriteria criteria) throws JsonProcessingException {
        return search(criteria, null, String.join(" ", criteria.terms()), null);
    }

    /** 追问传入候选 ID 后，原词和同义词都只在这批岗位的正文中查找。 */
    private SearchResult search(SearchCriteria criteria, List<Long> candidateIds, String semanticQuery,
                                AiStreamClient.JobRewriteResult rewrite)
            throws JsonProcessingException {
        String city = criteria.city();
        List<String> terms = criteria.terms();
        boolean requireAllInJd = criteria.requireAllInJd();
        List<AiJobEvidence> jobs = mapper.search(city, terms, requireAllInJd, candidateIds);
        if (jobs.isEmpty() && criteria.automaticTerms()) {

            // 如果 jobs 为空，则回滚一波，判断 term 是否在 SEARCH_ALIASES 中，如果在则用 SEARCH_ALIASES 中的值替换 term，然后重新查询
            List<String> fallbackTerms = terms.stream()
                    .map(term -> SEARCH_ALIASES.getOrDefault(term, term))
                    .distinct()
                    .toList();

            // 在 fallbackTerms 和 terms 不相等的情况下，重新查询
            if (!fallbackTerms.equals(terms)) {
                jobs = mapper.search(city, fallbackTerms, requireAllInJd, candidateIds);
                terms = fallbackTerms;
            }
        }
        // 结果不足时补查一次。指定关键词和限定候选的追问仍按原范围检索。
        Map<Long, String> matchedExcerpts = new LinkedHashMap<>();
        boolean canExpand = criteria.automaticTerms() && candidateIds == null;
        boolean needsMore = canExpand && jobs.size() < MAX_JOBS;
        // 同一岗位也可能被扩展词命中，优先展示原词所在的正文。
        if (needsMore) {
            for (AiJobEvidence job : jobs) {
                matchedExcerpts.put(job.id(), excerpt(job.jd(), terms, requireAllInJd));
            }
        }
        if (needsMore && rewrite == null) {
            rewrite = tryRewrite(semanticQuery);
        }
        // 多个必选条件只能用分组 SQL 补充。
        if (needsMore && requireAllInJd) {
            List<List<String>> groups = validatedGroups(criteria.terms(), rewrite);
            if (!groups.isEmpty()) {
                var extra = mapper.searchByKeywordGroups(city, groups, null);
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
                List<String> expanded = expandedTerms(rewrite.keywords());
                if (!expanded.isEmpty() && !expanded.equals(terms) && !expanded.equals(criteria.terms())) {
                    var extra = mapper.search(city, expanded, false, null);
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
            var hits = aiStreamClient.searchJobVectors(vectorQuery(semanticQuery), city);
            if (!hits.isEmpty()) {
                Map<Long, AiJobEvidence> current = mapper.findCurrentEvidence(
                                hits.stream().map(AiStreamClient.VectorHit::jobId).distinct().toList(), city)
                        .stream().collect(Collectors.toMap(AiJobEvidence::id, job -> job));
                List<AiJobEvidence> vectorJobs = new ArrayList<>();
                for (var hit : hits) {
                    AiJobEvidence job = current.get(hit.jobId());
                    if (job != null && StringUtils.hasText(hit.excerpt()) && job.jd().contains(hit.excerpt())
                            && matchedExcerpts.putIfAbsent(hit.jobId(), hit.excerpt()) == null) {
                        vectorJobs.add(job);
                    }
                }
                jobs = vectorJobs;
            }
        }
        if (jobs.isEmpty()) {
            String message = candidateIds != null
                    ? "上一轮返回的岗位中，没有找到正文符合这次条件的岗位。"
                    : requireAllInJd
                    ? "在当前筛选范围内，暂未找到正文同时提到这些关键词的岗位。"
                    : "在当前筛选范围内，暂未找到包含这些关键词的岗位正文。可以换一组关键词再试。";
            return new SearchResult("", "", message, criteria, List.of());
        }

        List<String> matchedTerms = terms;
        String evidence = objectMapper.writeValueAsString(jobs.stream().map(job -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("jobId", job.id());
            item.put("title", job.jobName());
            item.put("company", job.company());
            item.put("city", job.city());
            String evidenceText = matchedExcerpts.get(job.id());
            item.put("excerpt", evidenceText == null ? excerpt(job.jd(), matchedTerms, requireAllInJd) : evidenceText);
            return item;
        }).toList());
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
        return ranked.subList(0, Math.min(MAX_JOBS, ranked.size()));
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

    /** 模型生成的词同样需要去重、限制长度和数量。 */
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

    record SearchCriteria(String city, List<String> terms, boolean requireAllInJd, boolean automaticTerms) {
        SearchCriteria inCity(String city) {
            return new SearchCriteria(city, terms, requireAllInJd, automaticTerms);
        }
    }

    public record SearchResult(String context, String sources, String emptyResponse, SearchCriteria criteria,
                               List<Long> candidateIds) {
        SearchResult(String context, String sources, String emptyResponse) {
            this(context, sources, emptyResponse, null, List.of());
        }
    }
}
