package com.aidata.insights.service.ai.impl;

import com.aidata.insights.common.constant.RedisKeyConstant;
import com.aidata.insights.common.redis.RedisService;
import com.aidata.insights.dto.ai.AiChatMessage;
import com.aidata.insights.service.ai.AiStreamClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
class AiJobSearchIntentService {

    private static final Pattern SHORT_REPLY = Pattern.compile(
            "(?:(?:你|您|大家)?好(?:啊|呀|哇|哦)?|你好你好|早(?:上)?好|下午好|晚上好|谢谢(?:你|您)?|多谢|好的?|行|可以|"
                    + "收到|知道了|明白了|了解了|没问题|不用了|再见|拜拜|在吗|在不在|[嗯哦啊呃唔噢喔哈]+|hi|hey|hello|thanks|ok)"
                    + "[\\s\\p{P}\\p{S}]*", Pattern.CASE_INSENSITIVE);
    private static final Pattern GREETING_PREFIX = Pattern.compile(
            "^(?:你好|您好|早上好|下午好|晚上好|hi|hey|hello)[\\s\\p{P}]+", Pattern.CASE_INSENSITIVE);
    // 仅放行完整的直接查询。引号、冒号或分句内的岗位提法交给意图分类。
    private static final String QUERY_TEXT = "[^\\r\\n“”\"‘’'「」『』《》,，:：;；。！？!?]";
    private static final Pattern SEARCH_REQUEST = Pattern.compile(
            "(?:(?:请|帮我|我想|想)\\s*)*(?:查找|查一下|查询|搜索|找|查|搜|推荐|有哪些|有没有|有无|哪些|什么|哪个)"
                    + QUERY_TEXT + "{0,60}(?:岗位|职位|招聘|在招|JD)(?:(?:要求|提到|包含|需要|职责)"
                    + QUERY_TEXT + "{0,28})?[\\s。！？!?]*", Pattern.CASE_INSENSITIVE);
    private static final Pattern CITY_PREFIX = Pattern.compile("^([\\p{IsHan}]{2,8}?)\\s*(?:的\\s*)?(?=有哪些|有没有|有无|哪些|什么|哪个)");
    private static final Pattern SKILL_QUERY = Pattern.compile(
            "^(?:java|go|golang|python|javascript|typescript|c\\+\\+|c#|sql|mysql|redis|linux|docker|vue|react|spring(?: boot)?|django|"
                    + "数据分析|数据看板|前端开发|后端开发)[\\s\\p{P}]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CITY_FOLLOW_UP = Pattern.compile("^(?:那么|那)?\\s*(.{1,12}?)(?:呢|怎么样)[？?。！!]*$");
    private static final Pattern CANDIDATE_PREFIX = Pattern.compile(
            "^(?:其中|这些岗位|上述岗位|刚才(?:的)?这些岗位)[\\s，,]*");
    private static final Pattern CANDIDATE_QUESTION = Pattern.compile(
            "(?:有)?(?:哪些|哪个|有没有)?(?:岗位|职位)?\\s*(?:提到了?|要求|包含|需要)\\s*(\\S.*)");
    private static final String GUIDE = "你可以问我有哪些岗位，或者查询 JD 里的技能和职责。";
    private static final String CLARIFY = "你想查哪个城市、岗位方向或技能？例如「深圳有哪些 Java 岗位」。";
    private static final String INTENT_UNAVAILABLE = "暂时无法判断查询意图，请稍后重试。";

    private final AiStreamClient aiStreamClient;
    private final AiMarketContextService marketContextService;
    private final RedisService redisService;

    /** 在 JD 查询之前判断意图，并在明确的城市追问中继承上一轮条件。 */
    Decision decide(Long userId, Long conversationPk, String traceId, List<AiChatMessage> messages, String city) {
        String question = messages.get(messages.size() - 1).getContent().trim();
        if (SHORT_REPLY.matcher(question).matches()) {
            return new Decision(null, null, GUIDE);
        }
        question = GREETING_PREFIX.matcher(question).replaceFirst("").trim();
        var candidatePrefix = CANDIDATE_PREFIX.matcher(question);
        if (candidatePrefix.find()) {
            return refineCandidates(conversationPk, question.substring(candidatePrefix.end()));
        }
        if (isSearchRequest(question)) {
            return new Decision(question, city, null);
        }

        // 判断是否是城市追问
        var followUp = CITY_FOLLOW_UP.matcher(question);
        if (followUp.matches()) {
            String cityText = followUp.group(1).trim();
            String mentionedCity = marketContextService.extractCity(cityText);
            if (mentionedCity != null && (cityText.equals(mentionedCity) || cityText.equals(mentionedCity + "市"))) {
                return changeCity(conversationPk, StringUtils.hasText(city) ? city.trim() : mentionedCity);
            }
        }

        // 只有模型明确判定需要补充条件时才追问，调用失败时提示用户重试。
        try {
            // 一次调用获取意图和改写结果，保留用户原话供 SQL 优先检索。
            var rewrite = aiStreamClient.rewriteJobQuery(traceId, question);
            return switch (rewrite.intent()) {
                case "SEARCH" -> new Decision(question, city, null, null, null, rewrite);
                case "OUT_OF_SCOPE" -> new Decision(null, null, GUIDE);
                case "CLARIFY" -> new Decision(null, null, CLARIFY);
                default -> {
                    log.warn("岗位意图识别返回未知分类: traceId={}", traceId);
                    yield new Decision(null, null, INTENT_UNAVAILABLE);
                }
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Decision(null, null, INTENT_UNAVAILABLE);
        } catch (Exception e) {
            log.warn("岗位意图识别失败: traceId={}, error={}", traceId, e.getClass().getSimpleName());
            return new Decision(null, null, INTENT_UNAVAILABLE);
        }
    }

    /** 用数据库已验证归属的会话主键读取条件，无记录时请用户补充。 */
    private Decision changeCity(Long conversationPk, String city) {
        return previousSearch(conversationPk)
                .map(previous -> new Decision(null, city, null, previous.criteria().inCity(city), null, null))
                .orElseGet(() -> new Decision(null, null, CLARIFY));
    }

    /** “其中”指向最近实际返回的岗位，缺少候选或筛选条件时请用户补充。 */
    private Decision refineCandidates(Long conversationPk, String question) {
        var filter = CANDIDATE_QUESTION.matcher(question);
        if (!filter.matches()) {
            return new Decision(null, null, "你想在这批岗位里确认哪个技能或职责？");
        }
        return previousSearch(conversationPk)
                .filter(previous -> previous.candidateIds() != null && !previous.candidateIds().isEmpty())
                .map(previous -> new Decision(filter.group(1), previous.criteria().city(), null, null,
                        previous.candidateIds(), null))
                .orElseGet(() -> new Decision(null, null, "上一轮没有可供筛选的岗位，请先查一批岗位。"));
    }

    private Optional<PreviousSearch> previousSearch(Long conversationPk) {
        try {
            return redisService.get(RedisKeyConstant.aiJobSearchCriteria(conversationPk), PreviousSearch.class);
        } catch (RuntimeException e) {
            log.warn("读取岗位检索条件失败: conversationPk={}, error={}", conversationPk, e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** 保存实际执行过的检索，含零结果的查询。未进入数据库的请求不会更新条件。 */
    void remember(Long conversationPk, int sequence, AiJobSearchService.SearchResult result) {
        if (result.criteria() == null) {
            return;
        }
        try {
            redisService.setIfNewer(RedisKeyConstant.aiJobSearchCriteria(conversationPk), sequence,
                    new PreviousSearch(sequence, result.criteria(), result.candidateIds()),
                    Duration.ofSeconds(RedisKeyConstant.AI_CONVERSATION_SEQ_TTL));
        } catch (RuntimeException e) {
            log.warn("保存岗位检索条件失败: conversationPk={}, error={}", conversationPk, e.getClass().getSimpleName());
        }
    }

    private boolean isSearchRequest(String question) {
        if (SKILL_QUERY.matcher(question).matches() || SEARCH_REQUEST.matcher(question).matches()) {
            return true;
        }
        // 城市开头的问句先核对城市全名，避免将任意句子前缀当作地点。
        var prefix = CITY_PREFIX.matcher(question);
        if (!prefix.find() || !SEARCH_REQUEST.matcher(question.substring(prefix.end())).matches()) {
            return false;
        }
        String cityText = prefix.group(1);
        String knownCity = marketContextService.extractCity(cityText);
        return knownCity != null && (cityText.equals(knownCity) || cityText.equals(knownCity + "市"));
    }

    record PreviousSearch(int sequence, AiJobSearchService.SearchCriteria criteria, List<Long> candidateIds) {
    }

    record Decision(String query, String city, String reply, AiJobSearchService.SearchCriteria criteria,
                    List<Long> candidateIds, AiStreamClient.JobRewriteResult rewrite) {
        Decision(String query, String city, String reply) {
            this(query, city, reply, null, null, null);
        }
    }
}
