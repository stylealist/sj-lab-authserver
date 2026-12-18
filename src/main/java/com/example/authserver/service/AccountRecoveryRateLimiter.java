package com.example.authserver.service;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 아이디 · 비밀번호 찾기 횟수(2026-12-18). 메일을 보내는 일이라
 * 한 곳에서 같은 주소로 메일을 마구 보내지 못하게 IP 마다 센다(서버 메모리).
 * 10분에 {@value #LIMIT}번.
 */
@Component
public class AccountRecoveryRateLimiter {

    static final int LIMIT = 5;
    static final long WINDOW_MS = 10 * 60 * 1000L;

    private final Map<String, Deque<Long>> attempts = new ConcurrentHashMap<>();
    private final Clock clock;

    public AccountRecoveryRateLimiter() {
        this(Clock.systemUTC());
    }

    AccountRecoveryRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /** 이번 요청을 세고, 한도를 넘었으면 false. */
    public boolean tryAcquire(String ip) {
        long now = clock.millis();
        Deque<Long> q = attempts.computeIfAbsent(ip == null ? "" : ip, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() >= WINDOW_MS) {
                q.removeFirst();
            }
            if (q.size() >= LIMIT) {
                return false;
            }
            q.addLast(now);
            return true;
        }
    }
}
