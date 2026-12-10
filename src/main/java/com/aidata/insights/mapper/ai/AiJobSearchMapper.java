package com.aidata.insights.mapper.ai;

import com.aidata.insights.vo.ai.AiJobEvidence;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface AiJobSearchMapper {

    @Select("""
            <script>
            SELECT id, job_name, company, city, jd FROM job_positions_v2
            WHERE jd IS NOT NULL AND TRIM(jd) != ''
            <if test="city != null">
                AND city = #{city}
            </if>
            AND
            <foreach collection="terms" item="term" open="(" separator=" OR " close=")">
                (INSTR(LOWER(job_name), #{term}) &gt; 0 OR INSTR(LOWER(jd), #{term}) &gt; 0)
            </foreach>
            ORDER BY
            <foreach collection="terms" item="term" open="(" separator=" + " close=")">
                (CASE WHEN INSTR(LOWER(job_name), #{term}) &gt; 0 THEN 2
                      WHEN INSTR(LOWER(jd), #{term}) &gt; 0 THEN 1
                      ELSE 0 END)
            </foreach>
            DESC, jd_fetched_at DESC, id DESC
            LIMIT 5
            </script>
            """)
    List<AiJobEvidence> search(@Param("city") String city, @Param("terms") List<String> terms);
}
