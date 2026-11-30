package com.fivexbread.domain.auth;

import com.fivexbread.common.BusinessException;
import com.fivexbread.common.ErrorCode;
import com.fivexbread.domain.auth.RefreshTokenStore.RotatedToken;
import com.fivexbread.domain.auth.model.vo.IssuedTokens;
import com.fivexbread.domain.member.MemberService;
import com.fivexbread.domain.member.PasswordRules;
import com.fivexbread.domain.member.WithdrawalService;
import com.fivexbread.domain.member.WithdrawnPhoneHasher;
import com.fivexbread.domain.member.model.Member;
import com.fivexbread.domain.member.model.enums.MemberStatus;
import com.fivexbread.domain.member.model.enums.Role;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 로그인 순서 (13-6 1단계): IP당 시도 수(Redis) → 잠금 확인·시도 횟수 증가(Redis, 원자적) → 회원 조회(DB, 읽기 트랜잭션) → BCrypt 비교
 * → 성공이면 횟수·잠금 삭제(Redis) → Access Token(JWT) + Refresh Token(Redis) 발급.
 * Redis 호출과 BCrypt 는 트랜잭션 밖에서 한다.
 */
@Slf4j
@Component
public class AuthFacade {

    private final LoginRateLimiter loginRateLimiter;
    private final LoginFailureCounter loginFailureCounter;
    private final MemberService memberService;
    private final PasswordEncoder passwordEncoder;
    private final JwtProvider jwtProvider;
    private final JwtProperties jwtProperties;
    private final RefreshTokenStore refreshTokenStore;
    private final WithdrawalService withdrawalService;
    private final WithdrawnPhoneHasher withdrawnPhoneHasher;

    /** 없는 번호일 때 비교할 해시. 같은 인코더(cost 10)로 만들어 실제 비교와 걸리는 시간이 같다 */
    private final String dummyHash;

    public AuthFacade(LoginRateLimiter loginRateLimiter, LoginFailureCounter loginFailureCounter, MemberService memberService,
                      PasswordEncoder passwordEncoder, JwtProvider jwtProvider, JwtProperties jwtProperties,
                      RefreshTokenStore refreshTokenStore, WithdrawalService withdrawalService,
                      WithdrawnPhoneHasher withdrawnPhoneHasher) {
        this.loginRateLimiter = loginRateLimiter;
        this.loginFailureCounter = loginFailureCounter;
        this.memberService = memberService;
        this.passwordEncoder = passwordEncoder;
        this.jwtProvider = jwtProvider;
        this.jwtProperties = jwtProperties;
        this.refreshTokenStore = refreshTokenStore;
        this.withdrawalService = withdrawalService;
        this.withdrawnPhoneHasher = withdrawnPhoneHasher;
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    /**
     * @param clientIp Nginx 가 붙인 X-Forwarded-For 를 Tomcat 이 반영한 값
     * @throws BusinessException IP 한도 초과 429, 불일치 401, 잠김 423, BCrypt 가 바쁨 503
     */
    public IssuedTokens login(String phone, String password, String clientIp) {
        // 번호마다 다른 요청도 막도록 IP 로 먼저 센다. BCrypt 와 실패 횟수보다 앞이라 넘친 요청은 둘 다 건드리지 않는다
        loginRateLimiter.acquire(clientIp);

        // 잠겨 있으면 비밀번호가 맞아도 423. 없는 번호도 세야 잠금 여부로 가입 여부를 알 수 없다
        boolean lastAttempt = loginFailureCounter.acquire(phone);

        Optional<Member> found = memberService.findByPhone(phone);
        // 없는 번호도 BCrypt 비교를 한 번 해서 응답 시간으로 가입 여부를 알 수 없게 한다
        String hash = found.map(Member::getPasswordHash).orElse(dummyHash);
        boolean matches = matchesOrRefund(phone, lastAttempt, password, hash);
        if (found.isEmpty() || !matches) {
            loginFailureCounter.recordFailure(phone, lastAttempt);   // 잠금을 만든 시도면 423
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS);
        }

        loginFailureCounter.recordSuccess(phone);
        Member member = found.get();
        return tokens(member.getId(), member.getRole(), member.isMustChangePassword(),
                refreshTokenStore.issue(member.getId()));
    }

    /**
     * Refresh Token 회전 (13-6 3단계). 꺼내며 지우기와 새 토큰 저장을 Redis 에서 한 번에 한다. 이미 쓴 토큰이면 그 회원의 토큰 전부 폐기 → 401.
     * 토큰은 14일 동안 살아 있어 그 사이 권한·비밀번호 변경 필요 여부·상태가 바뀔 수 있으므로 회원을 DB 에서 다시 읽는다.
     */
    public IssuedTokens reissue(String refreshToken) {
        RotatedToken rotated = refreshTokenStore.rotate(refreshToken);  // 재사용이면 해당 회원의 토큰을 전부 폐기하고 401
        Member member = memberService.findById(rotated.memberId())
                .filter(m -> m.getStatus() == MemberStatus.ACTIVE)
                .orElse(null);
        if (member == null) {
            refreshTokenStore.delete(rotated.refreshToken());
            throw new BusinessException(ErrorCode.UNAUTHENTICATED);
        }
        return tokens(member.getId(), member.getRole(), member.isMustChangePassword(), rotated.refreshToken());
    }

    /** 로그아웃 (13-6 4단계). 이 Refresh Token 만 삭제. 없는 토큰이어도 예외 없이 끝낸다 (컨트롤러가 204) */
    public void logout(String refreshToken) {
        refreshTokenStore.delete(refreshToken);
    }

    /**
     * 비밀번호 변경 (C-10, 13-5 2단계). 순서: 시도 횟수(Redis) → BCrypt 비교 → 새 비밀번호 규칙 → BCrypt 해시
     * → 해시 조건부 UPDATE(DB) → 토큰 전부 폐기(Redis) → 새 쌍 발급.
     * 현재 비밀번호 대입은 로그인과 같은 횟수·잠금으로 막는다. 따로 세면 Access Token 을 가진 사람이 잠금을 우회한다.
     *
     * 쿠키 Path 가 /api/v1/auth 라 이 요청에는 Refresh 쿠키가 오지 않아 "지금 기기"의 토큰을 알 수 없다.
     * 그래서 전부 폐기한 뒤 지금 기기에 새 쌍을 내려 준다. 브라우저는 같은 이름·경로의 쿠키를 덮어써 로그인이 유지되고,
     * 새 Access Token 에는 pcr 표시가 없다 (decisions.md 6장).
     *
     * @throws BusinessException 현재 비밀번호 불일치 422, 잠김 423, 번호 포함·현재와 같음 422
     */
    public IssuedTokens changePassword(long memberId, String currentPassword, String newPassword) {
        Member member = memberService.findById(memberId)
                .filter(m -> m.getStatus() == MemberStatus.ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
        verifyCurrentPassword(member, currentPassword);

        if (PasswordRules.containsPhone(newPassword, member.getPhone())) {
            throw new BusinessException(ErrorCode.PASSWORD_CONTAINS_PHONE);
        }
        if (newPassword.equals(currentPassword)) {     // 현재 비밀번호는 위에서 확인했으니 BCrypt 를 또 돌리지 않는다
            throw new BusinessException(ErrorCode.PASSWORD_SAME_AS_CURRENT);
        }

        String newHash = passwordEncoder.encode(newPassword);
        if (!memberService.changePassword(memberId, member.getPasswordHash(), newHash)) {
            throw new BusinessException(ErrorCode.INVALID_CURRENT_PASSWORD);   // 확인한 비밀번호가 그사이 바뀌었다
        }
        refreshTokenStore.revokeAll(memberId);
        return tokens(memberId, member.getRole(), false, refreshTokenStore.issue(memberId));
    }

    /**
     * 탈퇴 (AU-07, 13-5 5단계). 순서: 회원 확인 → 시도 횟수(Redis) → BCrypt 비교 → 번호 해시 → DB 트랜잭션(잠금·RESERVED 확인·익명화)
     * → 커밋 후 Refresh Token 전부 폐기(Redis).
     * 비밀번호 재확인은 비밀번호 변경과 같은 횟수·잠금을 쓴다. Access Token 을 가진 사람이 대입으로 탈퇴시키지 못하게.
     * 폐기가 실패해도 204 다: 재발급(reissue)이 ACTIVE 회원만 통과시켜 남은 Refresh Token 은 401 이 된다.
     * 남은 Access Token(최대 30분)은 막지 않는다. 예약·이름 수정·비밀번호 변경은 회원 상태를 보고 401 (decisions.md 6장 "AU-07 탈퇴")
     *
     * @throws BusinessException 사장님 403, 비밀번호 불일치 422, 잠김 423, RESERVED 예약 있음 409, 이미 탈퇴 401
     */
    public void withdraw(long memberId, String password) {
        Member member = memberService.findById(memberId)
                .filter(m -> m.getStatus() == MemberStatus.ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHENTICATED));
        if (member.getRole() != Role.CUSTOMER) {
            throw new BusinessException(ErrorCode.FORBIDDEN);       // 사장님 계정이 사라지면 매장 관리가 멈춘다
        }
        verifyCurrentPassword(member, password);
        withdrawalService.withdraw(memberId, member.getPasswordHash(), withdrawnPhoneHasher.hash(member.getPhone()));
        try {
            refreshTokenStore.revokeAll(memberId);
        } catch (RuntimeException e) {
            log.warn("탈퇴 후 Refresh Token 폐기 실패. 재발급은 회원 상태로 막힌다 memberId={}", memberId, e);
        }
    }

    private void verifyCurrentPassword(Member member, String currentPassword) {
        String phone = member.getPhone();
        boolean lastAttempt = loginFailureCounter.acquire(phone);
        if (!matchesOrRefund(phone, lastAttempt, currentPassword, member.getPasswordHash())) {
            loginFailureCounter.recordFailure(phone, lastAttempt);   // 잠금을 만든 시도면 423
            throw new BusinessException(ErrorCode.INVALID_CURRENT_PASSWORD);
        }
        loginFailureCounter.recordSuccess(phone);
    }

    /**
     * BCrypt 비교. 계산 자리를 기다리다 시간이 지나면(503) 비교를 안 했으니 이번 시도는 없던 것으로 되돌린다.
     * 되돌리기가 실패해도(Redis 장애) 손님에게는 원래 503 을 보낸다. 남은 1회는 24시간 정리용 TTL 로 사라진다
     */
    private boolean matchesOrRefund(String phone, boolean lastAttempt, String rawPassword, String hash) {
        try {
            return passwordEncoder.matches(rawPassword, hash);
        } catch (PasswordHashBusyException e) {
            try {
                loginFailureCounter.refund(phone, lastAttempt);
            } catch (RuntimeException refundFailure) {
                log.warn("BCrypt 대기 초과 후 실패 횟수 되돌리기 실패", refundFailure);
            }
            throw e;
        }
    }

    // 로그인·재발급·비밀번호 변경 공통: Access Token(JWT) + 이미 저장한 Refresh Token
    private IssuedTokens tokens(long memberId, Role role, boolean mustChangePassword, String refreshToken) {
        String accessToken = jwtProvider.issue(memberId, role, mustChangePassword);
        return new IssuedTokens(accessToken, jwtProperties.accessTokenTtl().toSeconds(),
                mustChangePassword, refreshToken, jwtProperties.refreshTokenTtl());
    }
}
