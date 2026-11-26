package com.aidata.insights.dto.auth;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 重置密码请求（手机号 + 验证码 + 新密码）
 *
 * <p>验证码通过 POST /api/auth/sms-code 获取，与注册、登录共用同一个验证码：
 * 5 分钟内有效、只能使用一次、错误次数超限作废。</p>
 */
@Data
@Schema(description = "重置密码请求")
public class ResetPasswordRequest {

    @Schema(description = "手机号", example = "13800138000", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "请输入手机号")
    @Pattern(regexp = "^1[3-9]\\d{9}$", message = "手机号格式错误")
    private String phone;

    @Schema(description = "短信验证码，通过 /auth/sms-code 获取", example = "123456",
            requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "请输入验证码")
    @Pattern(regexp = "^\\d{6}$", message = "验证码格式错误")
    private String code;

    @Schema(description = "新密码：8-32 位，不能有空格，且同时包含字母和数字", example = "abc12345",
            requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "请输入新密码")
    @Pattern(regexp = "^(?=.*[A-Za-z])(?=.*\\d)\\S{8,32}$", message = "密码需为 8-32 位，且同时包含字母和数字")
    private String newPassword;

    @Schema(description = "确认新密码，需与 newPassword 一致", example = "abc12345",
            requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "请再次输入新密码")
    private String confirmPassword;

    /**
     * 两次输入必须一致；任一方为空时交给 @NotBlank 报错，避免重复提示
     */
    @JsonIgnore
    @AssertTrue(message = "两次输入的密码不一致")
    public boolean isPasswordConfirmed() {
        if (newPassword == null || confirmPassword == null) {
            return true;
        }
        return newPassword.equals(confirmPassword);
    }
}