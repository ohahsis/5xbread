package com.fivexbread.domain.auth;

import com.fivexbread.common.BusinessException;
import com.fivexbread.common.ErrorCode;
import java.time.Clock;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * IP당 1분 로그인 시도 수 제한 (decisions.md 6장 "로그인 폭주"). 잠금(LoginFailureCounter)은 번호 단위라
 * 매번 다른 번호로 보내는 요청은 막지 못하고, 그 요청마다 BCrypt 를 기다리며 Tomcat 스레드를 잡는다. 그래서 BCrypt 전에 IP로 센다.
 * 키: login:ip:{ip}:{분 번호(epoch 초 / 60)}, TTL: 그 분이 끝날 때까지. SignupRateLimiter 와 같은 고정 창 카운터다.
 * 만료는 앱 시계(Clock)로 계산한 남은 초를 EXPIRE 로 건다. EXPIREAT(절대 시각)은 Redis 의 시계로 판단하므로
 * 앱과 Redis 의 시계가 어긋나면(서버 시계 차이, 테스트의 고정 시계) 키가 바로 지워지거나 창보다 오래 남는다.
 * 앱 3개가 같은 값을 보도록 Redis 에 둔다. 성공·실패·잠김을 가리지 않고 모든 시도를 센다.
 */
@Component
@RequiredArgsConstructor
public class LoginRateLimiter {

    private static final long WINDOW_SECONDS = 60;

    // INCR 과 만료 설정을 한 번에 한다. 따로 보내면 그 사이 앱이 죽었을 때 TTL 없는 키가 남는다
    private static final RedisScript<Long> INCREMENT = RedisScript.of("""
            -- KEYS[1]=login:ip:{ip}:{분}, ARGV[1]=그 분이 끝날 때까지 남은 초(1~60)
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final LoginProperties properties;
    private final Clock clock;

    /** 이번 시도를 센다. 한도를 넘으면 429 + Retry-After(이번 1분이 끝날 때까지 남은 초) */
    public void acquire(String clientIp) {
        int limit = properties.ipLimitPerMinute();
        if (limit == 0) {
            return;
        }
        long now = clock.instant().getEpochSecond();
        long window = now / WINDOW_SECONDS;
        long windowEnd = (window + 1) * WINDOW_SECONDS;
        long secondsLeft = windowEnd - now;     // 1~60
        Long count = redisTemplate.execute(INCREMENT, List.of(key(clientIp, window)), String.valueOf(secondsLeft));
        if (count != null && count > limit) {
            throw BusinessException.withRetryAfter(ErrorCode.TOO_MANY_REQUESTS, secondsLeft);
        }
    }

    static String key(String clientIp, long window) {
        return "login:ip:" + clientIp + ":" + window;
    }
}
