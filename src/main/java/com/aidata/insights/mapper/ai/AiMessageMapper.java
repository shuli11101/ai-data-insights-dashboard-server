package com.aidata.insights.mapper.ai;

import com.aidata.insights.entity.AiMessage;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * AI 会话消息 Mapper
 */
@Mapper
public interface AiMessageMapper extends BaseMapper<AiMessage> {

    // 先取最近 30 条未摘要消息，再恢复时间顺序，避免前端窗口截断后漏掉待摘要内容。
    @Select("""
            SELECT seq, role, content FROM (
                SELECT id, seq, role, content FROM ai_message
                WHERE conversation_pk = #{conversationPk}
                  AND seq > #{lastSummarySeq} AND seq < #{currentSeq}
                ORDER BY seq DESC, id DESC LIMIT 30
            ) recent ORDER BY seq, id
            """)
    List<AiMessage> findRewriteHistory(@Param("conversationPk") Long conversationPk,
                                       @Param("lastSummarySeq") int lastSummarySeq,
                                       @Param("currentSeq") int currentSeq);

    // 只读取本会话上次摘要之后、当前问题之前的消息，按对话顺序返回。
    @Select("""
            SELECT seq, role, content
            FROM ai_message
            WHERE conversation_pk = #{conversationPk}
              AND seq > #{lastSummarySeq} AND seq < #{currentSeq}
            ORDER BY seq, id
            """)
    List<AiMessage> findUnsummarized(@Param("conversationPk") Long conversationPk,
                                     @Param("lastSummarySeq") int lastSummarySeq,
                                     @Param("currentSeq") int currentSeq);
}
