package com.aidata.insights.service.auth.impl;

import com.aidata.insights.common.api.ResultCode;
import com.aidata.insights.common.constant.RedisKeyConstant;
import com.aidata.insights.common.exception.BizException;
import com.aidata.insights.common.redis.RedisService;
import com.aidata.insights.dto.auth.LoginRequest;
import com.aidata.insights.dto.auth.RegisterRequest;
import com.aidata.insights.dto.auth.ResetPasswordRequest;
import com.aidata.insights.entity.AppUser;
import com.aidata.insights.mapper.user.AppUserMapper;
import com.aidata.insights.security.JwtTokenProvider;
import com.aidata.insights.service.auth.IAuthService;
import com.aidata.insights.service.auth.IVerifyCodeService;
import com.aidata.insights.vo.auth.LoginVO;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.jsonwebtoken.JwtException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;

/**
 * 认证服务：登录与注册
 *
 * <p>与既有 Node 服务保持一致的业务规则：
 * 注册需校验短信验证码（一次性，5 分钟内有效）；登录失败不区分「号码不存在」与「密码错误」；
 * 昵称未填时生成 job_ + 6 位随机字母数字。
 * 登录支持密码与短信验证码两种方式，验证码登录未注册手机号自动创建无密码账号。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements IAuthService {

    private static final String NICKNAME_PREFIX = "job_";

    private static final String NICKNAME_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789";

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * 密码登录失败锁定阈值：窗口内累计失败达到该次数后直接拒绝
     */
    private static final int LOGIN_MAX_FAILS = 5;

    /**
     * 密码登录失败计数窗口
     */
    private static final Duration LOGIN_FAIL_WINDOW = Duration.ofMinutes(15);

    /**
     * 验证码登录自动注册账号的密码占位符：不满足 scrypt$salt$hash 格式，
     * ScryptPasswordEncoder.matches 恒为 false，该账号只能继续用验证码登录
     */
    private static final String NO_PASSWORD_PLACEHOLDER = "!";

    private final AppUserMapper appUserMapper;

    private final PasswordEncoder passwordEncoder;

    private final JwtTokenProvider jwtTokenProvider;

    private final IVerifyCodeService verifyCodeService;

    private final RedisService redisService;

    /**
     * 登录：手机号 + 密码，或手机号 + 短信验证码
     *
     * <p>code 有值即走验证码登录（验证码必须先通过 /auth/sms-code 获取），
     * 未注册手机号自动创建账号；否则走密码登录。</p>
     */
    @Override
    public LoginVO login(LoginRequest request) {
        String phone = request.getPhone();
        if (StringUtils.hasText(request.getCode())) {
            return loginByCode(phone, request.getCode());
        }
        if (!StringUtils.hasText(request.getPassword())) {
            throw new BizException(ResultCode.BAD_REQUEST, "请输入密码或验证码");
        }
        return loginByPassword(phone, request.getPassword());
    }

    /**
     * 退出登录：把当前令牌的指纹写入黑名单，TTL 与令牌剩余有效期一致
     */
    @Override
    public void logout(String authorizationHeader) {
        jwtTokenProvider.resolveToken(authorizationHeader).ifPresent(token -> {
            try {
                // 解析令牌获取载荷
                JwtTokenProvider.JwtPayload payload = jwtTokenProvider.parseToken(token);
                long ttlSeconds = Duration.between(Instant.now(), payload.expiresAt()).getSeconds();
                if (ttlSeconds <= 0) {
                    // 已过期，本身就已失效，无需拉黑
                    return;
                }
                // 存指纹而不是明文令牌，避免 Redis 中直接拿到可用凭证
                redisService.set(RedisKeyConstant.tokenBlacklist(jwtTokenProvider.fingerprint(token)),
                        "1", Duration.ofSeconds(ttlSeconds));
                log.info("令牌已加入黑名单: userId={}, ttl={}s", payload.userId(), ttlSeconds);
            } catch (JwtException | IllegalArgumentException e) {
                // 签名错误或格式错误，无需拉黑
                log.debug("退出登录时令牌不可解析，忽略: {}", e.getMessage());
            }
        });
    }

    /**
     * 手机号 + 验证码 + 密码注册，成功后直接签发令牌
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public LoginVO register(RegisterRequest request) {
        // 校验并消费验证码：验证通过立即失效，防止重复使用
        verifyCodeService.verifyAndConsume(request.getPhone(), request.getCode());

        boolean existed = appUserMapper.exists(Wrappers.<AppUser>lambdaQuery()
                .eq(AppUser::getPhone, request.getPhone()));
        if (existed) {
            throw new BizException(ResultCode.PHONE_EXISTS);
        }

        AppUser user = new AppUser();
        user.setPhone(request.getPhone());
        user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
        user.setNickname(StringUtils.hasText(request.getNickname())
                ? request.getNickname().trim()
                : createDefaultNickname());
        user.setAvatar(StringUtils.hasText(request.getAvatar()) ? request.getAvatar().trim() : null);

        try {
            appUserMapper.insert(user);
        } catch (DuplicateKeyException e) {
            // 并发注册时由唯一索引兜底
            throw new BizException(ResultCode.PHONE_EXISTS);
        }

        log.info("用户注册成功: userId={}, phone={}", user.getId(), user.getPhone());
        return issueToken(user);
    }

    /**
     * 手机号 + 验证码重置密码：验证通过后只覆盖 password_hash，并解除密码错误锁定
     */
    @Override
    public void resetPassword(ResetPasswordRequest request) {
        String phone = request.getPhone();
        // 与验证码登录一致：先验码再查库，未持有验证码的人无法借此探测注册状态
        verifyCodeService.verifyAndConsume(phone, request.getCode());

        AppUser user = findByPhone(phone);
        if (user == null) {
            throw new BizException(ResultCode.USER_NOT_FOUND, "该手机号未注册，请先注册");
        }

        // 只更新密码字段，避免整行覆盖并发写入的昵称、头像
        int updated = appUserMapper.update(null, Wrappers.<AppUser>lambdaUpdate()
                .eq(AppUser::getId, user.getId())
                .set(AppUser::getPasswordHash, passwordEncoder.encode(request.getNewPassword())));
        if (updated == 0) {
            throw new BizException(ResultCode.INTERNAL_ERROR, "密码重置失败，请稍后重试");
        }

        // 清空密码错误计数，否则被锁定的账号重置后仍无法用新密码登录
        redisService.delete(RedisKeyConstant.loginFail(phone));

        log.info("用户重置密码成功: userId={}, phone={}", user.getId(), phone);
    }

    private LoginVO issueToken(AppUser user) {
        JwtTokenProvider.TokenInfo tokenInfo = jwtTokenProvider.generateToken(user.getId(), user.getPhone());
        return LoginVO.builder()
                .token(tokenInfo.token())
                .tokenType("Bearer")
                .expiresIn(jwtTokenProvider.getExpireSeconds())
                .build();
    }

    /**
     * 密码登录：窗口内失败次数超限后直接拒绝，防止撞库
     */
    private LoginVO loginByPassword(String phone, String password) {
        String failKey = RedisKeyConstant.loginFail(phone);
        // 已锁定时不再比对哈希，节省 scrypt 计算开销
        // 获取失败次数，如果没有则为 0
        long failures = redisService.get(failKey).map(Long::parseLong).orElse(0L);
        if (failures >= LOGIN_MAX_FAILS) {
            long remaining = Math.max(redisService.getExpire(failKey), 1);
            throw new BizException(ResultCode.LOGIN_LOCKED,
                    "登录失败次数过多，请 " + remaining + " 秒后再试");
        }

        AppUser user = findByPhone(phone);
        // 号码不存在与密码错误返回同一提示，避免暴露哪些号码已注册；
        // 验证码自动注册的账号密码为占位符，matches 恒为 false，此处自然返回同一提示
        if (user == null || !passwordEncoder.matches(password, user.getPasswordHash())) {
            recordLoginFailure(failKey);
            throw new BizException(ResultCode.LOGIN_FAILED);
        }

        redisService.delete(failKey);
        log.info("用户密码登录成功: userId={}, phone={}", user.getId(), user.getPhone());
        return issueToken(user);
    }

    /**
     * 验证码登录：先校验并消费验证码，再查用户，未注册则自动注册
     */
    private LoginVO loginByCode(String phone, String code) {
        // 先验码再查库：未持有验证码的人无法借此探测手机号是否已注册；
        // 验证码一次性消费，错误次数超限作废的逻辑由 IVerifyCodeService 统一处理
        verifyCodeService.verifyAndConsume(phone, code);
        // 身份已确认，清空密码失败计数，避免改用验证码登录后仍被锁
        redisService.delete(RedisKeyConstant.loginFail(phone));

        AppUser user = findByPhone(phone);
        boolean autoRegistered = false;
        if (user == null) {
            user = autoRegister(phone);
            autoRegistered = true;
        }

        log.info("用户验证码登录成功: userId={}, phone={}, autoRegistered={}",
                user.getId(), user.getPhone(), autoRegistered);
        return issueToken(user);
    }

    /**
     * 验证码登录自动注册：不设置密码，默认昵称与注册流程保持一致
     */
    private AppUser autoRegister(String phone) {
        AppUser user = new AppUser();
        user.setPhone(phone);
        user.setPasswordHash(NO_PASSWORD_PLACEHOLDER);
        user.setNickname(createDefaultNickname());
        try {
            appUserMapper.insert(user);
            log.info("验证码登录自动注册: userId={}, phone={}", user.getId(), phone);
            return user;
        } catch (DuplicateKeyException e) {
            // 并发登录同一新号时由 uk_phone 唯一索引兜底，重查已创建的记录
            AppUser existed = findByPhone(phone);
            if (existed == null) {
                throw e;
            }
            return existed;
        }
    }

    /**
     * 记录密码登录失败次数，窗口内首次失败时设置过期时间
     */
    private void recordLoginFailure(String failKey) {
        long failures = redisService.increment(failKey, 1);
        if (failures == 1) {
            redisService.expire(failKey, LOGIN_FAIL_WINDOW);
        }
    }

    private AppUser findByPhone(String phone) {
        return appUserMapper.selectOne(Wrappers.<AppUser>lambdaQuery()
                .eq(AppUser::getPhone, phone)
                .last("LIMIT 1"));
    }

    /**
     * 默认昵称：job_ + 6 位小写字母或数字
     */
    private String createDefaultNickname() {
        StringBuilder suffix = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            suffix.append(NICKNAME_CHARS.charAt(RANDOM.nextInt(NICKNAME_CHARS.length())));
        }
        return NICKNAME_PREFIX + suffix;
    }
}
