package com.aidata.insights.service.ai.impl;

import com.aidata.insights.vo.ai.AiJobEvidence;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

// 对 SQL 候选和向量候选使用相同的求职条件判断。
final class JobConditionMatcher {
    private static final Pattern WEEKEND = Pattern.compile(
            "周末双休|双休|周六[、和及]?周?日休息|周六[、和及]?周?天休息|周末休息|星期六[、和及]?(?:星期)?日休息");
    private static final Pattern NEGATIVE = Pattern.compile(
            "(?:非|不是|不属于|并非|无|不含|没有|不提供|不支持|不保证|不能保证|取消|不需要|无需|不要求|不使用|不)\\s*$");
    private static final Pattern SALARY = Pattern.compile(
            "(?:月薪|薪资)?(\\d{1,4})(?:k?[-~至到](\\d{1,4})k|k(以上|以下|起)?)");

    // 将休息制度的常见同义说法统一，其他词保持原意。
    static String normalize(String text) {
        // 先处理否定的双休表述，保留前面的否定词供后续判断。
        return WEEKEND.matcher(text).replaceAll("双休");
    }

    // 薪资查结构化字段，其他条件逐次检查原文中的肯定表述。
    static boolean matches(AiJobEvidence job, String text, String term) {
        // 只识别明确带 K 单位的月薪，避免把经验年限当作工资。
        Matcher salary = SALARY.matcher(term.replace(" ", ""));
        if (salary.matches()) {
            return matchesSalary(job, salary);
        }

        // 跳过“非外包”等否定描述，继续检查后面是否还有真实的外包要求。
        int index = text.indexOf(term);
        while (index >= 0 && !term.isEmpty()) {
            String prefix = text.substring(Math.max(0, index - 12), index);
            if (!NEGATIVE.matcher(prefix).find()) {
                return true;
            }
            index = text.indexOf(term, index + term.length());
        }
        return false;
    }

    // 与首页筛选一致，岗位薪资区间和用户期望区间存在交集即算候选。
    private static boolean matchesSalary(AiJobEvidence job, Matcher salary) {
        // 面议和无效区间无法证明满足条件。
        if (job.salaryMin() == null || job.salaryMax() == null || job.salaryMin() > job.salaryMax()) {
            return false;
        }
        // 双端范围包含边界，反向区间不放行。
        int amount = Integer.parseInt(salary.group(1));
        if (salary.group(2) != null) {
            int upper = Integer.parseInt(salary.group(2));
            return amount <= upper && job.salaryMax() >= amount && job.salaryMin() <= upper;
        }
        // 单端要求只比较对应边界，单个金额判断是否落在岗位范围内。
        String suffix = salary.group(3);
        if ("以下".equals(suffix)) {
            return job.salaryMin() <= amount;
        }
        if (suffix != null) {
            return job.salaryMax() >= amount;
        }
        return job.salaryMin() <= amount && job.salaryMax() >= amount;
    }
}
