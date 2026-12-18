package com.example.authserver.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/** 비밀번호 재설정 양식의 완료 · 형식 오류 · 횟수 제한(2026-12-18). */
class QfieldAccountRecoveryServiceTest {

    @Test
    void doneRedirectIsAccepted() {
        assertThat(QfieldAccountRecoveryService.accepted(302, "/accounts/password/reset/done/")).isTrue();
        assertThat(QfieldAccountRecoveryService.accepted(200, "/accounts/password/reset/done/")).isFalse();
        assertThat(QfieldAccountRecoveryService.accepted(302, "/accounts/login/")).isFalse();
    }

    @Test
    void readsInvalidEmailInKorean() {
        String html = """
                <input type="email" name="email" id="id_email">
                <div class="invalid-feedback">Enter a valid email address.</div>
                """;
        assertThat(QfieldAccountRecoveryService.emailError(html)).isEqualTo("이메일 주소 형식이 올바르지 않습니다.");
        assertThat(QfieldAccountRecoveryService.emailError("<form></form>")).isNull();
    }

    @Test
    void limitsFiveAttemptsInTenMinutes() {
        AtomicClock clock = new AtomicClock(Instant.parse("2026-12-18T00:00:00Z"));
        AccountRecoveryRateLimiter limiter = new AccountRecoveryRateLimiter(clock);
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire("1.2.3.4")).isTrue();
        }
        assertThat(limiter.tryAcquire("1.2.3.4")).isFalse();
        assertThat(limiter.tryAcquire("5.6.7.8")).isTrue();
        clock.plusMinutes(10);
        assertThat(limiter.tryAcquire("1.2.3.4")).isTrue();
    }

    private static final class AtomicClock extends Clock {
        private Instant now;

        AtomicClock(Instant now) {
            this.now = now;
        }

        void plusMinutes(long minutes) {
            now = now.plusSeconds(minutes * 60);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
