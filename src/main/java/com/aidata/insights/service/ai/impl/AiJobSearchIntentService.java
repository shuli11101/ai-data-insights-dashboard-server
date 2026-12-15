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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
class AiJobSearchIntentService {

    // 排除末尾的当前问题，从最近 N 条历史消息开始，按原顺序复制。
    List<AiChatMessage> recentHistory(List<AiChatMessage> messages) {
        int end = messages.size() - 1;
        if (end <= 0) {
            return List.of();
        }
        int start = Math.max(0, end - aiProperties.getRewriteHistoryMessages());
        List<AiChatMessage> history = new ArrayList<>();
        for (int i = start; i < end; i++) {
            AiChatMessage message = messages.get(i);
            String text = message.getContent();
            if ("assistant".equals(message.getRole())) {
                text = answerForRewrite(text);
            }
            if (!text.isBlank()) {
                history.add(new AiChatMessage(message.getRole(), text));
            }
        }
        return history;
    }

    // 只清理改写用的回答，去掉岗位清单，最多保留 300 个 Unicode 码点。
    private String answerForRewrite(String text) {
        int sources = text.indexOf("\n\n**检索到的岗位**");
        if (sources >= 0) {
            text = text.substring(0, sources).trim();
        }
        if (text.codePointCount(0, text.length()) > 300) {
            return text.substring(0, text.offsetByCodePoints(0, 300));
        }
        return text;
    }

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
    private final AiProperties aiProperties;
    private final AiMessageMapper aiMessageMapper;
    private final AiConversationMapper aiConversationMapper;

    // 与 FastAPI 的 messages 数量上限保持一致。
    private static final int SUMMARY_BATCH_SIZE = 10;

    /** 回复结束后增量更新摘要。失败时保留已完成的批次，下轮再试。 */
    void refreshSummary(AiConversation conversation, int currentSeq, String traceId) {
        try {
            List<AiMessage> pending = pendingSummaryMessages(conversation, currentSeq);
            String summary = conversation.getSummary();
            Integer lastSeq = conversation.getSummarySeq();
            for (int start = 0; start < pending.size(); start += SUMMARY_BATCH_SIZE) {
                int end = Math.min(start + SUMMARY_BATCH_SIZE, pending.size());
                List<Map<String, String>> messages = new ArrayList<>();
                // 只提交角色与正文，去掉历史回答中的岗位清单。
                for (AiMessage message : pending.subList(start, end)) {
                    String text = message.getContent();
                    if ("assistant".equals(message.getRole())) {
                        text = answerForRewrite(text);
                    }
                    if (!text.isBlank()) {
                        messages.add(Map.of("role", message.getRole(), "content", text));
                    }
                }
                if (!messages.isEmpty()) {
                    summary = aiStreamClient.summarizeJobs(traceId, summary, messages);
                }

                // 有其他请求先推进了摘要时，放弃当前任务，避免覆盖新结果。
                int nextSeq = pending.get(end - 1).getSeq();
                if (aiConversationMapper.advanceSummary(conversation.getId(), lastSeq, nextSeq, summary) == 0) {
                    return;
                }
                lastSeq = nextSeq;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("更新岗位摘要失败，下轮重试: traceId={}, error={}", traceId, e.getClass().getSimpleName());
        }
    }

    // 取出尚未总结且已移出滑动窗口的消息，保留 seq 供保存摘要时使用。
    List<AiMessage> pendingSummaryMessages(AiConversation conversation, int currentSeq) {
        // 首次生成摘要时，从第 0 条消息开始读取。
        int lastSeq = conversation.getSummarySeq() == null ? -1 : conversation.getSummarySeq();
        List<AiMessage> history = aiMessageMapper.findUnsummarized(conversation.getId(), lastSeq, currentSeq);

        // 序号可能跳号，按实际条数留下窗口内的原文。
        int count = history.size() - aiProperties.getRewriteHistoryMessages();
        if (count <= 0) {
            return List.of();
        }
        return List.copyOf(history.subList(0, count));
    }

    /** 在 JD 查询之前判断意图，并在明确的城市追问中继承上一轮条件。 */
    Decision decide(String summary, Long conversationPk, String traceId, List<AiChatMessage> messages, String city) {
        // 当前问题单独保留，避免在历史中重复发送。
        String question = messages.get(messages.size() - 1).getContent().trim();
        if (SHORT_REPLY.matcher(question).matches()) {
            return new Decision(null, null, GUIDE);
        }
        question = GREETING_PREFIX.matcher(question).replaceFirst("").trim();
        var candidatePrefix = CANDIDATE_PREFIX.matcher(question);
        if (candidatePrefix.find()) {
            return refineCandidates(conversationPk, question.substring(candidatePrefix.end()));
        }
        var history = recentHistory(messages);
        boolean hasContext = StringUtils.hasText(summary) || !history.isEmpty();
        // 独立的技术名直接开启新检索，其他多轮问题交给模型判断是否承接。
        if (SKILL_QUERY.matcher(question).matches() || (!hasContext && isSearchRequest(question))) {
            return new Decision(question, city, null);
        }

        // 判断是否是城市追问
        var followUp = CITY_FOLLOW_UP.matcher(question);
        if (followUp.matches()) {
            String cityText = followUp.group(1).trim();
            String mentionedCity = marketContextService.extractCity(cityText);
            if (mentionedCity != null && (cityText.equals(mentionedCity) || cityText.equals(mentionedCity + "市"))) {
                // 明确换城时优先使用本轮城市，历史不足时才依赖 Redis 中的上次检索。
                if (!hasContext) {
                    return changeCity(conversationPk, mentionedCity);
                }
                city = mentionedCity;
            }
        }

        // 只有模型明确判定需要补充条件时才追问，调用失败时提示用户重试。
        try {
            // 多轮改写用完整上下文区分缓存。
            var rewrite = hasContext
                    ? aiStreamClient.rewriteJobQuery(traceId, question, summary, history)
                    : aiStreamClient.rewriteJobQuery(traceId, question);
            // 追问先补全语义，避免只拿“网页的”这样的片段检索。
            String query = hasContext && StringUtils.hasText(rewrite.rewrittenQuery())
                    ? rewrite.rewrittenQuery() : question;
            return switch (rewrite.intent()) {
                case "SEARCH" -> new Decision(query, city, null, null, null, rewrite);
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
        if (SEARCH_REQUEST.matcher(question).matches()) {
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
