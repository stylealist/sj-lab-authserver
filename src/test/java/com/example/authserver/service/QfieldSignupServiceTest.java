package com.example.authserver.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** QFieldCloud 가입 양식 읽기 · 오류 번역 · 횟수 제한(2026-12-18). 양식 조각은 실제 응답에서 줄인 것이다. */
class QfieldSignupServiceTest {

    private static final String FORM_WITH_ERRORS = """
            <form method="post" action="/accounts/signup/">
              <input type="hidden" name="csrfmiddlewaretoken" value="abc&amp;123">
              <input type="email" name="email" class="form-control is-invalid" required id="id_email">
              <div class="invalid-feedback">Enter a valid email address.</div>
              <input type="text" name="username" class="form-control is-invalid" required id="id_username">
              <div class="invalid-feedback">A user with that username already exists.</div>
              <input type="password" name="password1" class="form-control is-invalid" required id="id_password1">
              <div class="invalid-feedback">This password is too short. It must contain at least 8 characters.</div>
              <div class="invalid-feedback">This password is too common.</div>
              <ul><li>Your password must contain at least 8 characters.</li></ul>
              <input type="password" name="password2" class="form-control is-invalid" required id="id_password2">
              <div class="invalid-feedback">You must type the same password each time.</div>
            </form>
            """;

    @Test
    void readsHiddenInputs() {
        Map<String, String> fields = QfieldSignupService.hiddenInputs(FORM_WITH_ERRORS);
        assertThat(fields).containsEntry("csrfmiddlewaretoken", "abc&123").hasSize(1);
    }

    @Test
    void mapsErrorsToFieldsInKorean() {
        QfieldSignupService.SignupResult r = QfieldSignupService.parseErrors(FORM_WITH_ERRORS);
        assertThat(r.created()).isFalse();
        assertThat(r.fieldErrors()).containsEntry("email", List.of("이메일 주소 형식이 올바르지 않습니다."));
        assertThat(r.fieldErrors()).containsEntry("username", List.of("이미 쓰고 있는 아이디입니다."));
        assertThat(r.fieldErrors().get("password")).containsExactly(
                "비밀번호는 8자 이상이어야 합니다.", "너무 흔한 비밀번호입니다. 다른 비밀번호를 써 주세요.");
        assertThat(r.fieldErrors()).containsEntry("passwordConfirm", List.of("비밀번호가 서로 다릅니다."));
        assertThat(r.formErrors()).isEmpty();
    }

    @Test
    void keepsUnknownMessagesAsIs() {
        assertThat(QfieldSignupService.translate("Something new happened.")).isEqualTo("Something new happened.");
        assertThat(QfieldSignupService.translate("A user is already registered with this email address."))
                .isEqualTo("이미 가입된 이메일입니다.");
        assertThat(QfieldSignupService.translate("The password is too similar to the username."))
                .isEqualTo("아이디나 이메일과 너무 비슷한 비밀번호입니다.");
    }

    @Test
    void limitsAttemptsAndCreatedAccountsPerIp() {
        AtomicLong now = new AtomicLong(0);
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now.get()); }
        };
        SignupRateLimiter limiter = new SignupRateLimiter(clock);
        for (int i = 0; i < SignupRateLimiter.ATTEMPT_LIMIT; i++) {
            assertThat(limiter.tryAttempt("1.2.3.4")).isTrue();
        }
        assertThat(limiter.tryAttempt("1.2.3.4")).isFalse();
        assertThat(limiter.tryAttempt("5.6.7.8")).isTrue();

        now.addAndGet(SignupRateLimiter.ATTEMPT_WINDOW_MS);
        assertThat(limiter.tryAttempt("1.2.3.4")).isTrue();

        for (int i = 0; i < SignupRateLimiter.CREATED_LIMIT; i++) {
            limiter.recordCreated("9.9.9.9");
        }
        assertThat(limiter.tryAttempt("9.9.9.9")).isFalse();
        now.addAndGet(SignupRateLimiter.CREATED_WINDOW_MS);
        assertThat(limiter.tryAttempt("9.9.9.9")).isTrue();

        // 카카오 계정 하나로는 하루 한 개
        assertThat(limiter.kakaoAllowed("h1")).isTrue();
        limiter.recordKakaoCreated("h1");
        assertThat(limiter.kakaoAllowed("h1")).isFalse();
        assertThat(limiter.kakaoAllowed("h2")).isTrue();
        now.addAndGet(SignupRateLimiter.CREATED_WINDOW_MS);
        assertThat(limiter.kakaoAllowed("h1")).isTrue();
    }
}
