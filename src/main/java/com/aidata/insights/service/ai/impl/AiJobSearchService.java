package com.aidata.insights.service.ai.impl;

import com.aidata.insights.mapper.ai.AiJobSearchMapper;
import com.aidata.insights.vo.ai.AiJobEvidence;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class AiJobSearchService {

    private static final int MAX_TERMS = 6;
    private static final int MAX_TERM_LENGTH = 32;
    private static final int EXCERPT_LENGTH = 640;
    private static final int EXCERPT_LEAD = 100;
    private static final Pattern QUERY_SEPARATORS = Pattern.compile(
            "帮我|找一下|找一找|看一下|看看|有哪些|哪里有|哪个|哪些|有没有|是否|提到|要求|需要|经验|职位描述|岗位|职位|"
                    + "相关|关于|的|和|以及|或者|[\\s,.!?;:()，。！？、；：（）]+",
            Pattern.CASE_INSENSITIVE);

    private final AiJobSearchMapper mapper;
    private final ObjectMapper objectMapper;
    private final AiMarketContextService marketContextService;

    public SearchResult search(String question, String requestedCity, List<String> keywords) throws JsonProcessingException {
        String city = StringUtils.hasText(requestedCity) ? requestedCity.trim() : marketContextService.extractCity(question);
        String query = city == null ? question : question.replace(city, " ");

        // 提取关键词 keywords
        List<String> terms = (keywords == null || keywords.isEmpty()
                ? QUERY_SEPARATORS.splitAsStream(query)
                : keywords.stream())
                .map(term -> term.trim().toLowerCase(Locale.ROOT))
                .filter(term -> term.length() >= 2 && term.length() <= MAX_TERM_LENGTH)
                .distinct()
                .limit(MAX_TERMS)
                .toList();
        if (terms.isEmpty()) {
            return new SearchResult("", "", "请提供岗位方向、技能或职责关键词，例如 Python、数据看板。");
        }

        // 将提取到的 keywords 作为条件，去数据库中查询
        List<AiJobEvidence> jobs = mapper.search(city, terms);
        if (jobs.isEmpty()) {
            return new SearchResult("", "", "在当前筛选范围内，暂未找到包含这些关键词的岗位正文。可以换一组关键词再试。");
        }

        String evidence = objectMapper.writeValueAsString(jobs.stream().map(job -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("jobId", job.id());
            item.put("title", job.jobName());
            item.put("company", job.company());
            item.put("city", job.city());
            item.put("excerpt", excerpt(job.jd(), terms));
            return item;
        }).toList());
        StringBuilder sources = new StringBuilder("\n\n**检索到的岗位**\n");
        for (AiJobEvidence job : jobs) {
            sources.append("\n- 岗位 #").append(job.id()).append(" · ")
                    .append(job.jobName().replaceAll("\\s+", " ").trim());
        }
        return new SearchResult("岗位候选证据（JSON）：\n" + evidence, sources.toString(), null);
    }

    private String excerpt(String text, List<String> terms) {
        String lower = text.toLowerCase(Locale.ROOT);
        int hit = terms.stream().mapToInt(lower::indexOf).filter(index -> index >= 0).min().orElse(0);
        int start = Math.max(0, hit - EXCERPT_LEAD);
        int end = Math.min(text.length(), start + EXCERPT_LENGTH);
        return (start > 0 ? "…" : "") + text.substring(start, end).trim()
                + (end < text.length() ? "…" : "");
    }

    public record SearchResult(String context, String sources, String emptyResponse) {
    }
}
