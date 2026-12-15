package com.aidata.insights.mapper.ai;

import com.aidata.insights.entity.AiConversation;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * AI 会话 Mapper
 */
@Mapper
public interface AiConversationMapper extends BaseMapper<AiConversation> {

    // MySQL 的 <=> 能比较两个 NULL。只在旧序号仍匹配时写入，不改变会话排序时间。
    @Update("""
            UPDATE ai_conversation
            SET summary = #{summary}, summary_seq = #{nextSeq}, update_time = update_time
            WHERE id = #{id} AND summary_seq <=> #{expectedSeq}
            """)
    int advanceSummary(@Param("id") Long id, @Param("expectedSeq") Integer expectedSeq,
                       @Param("nextSeq") int nextSeq, @Param("summary") String summary);
}
