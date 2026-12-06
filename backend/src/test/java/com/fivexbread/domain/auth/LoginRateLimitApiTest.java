package com.fivexbread.domain.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fivexbread.support.IntegrationTestSupport;
import com.fivexbread.support.MutableClock;
import com.fivexbread.support.MutableClockConfig;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** IP당 1분 로그인 시도 수 제한 (LoginRateLimiter, decisions.md 6장 "로그인 폭주") */
@Import(MutableClockConfig.class)
@TestPropertySource(properties = "fivexbread.login.ip-limit-per-minute=30")
class LoginRateLimitApiTest extends IntegrationTestSupport {

    private static final String URL = "/api/v1/auth/tokens";
    private static final String IP = "203.0.113.7";
    private static final String OTHER_IP = "203.0.113.8";

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    StringRedisTemplate redisTemplate;

    @Autowired
    MutableClock clock;

    @MockitoSpyBean
    PasswordEncoder passwordEncoder;

    @BeforeEach
    void setUp() {
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
        clock.set(LocalDateTime.of(2026, 12, 1, 9, 0, 15));     // 분 경계에서 창이 바뀌지 않게 시각을 고정
        clearInvocations(passwordEncoder);
    }

    @AfterEach
    void tearDown() {
        clock.reset();
    }

    @Test
    void 같은_IP에서_다른_번호로_31번째_요청은_429이고_BCrypt를_부르지_않는다() {
        for (int i = 1; i <= 30; i++) {
            assertThat(login(phone(i), IP).getStatusCode()).as("%d번째", i).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        verify(passwordEncoder, times(30)).matches(anyString(), anyString());
        clearInvocations(passwordEncoder);

        ResponseEntity<JsonNode> response = login(phone(31), IP);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(response.getBody().get("code").asText()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("45");   // 09:00:15 → 09:01:00
        verify(passwordEncoder, never()).matches(anyString(), anyString());
        assertThat(redisTemplate.hasKey("login:fail:" + phone(31))).isFalse();        // 번호 실패 횟수도 세지 않는다
    }

    @Test
    void 만료는_앱_시계로_계산한_남은_초로_걸려_Redis_시계와_무관하다() {
        // setUp 의 고정 시각(2026-12-01 09:00:15)은 Redis 의 실제 시계와 다르다. 절대 시각(EXPIREAT)으로 걸면
        // 그 시각이 이미 지난 Redis 에서는 키가 바로 지워져 제한이 걸리지 않는다
        login(phone(1), IP);

        long window = clock.instant().getEpochSecond() / 60;
        Long ttl = redisTemplate.getExpire(LoginRateLimiter.key(IP, window));
        assertThat(ttl).isBetween(44L, 45L);     // 09:00:15 → 09:01:00
    }

    @Test
    void 다른_IP와_다음_1분은_따로_센다() {
        for (int i = 1; i <= 30; i++) {
            login(phone(i), IP);
        }
        assertThat(login(phone(31), IP).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        assertThat(login(phone(31), OTHER_IP).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        clock.set(LocalDateTime.of(2026, 12, 1, 9, 1, 0));
        assertThat(login(phone(31), IP).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private static String phone(int i) {
        return "0109000%04d".formatted(i);
    }

    // Nginx 처럼 X-Forwarded-For 를 붙인다. 앱은 forward-headers-strategy: native 로 이 값을 출발지 IP로 본다
    private ResponseEntity<JsonNode> login(String phone, String ip) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Forwarded-For", ip);
        return restTemplate.postForEntity(URL, new HttpEntity<>(Map.of("phone", phone, "password", "wrong-pass-1"), headers),
                JsonNode.class);
    }
}
