package com.fivexbread.config.security;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param maxConcurrency 앱 1개에서 동시에 도는 BCrypt 계산 상한. 0이면 JVM 이 보는 CPU 수
 * @param maxWait        계산 자리를 기다리는 최대 시간. 넘으면 503 + Retry-After (BoundedPasswordEncoder)
 */
@Validated
@ConfigurationProperties("fivexbread.password-hash")
public record PasswordHashProperties(@PositiveOrZero int maxConcurrency, @NotNull Duration maxWait) {

    @AssertTrue(message = "max-wait 는 0보다 커야 합니다")
    public boolean isMaxWaitPositive() {
        return maxWait == null || maxWait.toMillis() > 0;
    }

    public int permits() {
        return maxConcurrency > 0 ? maxConcurrency : Runtime.getRuntime().availableProcessors();
    }
}
