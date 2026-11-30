package com.fivexbread.domain.auth;

import com.fivexbread.common.BusinessException;
import com.fivexbread.common.ErrorCode;
import java.util.Map;
import org.springframework.http.HttpHeaders;

/**
 * BCrypt 계산 자리를 정해진 시간 안에 얻지 못했다(BoundedPasswordEncoder). 503 + Retry-After.
 * 비밀번호를 비교하지 않았으므로 이번 시도로 올린 로그인 실패 횟수는 되돌린다(AuthFacade)
 */
public class PasswordHashBusyException extends BusinessException {

    public PasswordHashBusyException(long retryAfterSeconds) {
        super(ErrorCode.SERVICE_UNAVAILABLE, null, Map.of(), retryAfter(retryAfterSeconds));
    }

    private static HttpHeaders retryAfter(long seconds) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1, seconds)));
        return headers;
    }
}
