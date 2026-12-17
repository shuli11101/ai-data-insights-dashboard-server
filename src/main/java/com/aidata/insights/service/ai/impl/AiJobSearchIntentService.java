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

    // 只识别明确重开话题的表达，换城市、修改偏好等普通追问不触发重置。
    private static final Pattern NEW_TOPIC = Pattern.compile(
            "^(?:请|我想|我们|那|现在|帮我|[，,\\s])*(?:换(?:一?个)?(?:求职|岗位|职业)?(?:方向|话题)|重新开始|忘掉之前的条件|不找[^，,。]{1,24}了[，,\\s]*(?:改|换|想找))");
    private static final Pattern KEEP_CONDITIONS = Pattern.compile("(?<!不)沿用|(?<!不)保留|不变|照旧|还是在|和之前一样|跟之前一样");
    private static final Pattern REFERS_TO_ANSWER = Pattern.compile("刚才|上面|前面|推荐的|第[一二三四五1-5]|这些|那个|这个");

    // 明确要求保留原条件时，交由模型按用户指示继续修改。
    private static boolean startsNewTopic(String text) {
        // 仅从用户句首识别切换，避免把回答中的建议当成用户指令。
        return NEW_TOPIC.matcher(text.strip()).find() && !KEEP_CONDITIONS.matcher(text).find();
    }

    // 返回最近一次明确切换的位置，未找到时返回 -1。
    private int topicStart(List<AiChatMessage> messages) {
        // 倒序扫描，连续换方向时只保留最后一次。
        for (int i = messages.size() - 1; i >= 0; i--) {
            AiChatMessage message = messages.get(i);
            if ("user".equals(message.getRole()) && startsNewTopic(message.getContent())) {
                return i;
            }
        }
        return -1;
    }

    // 生成最终回答时也隔离旧话题，不修改原会话记录。
    List<AiChatMessage> currentTopic(List<AiChatMessage> messages) {
        // 仅裁剪本次发送给模型的视图。
        int start = topicStart(messages);
        return start < 0 ? messages : messages.subList(start, messages.size());
    }

    // 排除末尾的当前问题，从最近 N 条历史消息开始，按原顺序复制。
    List<AiChatMessage> recentHistory(List<AiChatMessage> messages) {
        // 普通输入按配置的窗口裁剪。
        return recentHistory(messages, aiProperties.getRewriteHistoryMessages());
    }

    // 数据库已按摘要进度裁剪时，允许保留窗口外尚未生成摘要的原文。
    private List<AiChatMessage> recentHistory(List<AiChatMessage> messages, int limit) {
        // 最后一条是本轮问题，不重复放入历史。
        int end = messages.size() - 1;
        if (end <= 0) {
            return List.of();
        }
        // 只向改写接口发送清理后的历史副本。
        int start = Math.max(0, end - limit);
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

    // 只清理发给模型的历史副本，保留数据库和页面上的真实岗位链接。
    static String withoutSources(String text) {
        // 从第一次出现系统清单的位置截断，兼容历史重复清单。
        int sources = text.indexOf("\n\n**检索到的岗位**");
        return sources < 0 ? text : text.substring(0, sources).trim();
    }

    // 改写和摘要只保留前 300 个 Unicode 码点。
    private String answerForRewrite(String text) {
        // 先去掉来源，再按码点截断正文。
        text = withoutSources(text);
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
    private static final Pattern SKILL_QUERY = Pattern.compile(
            "^(?:java|go|golang|python|javascript|typescript|c\\+\\+|c#|sql|mysql|redis|linux|docker|vue|react|spring(?: boot)?|django|"
                    + "数据分析|数据看板|前端开发|后端开发)[\\s\\p{P}]*$", Pattern.CASE_INSENSITIVE);
    // 将“北京呢”和“北京的呢”中的语气部分留在捕获组外，城市仍需通过词典校验。
    private static final Pattern CITY_FOLLOW_UP = Pattern.compile(
            "^(?:那么|那)?\\s*(.{1,12}?)\\s*的?\\s*(?:呢|怎么样)[？?。！!]*$");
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
            // 关闭原文窗口时每轮更新，否则为下一轮的问答预留两条位置。
            int window = aiProperties.getRewriteHistoryMessages();
            int threshold = window == 0 ? 1 : Math.min(aiProperties.getSummaryMinMessages(), 29 - window);
            if (pending.size() < Math.max(1, threshold)) {
                return;
            }
            String summary = conversation.getSummary();
            Integer lastSeq = conversation.getSummarySeq();
            for (int start = 0; start < pending.size(); start += SUMMARY_BATCH_SIZE) {
                int end = Math.min(start + SUMMARY_BATCH_SIZE, pending.size());
                List<Map<String, String>> messages = new ArrayList<>();
                // 只提交角色与正文，去掉历史回答中的岗位清单。
                for (AiMessage message : pending.subList(start, end)) {
                    String text = message.getContent();
                    // 切换语句移出窗口后，丢弃旧摘要及本批中切换前的消息。
                    if ("user".equals(message.getRole()) && startsNewTopic(text)) {
                        summary = null;
                        messages.clear();
                    }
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

    // 意图识别和检索补查使用同一个快速通道判断。
    static boolean isSkillQuery(String question) {
        return SKILL_QUERY.matcher(question).matches();
    }

    // 从已验证归属的会话中补齐窗口外待摘要消息，避免延迟更新造成上下文缺口。
    Decision decideForConversation(AiConversation conversation, int currentSeq, String traceId,
                                   List<AiChatMessage> messages, String city) {
        // 窗口为零时尊重关闭历史的配置。
        if (aiProperties.getRewriteHistoryMessages() == 0) {
            return decide(conversation.getSummary(), conversation.getId(), traceId, messages, city);
        }
        // 数据库使用实际序号划分范围，不假设序号一定连续。
        int lastSeq = conversation.getSummarySeq() == null ? -1 : conversation.getSummarySeq();
        List<AiChatMessage> input = new ArrayList<>();
        try {
            for (AiMessage row : aiMessageMapper.findRewriteHistory(conversation.getId(), lastSeq, currentSeq)) {
                input.add(new AiChatMessage(row.getRole(), row.getContent()));
            }
        } catch (RuntimeException e) {
            // 查询失败时仍使用客户端最近窗口，避免整轮问答失败。
            log.warn("读取待摘要历史失败，使用最近窗口: traceId={}, error={}", traceId, e.getClass().getSimpleName());
            return decide(conversation.getSummary(), conversation.getId(), traceId, messages, city);
        }
        // 数据库查询排除了当前问题，末尾只追加一次。
        int limit = input.size();
        input.add(messages.get(messages.size() - 1));
        return decide(conversation.getSummary(), conversation.getId(), traceId, input, city, limit);
    }

    // 无数据库历史时按原来的客户端窗口判断意图。
    Decision decide(String summary, Long conversationPk, String traceId, List<AiChatMessage> messages, String city) {
        // 窗口大小不超过 FastAPI 接受的历史条数。
        return decide(summary, conversationPk, traceId, messages, city, Math.min(30, aiProperties.getRewriteHistoryMessages()));
    }

    /** 在 JD 查询之前判断意图，并在明确的城市追问中继承上一轮条件。 */
    private Decision decide(String summary, Long conversationPk, String traceId, List<AiChatMessage> messages,
                            String city, int limit) {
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
        // 切换指令仍在窗口内时，旧摘要不能用于改写、技能召回或求职回顾。
        int boundary = topicStart(messages);
        int windowStart = Math.max(0, messages.size() - 1 - limit);
        boolean reset = boundary >= windowStart;
        var history = recentHistory(reset ? messages.subList(boundary, messages.size()) : messages, limit);
        if (reset) {
            summary = null;
            // 普通细化追问只参考用户原话，避免将助手推荐的城市当成目标城市。
            if (!history.isEmpty() && !REFERS_TO_ANSWER.matcher(question).find()) {
                history.removeIf(message -> "assistant".equals(message.getRole()));
            }
        }
        boolean hasContext = StringUtils.hasText(summary) || !history.isEmpty();
        // 只有无上下文的技能词才直查，避免“先说城市，再补技能”时丢掉城市。
        if (!hasContext && isSkillQuery(question)) {
            return new Decision(question, city, null);
        }

        // 上一轮只指定了城市时保留该条件，即使模型改写漏写城市也不扩大到全国。
        if (!StringUtils.hasText(city) && isSkillQuery(question)) {
            city = previousCityOnly(history);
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
                // 保留原问题及画像，由回顾服务决定是否查询岗位。
                case "REVIEW" -> new Decision(question, null, null, null, null, rewrite);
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

    // 仅识别最近一条用户消息中的单独城市请求，不从助手回复或更早话题提取城市。
    private String previousCityOnly(List<AiChatMessage> history) {
        // 去除请求前后缀后必须完整匹配城市，避免把“不考虑北京”误当成意向城市。
        for (int i = history.size() - 1; i >= 0; i--) {
            AiChatMessage message = history.get(i);
            if (!"user".equals(message.getRole())) {
                continue;
            }
            String text = message.getContent().strip()
                    .replaceFirst("^(?:我想看|我想找|帮我找|看看|想看|想找|那)\\s*", "")
                    .replaceFirst("(?:的)?(?:呢)?[。？?！!]*$", "").strip();
            String city = marketContextService.extractCity(text);
            return city != null && (text.equals(city) || text.equals(city + "市")) ? city : null;
        }
        return null;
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

    record PreviousSearch(int sequence, AiJobSearchService.SearchCriteria criteria, List<Long> candidateIds) {
    }

    record Decision(String query, String city, String reply, AiJobSearchService.SearchCriteria criteria,
                    List<Long> candidateIds, AiStreamClient.JobRewriteResult rewrite) {
        // 判断本轮是否需要回顾历史岗位。
        boolean isReview() {
            // 直接查询技能时没有改写结果。
            return rewrite != null && "REVIEW".equals(rewrite.intent());
        }

        // 为无需携带改写结果的直接查询和回复构造决策。
        Decision(String query, String city, String reply) {
            this(query, city, reply, null, null, null);
        }
    }
}
