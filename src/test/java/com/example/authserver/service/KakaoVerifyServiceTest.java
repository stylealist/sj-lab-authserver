package com.example.authserver.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 카카오 가입 확인증(2026-12-18) — 카카오에 묻지 않고 확인증 규칙만 본다. */
class KakaoVerifyServiceTest {

    private static final String SECRET = "test-only-secret-for-kakao-ticket-32bytes-min!!";

    private KakaoVerifyService service(String key) {
        return new KakaoVerifyService(key, "", "http://localhost:8100/auth/login.html", true, SECRET);
    }

    @Test
    void ticketWorksOnceAfterConsumed() {
        KakaoVerifyService s = service("k");
        String hash = s.kakaoHash(12345L);
        String ticket = s.issueTicket(hash);

        assertThat(s.checkTicket(ticket, false)).isEqualTo(hash);
        assertThat(s.checkTicket(ticket, false)).isEqualTo(hash); // 오류로 다시 보내도 된다
        s.checkTicket(ticket, true);
        assertThatThrownBy(() -> s.checkTicket(ticket, false)).isInstanceOf(AuthException.class);
    }

    @Test
    void rejectsMissingForgedAndLoginTokens() {
        KakaoVerifyService s = service("k");
        assertThatThrownBy(() -> s.checkTicket("", false)).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> s.checkTicket("abc.def.ghi", false)).isInstanceOf(AuthException.class);
        // 로그인 출입증(다른 키)은 확인증으로 받지 않는다
        String other = service("k").issueTicket("x");
        KakaoVerifyService differentSecret = new KakaoVerifyService("k", "", "u", true,
                "another-test-secret-for-kakao-ticket-32bytes!!");
        assertThatThrownBy(() -> differentSecret.checkTicket(other, false)).isInstanceOf(AuthException.class);
    }

    @Test
    void hashHidesKakaoIdAndIsStable() {
        KakaoVerifyService s = service("k");
        assertThat(s.kakaoHash(12345L)).isEqualTo(s.kakaoHash(12345L))
                .doesNotContain("12345").hasSize(32);
        assertThat(s.kakaoHash(12345L)).isNotEqualTo(s.kakaoHash(12346L));
    }

    @Test
    void notConfiguredWithoutKey() {
        KakaoVerifyService s = service("");
        assertThat(s.configured()).isFalse();
        assertThatThrownBy(() -> s.authorizeUrl("st")).isInstanceOf(AuthException.class);
        assertThat(service("k").authorizeUrl("st")).contains("redirect_uri=http%3A%2F%2Flocalhost%3A8100%2Fauth%2Flogin.html")
                .contains("state=st");
    }
}
