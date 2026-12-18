package com.example.authserver.service;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 회원가입 요청 횟수 제한(2026-12-18). 가입은 QFieldCloud 에 계정을 실제로 만드는 일이라
 * 한 곳에서 계정을 마구 찍어 내지 못하게 IP 마다 센다(서버 메모리 — 여러 대면 대마다 따로 센다).
 * <ul>
 *   <li>시도: 10분에 {@value #ATTEMPT_LIMIT}번(오류를 고쳐 가며 다시 누르는 것까지 넉넉히)</li>
 *   <li>만들어진 계정: 하루 {@value #CREATED_LIMIT}개</li>
 *   <li>카카오 계정 하나로 만들 수 있는 계정: 하루 {@value #KAKAO_CREATED_LIMIT}개(카카오 해시로 센다)</li>
 * </ul>
 */
@Component
public class SignupRateLimiter {

    static final int ATTEMPT_LIMIT = 10;
    static final long ATTEMPT_WINDOW_MS = 10 * 60 * 1000L;
    static final int CREATED_LIMIT = 3;
    static final long CREATED_WINDOW_MS = 24 * 60 * 60 * 1000L;
    static final int KAKAO_CREATED_LIMIT = 1;

    private final Map<String, Deque<Long>> attempts = new ConcurrentHashMap<>();
    private final Map<String, Deque<Long>> created = new ConcurrentHashMap<>();
    private final Clock clock;

    public SignupRateLimiter() {
        this(Clock.systemUTC());
    }

    SignupRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /** 이번 시도를 세고, 한도를 넘었으면 false. */
    public boolean tryAttempt(String ip) {
        long now = clock.millis();
        if (count(created, ip, now, CREATED_WINDOW_MS) >= CREATED_LIMIT) {
            return false;
        }
        Deque<Long> q = attempts.computeIfAbsent(ip, k -> new ArrayDeque<>());
        synchronized (q) {
            prune(q, now, ATTEMPT_WINDOW_MS);
            if (q.size() >= ATTEMPT_LIMIT) {
                return false;
            }
            q.addLast(now);
            return true;
        }
    }

    /** 이 카카오 계정으로 오늘 더 만들 수 있는가(세지 않고 보기만). */
    public boolean kakaoAllowed(String kakaoHash) {
        return count(created, "kakao:" + kakaoHash, clock.millis(), CREATED_WINDOW_MS) < KAKAO_CREATED_LIMIT;
    }

    public void recordKakaoCreated(String kakaoHash) {
        recordCreated("kakao:" + kakaoHash);
    }

    public void recordCreated(String ip) {
        Deque<Long> q = created.computeIfAbsent(ip, k -> new ArrayDeque<>());
        synchronized (q) {
            q.addLast(clock.millis());
        }
    }

    private static int count(Map<String, Deque<Long>> map, String ip, long now, long window) {
        Deque<Long> q = map.get(ip);
        if (q == null) {
            return 0;
        }
        synchronized (q) {
            prune(q, now, window);
            return q.size();
        }
    }

    private static void prune(Deque<Long> q, long now, long window) {
        while (!q.isEmpty() && now - q.peekFirst() >= window) {
            q.removeFirst();
        }
    }
}
