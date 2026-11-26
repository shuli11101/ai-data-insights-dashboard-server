package com.aidata.insights.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 登录请求（手机号 + 密码 或 手机号 + 验证码）
 *
 * <p>password 与 code 二选一：传 code 走短信验证码登录（未注册手机号自动注册），
 * 只传 password 走密码登录。两者都为空时由服务层返回参数错误。</p>
 */
@Data
@Schema(description = "登录请求（密码与验证码二选一）")
public class LoginRequest {

    @Schema(description = "手机号", example = "13800138000", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "请输入手机号")
    @Pattern(regexp = "^1[3-9]\\d{9}$", message = "手机号格式错误")
    private String phone;

    @Schema(description = "密码，与 code 二选一", example = "abc12345")
    private String password;

    @Schema(description = "短信验证码，与 password 二选一，通过 /auth/sms-code 获取", example = "123456")
    @Pattern(regexp = "^\\d{6}$", message = "验证码格式错误")
    private String code;
}
