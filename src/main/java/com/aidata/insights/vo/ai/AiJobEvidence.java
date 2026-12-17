package com.aidata.insights.vo.ai;

import org.apache.ibatis.annotations.AutomapConstructor;

public record AiJobEvidence(long id, String jobName, String company, String city, String jd,
                            Integer salaryMin, Integer salaryMax) {
    // 指定 MyBatis 使用包含薪资的完整构造方法，月薪单位为 K。
    @AutomapConstructor
    public AiJobEvidence {}

    // 兼容没有提供薪资的岗位数据。
    public AiJobEvidence(long id, String jobName, String company, String city, String jd) {
        // 未知薪资保留为空，不按零薪资处理。
        this(id, jobName, company, city, jd, null, null);
    }
}
