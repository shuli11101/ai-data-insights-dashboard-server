package com.aidata.insights.mapper.ai;

import com.aidata.insights.vo.ai.AiJobEvidence;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface AiJobSearchMapper {

    // 保留普通检索的五条上限，推荐场景另行指定候选数量。
    default List<AiJobEvidence> search(String city, List<String> terms, boolean requireAllInJd, List<Long> candidateIds) {
        // 沿用原来的 SQL 和排序规则。
        return searchCandidates(city, terms, requireAllInJd, candidateIds, 5);
    }

    // 使用绑定参数控制每个城市的候选数量。
    @Select("""
            <script>
            SELECT id, job_name, company, city, jd, salary_min, salary_max FROM job_positions_v2
            WHERE jd IS NOT NULL AND TRIM(jd) != ''
            <if test="city != null">
                AND city = #{city}
            </if>
            <if test="candidateIds != null">
                <choose>
                    <when test="candidateIds.isEmpty()">AND 1 = 0</when>
                    <otherwise>
                        AND id IN
                        <foreach collection="candidateIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                    </otherwise>
                </choose>
            </if>
            AND
            <choose>
                <when test="requireAllInJd">
                    <foreach collection="terms" item="term" open="(" separator=" AND " close=")">
                        INSTR(LOWER(jd), #{term}) &gt; 0
                    </foreach>
                </when>
                <when test="candidateIds != null">
                    <foreach collection="terms" item="term" open="(" separator=" OR " close=")">
                        INSTR(LOWER(jd), #{term}) &gt; 0
                    </foreach>
                </when>
                <otherwise>
                    <foreach collection="terms" item="term" open="(" separator=" OR " close=")">
                        (INSTR(LOWER(job_name), #{term}) &gt; 0 OR INSTR(LOWER(jd), #{term}) &gt; 0)
                    </foreach>
                </otherwise>
            </choose>
            ORDER BY
            <foreach collection="terms" item="term" open="(" separator=" + " close=")">
                (CASE WHEN INSTR(LOWER(job_name), #{term}) &gt; 0 THEN 2
                      WHEN INSTR(LOWER(jd), #{term}) &gt; 0 THEN 1
                      ELSE 0 END)
            </foreach>
            DESC, jd_fetched_at DESC, id DESC
            LIMIT #{limit}
            </script>
            """)
    List<AiJobEvidence> searchCandidates(@Param("city") String city, @Param("terms") List<String> terms,
                              @Param("requireAllInJd") boolean requireAllInJd,
                              @Param("candidateIds") List<Long> candidateIds, @Param("limit") int limit);

    /** 同一份 JD 必须命中每一组，每组只需命中一个词。没有有效条件时不返回岗位。 */
    @Select("""
            <script>
            SELECT id, job_name, company, city, jd, salary_min, salary_max FROM job_positions_v2
            WHERE NULLIF(TRIM(jd), '') IS NOT NULL
            <if test="city != null">AND city = #{city}</if>
            <if test="candidateIds != null">
                <choose>
                    <when test="candidateIds.isEmpty()">AND 1 = 0</when>
                    <otherwise>
                        AND id IN
                        <foreach collection="candidateIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                    </otherwise>
                </choose>
            </if>
            <choose>
                <when test="keywordGroups == null or keywordGroups.isEmpty()">AND 1 = 0</when>
                <otherwise>
                    <foreach collection="keywordGroups" item="group">
                        AND
                        <choose>
                            <when test="group == null or group.isEmpty()">1 = 0</when>
                            <otherwise>
                                <foreach collection="group" item="term" open="(" separator=" OR " close=")">
                                    INSTR(LOWER(jd), LOWER(NULLIF(TRIM(#{term}), ''))) &gt; 0
                                </foreach>
                            </otherwise>
                        </choose>
                    </foreach>
                </otherwise>
            </choose>
            ORDER BY jd_fetched_at DESC, id DESC
            LIMIT #{limit}
            </script>
            """)
    List<AiJobEvidence> searchGroupCandidates(@Param("city") String city,
                                             @Param("keywordGroups") List<List<String>> keywordGroups,
                                             @Param("candidateIds") List<Long> candidateIds, @Param("limit") int limit);

    // 没有额外筛选条件时保持原来的五条分组查询上限。
    default List<AiJobEvidence> searchByKeywordGroups(String city, List<List<String>> groups, List<Long> ids) {
        // 与普通关键词检索的默认上限一致。
        return searchGroupCandidates(city, groups, ids, 5);
    }

    /** 在输出向量命中前，以 MySQL 当前正文和城市为准校验岗位。 */
    @Select("""
            <script>
            SELECT id, job_name, company, city, jd, salary_min, salary_max FROM job_positions_v2
            WHERE NULLIF(TRIM(jd), '') IS NOT NULL AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            <if test="city != null">AND city = #{city}</if>
            </script>
            """)
    List<AiJobEvidence> findCurrentEvidence(@Param("ids") List<Long> ids, @Param("city") String city);
}
