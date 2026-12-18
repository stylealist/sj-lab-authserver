package com.example.authserver.dto;

/**
 * 아이디 · 비밀번호 찾기(2026-12-18). 가입할 때 쓴 이메일만 받는다.
 * {@code website} 는 사람 눈에 보이지 않는 칸이다 — 값이 있으면 자동 입력기다.
 */
public record RecoverRequest(String email, String website) {
}
