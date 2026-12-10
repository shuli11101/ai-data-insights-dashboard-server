package com.aidata.insights.mapper.home;

import com.aidata.insights.dto.home.JobQuery;
import com.aidata.insights.entity.JobPosition;
import com.aidata.insights.vo.home.AreaJobCountVO;
import com.aidata.insights.vo.home.ExperienceSalaryVO;
import com.aidata.insights.vo.home.SalaryRangeVO;
import com.aidata.insights.vo.home.SkillTagVO;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 岗位 Mapper
 *
 * <p>查询条件全部在 Service 里用 LambdaQueryWrapper 组装，无需 XML；
 * 聚合统计类 SQL 因 MyBatis-Plus 不支持，写在 {@link Select} 注解上。</p>
 */
@Mapper
public interface JobPositionMapper extends BaseMapper<JobPosition> {

    String JOB_FILTERS = """
            <where>
                <if test="q.jobName != null and q.jobName != ''">
                    AND job_name LIKE CONCAT('%', #{q.jobName}, '%')
                </if>
                <if test="q.keyword != null and q.keyword != ''">
                    AND job_name LIKE CONCAT('%', #{q.keyword}, '%')
                </if>
                <if test="q.city != null and q.city != ''">
                    AND city = #{q.city}
                </if>
                <if test="q.salaryMax != null">
                    AND salary_min &lt;= #{q.salaryMax}
                </if>
                <if test="q.salaryMin != null">
                    AND salary_max &gt;= #{q.salaryMin}
                </if>
                <if test="q.degree != null and q.degree != '' and q.degree != '不限'">
                    AND TRIM(degree) = #{q.degree}
                </if>
                <choose>
                    <when test="q.experienceType == 'graduate'">
                        AND TRIM(experience) IN ('在校/应届', '在校生/应届生', '应届生', '应届')
                    </when>
                    <when test="q.experienceType == 'internship'">
                        AND TRIM(experience) = '实习'
                    </when>
                    <when test="q.experienceMin != null or q.experienceMax != null">
                        AND (
                            TRIM(experience) IN ('经验不限', '无需经验')
                            OR (
                                TRIM(experience) REGEXP '^([0-9]+-[0-9]+年|[0-9]+年(以内|以上|经验)?)$'
                                <if test="q.experienceMax != null">
                                    AND (
                                        TRIM(experience) LIKE '%以内'
                                        OR CAST(REGEXP_SUBSTR(TRIM(experience), '^[0-9]+') AS UNSIGNED)
                                            &lt;= #{q.experienceMax}
                                    )
                                </if>
                                <if test="q.experienceMin != null">
                                    AND (
                                        TRIM(experience) LIKE '%以上'
                                        OR CAST(REGEXP_SUBSTR(TRIM(experience), '[0-9]+(?=年)') AS UNSIGNED)
                                            &gt;= #{q.experienceMin}
                                    )
                                </if>
                            )
                        )
                    </when>
                </choose>
            </where>
            """;

    /**
     * 按平均薪资（salary_min / salary_max 的中值）分箱统计岗位数量
     *
     * <p>区间语义为 [下界, 上界)，40K+ 为 >= 40。</p>
     *
     * <p>v2 有约 289 条岗位未标薪资（salary_min/max 为 NULL），
     * 若不排除会被 ELSE 归入 40K+，因此先过滤再分箱。</p>
     */
    @Select("""
            SELECT CASE
                       WHEN (salary_min + salary_max) / 2 < 10 THEN '0-10K'
                       WHEN (salary_min + salary_max) / 2 < 15 THEN '10-15K'
                       WHEN (salary_min + salary_max) / 2 < 20 THEN '15-20K'
                       WHEN (salary_min + salary_max) / 2 < 25 THEN '20-25K'
                       WHEN (salary_min + salary_max) / 2 < 30 THEN '25-30K'
                       WHEN (salary_min + salary_max) / 2 < 35 THEN '30-35K'
                       WHEN (salary_min + salary_max) / 2 < 40 THEN '35-40K'
                       ELSE '40K+'
                   END AS salary_range,
                   COUNT(*) AS job_count
            FROM job_positions_v2
            WHERE salary_min IS NOT NULL
              AND salary_max IS NOT NULL
            GROUP BY salary_range
            ORDER BY MIN((salary_min + salary_max) / 2)
            """)
    List<SalaryRangeVO> countBySalaryRange();

    /**
     * 技术栈热度 Top 10：展开 skill_tags JSON 数组，按标签（小写、去空格）统计提及岗位数
     *
     * <p>skill_tags 由 JD 抽取，用三层规则剔除噪声：</p>
     * <ol>
     *   <li>学历 / 经验类：含「经验」或以「专业 / 专业背景 / 学历 / 毕业」结尾</li>
     *   <li>长句：超过 12 字，或含分隔符（/ 、 |）且达 8 字（如「业务模式/运营策略优化」）</li>
     *   <li>与岗位名重合的中文标签：如「数据分析」之于「数据分析师」；纯英文技能词（Java / SQL）不受影响</li>
     * </ol>
     */
    @Select("""
            SELECT LOWER(TRIM(t.tag)) AS skill_tag,
                   COUNT(*) AS hot_count
            FROM job_positions_v2 j
            JOIN JSON_TABLE(j.skill_tags, '$[*]' COLUMNS (tag VARCHAR(100) PATH '$')) t
            WHERE t.tag IS NOT NULL
              AND TRIM(t.tag) <> ''
              AND TRIM(t.tag) NOT REGEXP '经验|专业(背景)?$|学历$|毕业'
              AND CHAR_LENGTH(TRIM(t.tag)) <= 12
              AND NOT (CHAR_LENGTH(TRIM(t.tag)) >= 8 AND TRIM(t.tag) REGEXP '[/、|]')
              AND NOT (CHAR_LENGTH(TRIM(t.tag)) >= 3
                       AND TRIM(t.tag) NOT REGEXP '^[A-Za-z0-9 +#&./-]+$'
                       AND LOCATE(LOWER(TRIM(t.tag)), LOWER(COALESCE(j.job_name, ''))) > 0)
            GROUP BY skill_tag
            ORDER BY hot_count DESC, skill_tag
            LIMIT 10
            """)
    List<SkillTagVO> selectHotSkillTags();

    /**
     * 技术栈下拉选项：展开 skill_tags，用与 Top10 相同的三层规则过滤后按热度排序
     *
     * <p>额外排除以数字 / # / 括号开头的片段（如「# 定期或不定期举办…」）。</p>
     */
    @Select("""
            SELECT TRIM(t.tag) AS keyword
            FROM job_positions_v2 j
            JOIN JSON_TABLE(j.skill_tags, '$[*]' COLUMNS (tag VARCHAR(100) PATH '$')) t
            WHERE t.tag IS NOT NULL
              AND TRIM(t.tag) <> ''
              AND TRIM(t.tag) NOT REGEXP '^[0-9#（(]'
              AND TRIM(t.tag) NOT REGEXP '经验|专业(背景)?$|学历$|毕业'
              AND CHAR_LENGTH(TRIM(t.tag)) <= 12
              AND NOT (CHAR_LENGTH(TRIM(t.tag)) >= 8 AND TRIM(t.tag) REGEXP '[/、|]')
              AND NOT (CHAR_LENGTH(TRIM(t.tag)) >= 3
                       AND TRIM(t.tag) NOT REGEXP '^[A-Za-z0-9 +#&./-]+$'
                       AND LOCATE(LOWER(TRIM(t.tag)), LOWER(COALESCE(j.job_name, ''))) > 0)
            GROUP BY keyword
            ORDER BY COUNT(*) DESC, keyword
            LIMIT 100
            """)
    List<String> selectKeywords();

    /**
     * 城市岗位数量：岗位数前 8 的城市 + 其余合并为「其他」
     *
     * <p>「异地招聘」不是真实城市（940 条），统计时剔除。</p>
     */
    @Select("""
            WITH city_count AS (
                SELECT city AS area_name,
                       COUNT(*) AS job_count,
                       ROW_NUMBER() OVER (ORDER BY COUNT(*) DESC, city) AS rn
                FROM job_positions_v2
                WHERE city IS NOT NULL
                  AND TRIM(city) <> ''
                  AND city <> '异地招聘'
                GROUP BY city
            )
            SELECT area_name, job_count
            FROM (
                SELECT area_name, job_count, rn AS sort_key
                FROM city_count
                WHERE rn <= 8
                UNION ALL
                SELECT '其他' AS area_name, SUM(job_count) AS job_count, 9999 AS sort_key
                FROM city_count
                WHERE rn > 8
                HAVING COUNT(*) > 0
            ) u
            ORDER BY sort_key
            """)
    List<AreaJobCountVO> selectCityJobCounts();

    /**
     * 按工作经验分档统计平均薪资
     *
     * <p>分档口径：无需经验（含经验不限/在校应届）、1-3年（1年以内）、3-5年、≥5年（含 5-10年/10年以上）。</p>
     *
     * <p>v2 的经验文本（经验不限 / 在校/应届 / 1年以内 / 1-3年 / 3-5年 / 5-10年 / 10年以上）
     * 与 v1 的「N年经验」写法不同，CASE 里两种口径都容纳，避免换表后分档漏统。</p>
     */
    @Select("""
            SELECT experience,
                   ROUND(AVG(avg_salary)) AS avg_salary
            FROM (
                SELECT CASE
                           WHEN experience IN ('无需经验', '在校生/应届生', '经验不限', '在校/应届') THEN '无需经验'
                           WHEN experience IN ('1年经验', '2年经验', '1年以内', '1-3年') THEN '1-3年'
                           WHEN experience IN ('3-4年经验', '3-5年') THEN '3-5年'
                           ELSE '≥5年'
                       END AS experience,
                       (salary_min + salary_max) / 2 AS avg_salary
                FROM job_positions_v2
                WHERE experience IS NOT NULL
                  AND TRIM(experience) <> ''
            ) t
            GROUP BY experience
            ORDER BY FIELD(experience, '无需经验', '1-3年', '3-5年', '≥5年')
            """)
    List<ExperienceSalaryVO> selectExperienceSalary();

    /**
     * 岗位列表：最近 window 条候选岗位内按技能交集排序，同档内固定种子随机
     *
     * <p>内层用 ORDER BY id DESC LIMIT window 圈定候选池，把排序代价钉死：
     * ORDER BY RAND 无法走索引，必须全排序，数据量增长后会线性变慢（实测 5 千行约 150ms）。
     * 抽样后无论表多大，排序行数都固定为 window。</p>
     *
     * <p>total 由 {@link #countRecommended} 单独统计，仍是筛选后的真实总数。</p>
     *
     * <p>不查 jd 大文本列；json 列需显式指定 JacksonTypeHandler，
     * 自定义 SQL 不会自动套用实体的 autoResultMap。</p>
     */
    @Select("""
            <script>
            SELECT * FROM (
                SELECT id, job_name, company, city, district, salary_min, salary_max, salary_desc,
                       experience, degree, skill_tags, tags_all, publish_date, crawled_at
                FROM job_positions_v2
                """ + JOB_FILTERS + """
                ORDER BY id DESC
                LIMIT #{window}
            ) t
            <choose>
                <when test="skills != null and skills.size() > 0">
                    ORDER BY (SELECT COUNT(*)
                              FROM JSON_TABLE(t.skill_tags, '$[*]' COLUMNS(tag VARCHAR(100) PATH '$')) jt
                              WHERE LOWER(TRIM(jt.tag)) IN
                              <foreach collection="skills" item="skill" open="(" separator="," close=")">#{skill}</foreach>
                             ) DESC, RAND(#{seed})
                </when>
                <otherwise>
                    ORDER BY RAND(#{seed})
                </otherwise>
            </choose>
            </script>
            """)
    @Results(id = "jobPositionListMap", value = {
            @Result(column = "skill_tags", property = "skillTags", typeHandler = JacksonTypeHandler.class),
            @Result(column = "tags_all", property = "tagsAll", typeHandler = JacksonTypeHandler.class)
    })
    Page<JobPosition> selectRecommended(Page<JobPosition> page,
                                        @Param("q") JobQuery q,
                                        @Param("skills") List<String> skills,
                                        @Param("seed") long seed,
                                        @Param("window") int window);

    /**
     * 列表总数：筛选条件与 {@link #selectRecommended} 一致，不含窗口与排序，可走索引
     */
    @Select("""
            <script>
            SELECT COUNT(*) FROM job_positions_v2
            """ + JOB_FILTERS + """
            </script>
            """)
    long countRecommended(@Param("q") JobQuery q);
}
