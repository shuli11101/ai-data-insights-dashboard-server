package com.aidata.insights.config.properties;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * AI 服务（FastAPI）配置项
 */
@Data
@Validated
@ConfigurationProperties(prefix = "app.ai")
public class AiProperties {

    /**
     * FastAPI 服务地址，仅内网可达
     */
    @NotBlank
    private String baseUrl = "http://127.0.0.1:8000";

    /**
     * 服务间调用令牌，必须与 FastAPI 的 AI_INTERNAL_TOKEN 一致
     */
    @NotBlank
    private String internalToken = "change-me";

    /**
     * 建立连接超时
     */
    private Duration connectTimeout = Duration.ofSeconds(5);

    // 查询改写需要等待模型生成完整的结构化结果。
    private Duration rewriteTimeout = Duration.ofSeconds(30);

    // 每批增量摘要单独计时，不占用向量检索的等待时间。
    private Duration summaryTimeout = Duration.ofSeconds(30);

    // 本地向量检索超时后按原有逻辑返回空结果。
    private Duration vectorTimeout = Duration.ofSeconds(8);

    // 保留旧版单独判断意图接口的等待时间。
    private Duration intentTimeout = Duration.ofSeconds(8);

    /**
     * 流式请求超时，需大于 FastAPI 侧 request-timeout
     */
    private Duration streamTimeout = Duration.ofSeconds(180);

    /** 关键词未命中时是否请求 FastAPI 的 JD 向量检索。 */
    private boolean vectorEnabled;

    /**
     * 每次带给模型的历史消息条数上限
     */
    @Min(1)
    private int maxHistoryMessages = 20;

    // 岗位查询改写保留的历史消息条数，不包括当前问题。
    @Min(0)
    private int rewriteHistoryMessages = 6;

    // 窗口外消息积累到指定条数再更新摘要，设为 1 可恢复逐轮更新。
    @Min(1)
    @Max(10)
    private int summaryMinMessages = 6;

    /**
     * 系统提示词：默认空，由 FastAPI 按 scene 下发；
     * 仅在需要紧急覆盖时配置，非空时 FastAPI 会让位。
     */
    private String systemPrompt = "";
}
