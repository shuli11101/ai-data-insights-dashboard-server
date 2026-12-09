package com.aidata.insights.service.home.impl;

import com.aidata.insights.common.api.ResultCode;
import com.aidata.insights.common.constant.RedisKeyConstant;
import com.aidata.insights.common.exception.BizException;
import com.aidata.insights.common.redis.RedisService;
import com.aidata.insights.dto.home.JobQuery;
import com.aidata.insights.entity.JobIntention;
import com.aidata.insights.entity.JobPosition;
import com.aidata.insights.mapper.home.CityMapper;
import com.aidata.insights.mapper.home.JobPositionMapper;
import com.aidata.insights.mapper.personalInfo.IJobIntentionMapper;
import com.aidata.insights.security.SecurityUtils;
import com.aidata.insights.service.home.IJobPositionService;
import com.aidata.insights.service.user.IFavoriteService;
import com.aidata.insights.vo.home.AreaJobCountVO;
import com.aidata.insights.vo.home.CityOptionVO;
import com.aidata.insights.vo.home.ExperienceSalaryVO;
import com.aidata.insights.vo.home.JobDetailVO;
import com.aidata.insights.vo.home.JobListVO;
import com.aidata.insights.vo.home.JobPositionVO;
import com.aidata.insights.vo.home.SalaryRangeVO;
import com.aidata.insights.vo.home.SkillTagVO;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Slf4j
@Service
@RequiredArgsConstructor
public class JobPositionServiceImpl implements IJobPositionService {

    /**
     * 推荐排序的抽样窗口：只对最近 N 条岗位参与技能排序
     *
     * <p>ORDER BY RAND 无法走索引必须全排序，实测 5 千行约 150ms，
     * 固定窗口可避免数据量增长后列表变慢。</p>
     */
    private static final int RECOMMEND_WINDOW = 5000;

    private final RedisService redisService;

    private final ObjectMapper objectMapper;

    private final JobPositionMapper jobPositionMapper;

    private final CityMapper cityMapper;

    private final IJobIntentionMapper jobIntentionMapper;

    private final IFavoriteService favoriteService;

    // 岗位列表：按当前用户求职意向的技能交集排序，同档内每轮随机
    @Override
    public JobListVO pageJobs(JobQuery query) {
        // 可选登录：未登录、未填意向或意向未填技能时返回空，退化为纯随机
        List<String> skills = loadIntentionSkills();

        // 首屏不传 seed 时由服务端生成，随响应返回给前端翻页复用
        long seed = query.getSeed() != null ? query.getSeed() : ThreadLocalRandom.current().nextLong(1_000_000_000L);

        Page<JobPosition> page = new Page<>(query.getPage(), query.getSize());
        // 关闭自动 count：抽样窗口会截断结果，需单独统计筛选后的总数
        page.setSearchCount(false);
        // 窗口大于总数时以总数为准，避免分页器出现不可达的空白页
        long total = Math.min(jobPositionMapper.countRecommended(query), RECOMMEND_WINDOW);
        page.setTotal(total);

        Page<JobPosition> result = jobPositionMapper.selectRecommended(
                page, query, skills, seed, RECOMMEND_WINDOW);

        return new JobListVO(
                result.getRecords().stream().map(JobPositionVO::from).toList(),
                result.getTotal(),
                seed);
    }

    /**
     * 当前用户求职意向的技能标签，统一小写去重；未登录或未填写返回空列表
     */
    private List<String> loadIntentionSkills() {
        Long userId = SecurityUtils.getUserIdOrNull();
        if (userId == null) {
            return List.of();
        }
        JobIntention intention = jobIntentionMapper.selectById(userId);
        if (intention == null || intention.getSkillTags() == null) {
            return List.of();
        }
        return intention.getSkillTags().stream()
                .filter(StringUtils::hasText)
                .map(tag -> tag.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
    }

    // 根据id查询岗位详情
    @Override
    public JobDetailVO getJobDetail(String id) {
        String key = RedisKeyConstant.jobDetail(id);

        JobDetailVO cached = readCache(key);
        if (cached != null) {
            // 缓存里不含用户态，返回前按当前登录用户补上收藏状态
            cached.setFavorited(favoriteService.isFavorited(cached.getId()));
            return cached;
        }

        JobPosition jobPosition = jobPositionMapper.selectById(id);
        if (jobPosition == null) {
            throw new BizException(ResultCode.NOT_FOUND, "岗位不存在");
        }

        // 转为VO并写入缓存（缓存不含用户收藏状态），返回前再设置 favorited
        JobDetailVO detail = JobDetailVO.from(jobPosition);
        writeCache(key, detail);
        detail.setFavorited(favoriteService.isFavorited(jobPosition.getId()));
        return detail;
    }

    // 按薪资区间统计岗位数量(图)
    @Override
    public List<SalaryRangeVO> salaryRange() {
        return getOrLoad(RedisKeyConstant.HOME_SALARY_RANGE, SalaryRangeVO.class,
                jobPositionMapper::countBySalaryRange);
    }

    // 技术栈热度 Top 10
    @Override
    public List<SkillTagVO> hotSkillTags() {
        return getOrLoad(RedisKeyConstant.HOME_SKILL_TAGS, SkillTagVO.class,
                jobPositionMapper::selectHotSkillTags);
    }

    // 城市岗位数量（前 8 + 其他）
    @Override
    public List<AreaJobCountVO> districtJobCounts() {
        return getOrLoad(RedisKeyConstant.HOME_DISTRICT, AreaJobCountVO.class,
                jobPositionMapper::selectCityJobCounts);
    }

    // 按工作经验分档统计平均薪资
    @Override
    public List<ExperienceSalaryVO> experienceSalary() {
        return getOrLoad(RedisKeyConstant.HOME_EXPERIENCE_SALARY, ExperienceSalaryVO.class,
                jobPositionMapper::selectExperienceSalary);
    }

    // 城市下拉选项
    @Override
    public List<CityOptionVO> cityOptions() {
        return cityMapper.selectCityOptions();
    }

    // 读取缓存，JSON 无法解析时按未命中处理（反序列化失败由 RedisService 统一记日志并返回空）
    private JobDetailVO readCache(String key) {
        return redisService.get(key, JobDetailVO.class).orElse(null);
    }

    // 写入缓存，一次性带过期时间
    private void writeCache(String key, JobDetailVO detail) {
        try {
            redisService.set(key, detail, Duration.ofSeconds(RedisKeyConstant.JOB_DETAIL_PREFIX_TTL));
        } catch (Exception e) {
            log.warn("岗位详情缓存写入失败, 跳过缓存: key={}", key, e);
        }
    }

    // 统计类结果：查缓存 → 命中返回 → 未命中查库 → 回填；Redis 异常时降级直查库
    private <T> List<T> getOrLoad(String key, Class<T> elementType, Supplier<List<T>> loader) {
        JavaType type = objectMapper.getTypeFactory().constructCollectionType(List.class, elementType);

        try {
            Optional<List<T>> cached = redisService.get(key, type);
            if (cached.isPresent()) {
                return cached.get();
            }
        } catch (Exception e) {
            log.warn("首页统计缓存读取失败, 回源查库: key={}", key, e);
        }

        List<T> result = loader.get();
        try {
            redisService.set(key, result, Duration.ofSeconds(RedisKeyConstant.HOME_STAT_TTL));
        } catch (Exception e) {
            log.warn("首页统计缓存写入失败, 跳过缓存: key={}", key, e);
        }
        return result;
    }

    /**
     * 技术栈下拉选项
     */
    @Override
    public List<String> keywords() {
        return jobPositionMapper.selectKeywords();
    }
}
