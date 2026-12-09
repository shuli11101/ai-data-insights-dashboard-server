package com.aidata.insights.service.auth.support;

import com.aidata.insights.common.api.ResultCode;
import com.aidata.insights.common.exception.BizException;

import java.util.Map;

/**
 * 阿里云短信错误码转用户可读提示
 *
 * <p>只把"用户自己能解决"的错误码透出（发送频率、号码格式）；
 * 额度不足、签名/模板未审核、AK 无权限等运营问题统一返回通用文案，
 * 细节留在日志里，避免把内部配置暴露给终端用户。</p>
 */
public final class SmsErrorMapper {

    /** 错误码 -> 对应的业务状态码与提示 */
    private record Mapping(ResultCode code, String message) {
    }

    private static final Map<String, Mapping> USER_FIXABLE = Map.of(
            "biz.FREQUENCY",
            new Mapping(ResultCode.SMS_SEND_TOO_FREQUENT, "该手机号发送验证码过于频繁，请稍后再试"),
            "isv.BUSINESS_LIMIT_CONTROL",
            new Mapping(ResultCode.SMS_SEND_TOO_FREQUENT, "该手机号发送次数已达上限，请稍后再试"),
            "isv.MOBILE_NUMBER_ILLEGAL",
            new Mapping(ResultCode.BAD_REQUEST, "手机号格式不正确"));

    private SmsErrorMapper() {
    }

    /**
     * 把阿里云错误码转成业务异常；未知错误码按通用失败处理
     */
    public static BizException toException(String aliyunCode) {
        Mapping mapped = aliyunCode == null ? null : USER_FIXABLE.get(aliyunCode);
        if (mapped == null) {
            return new BizException(ResultCode.INTERNAL_ERROR, "验证码发送失败，请稍后重试");
        }
        return new BizException(mapped.code(), mapped.message());
    }
}
