package com.example.authserver.dto;

/**
 * 로그인 화면 회원가입 양식(2026-12-18). 값 확인(빈 칸 · 비밀번호 일치)은 컨트롤러가 칸마다 한글로 돌려주므로
 * 여기에는 검증 어노테이션을 달지 않는다. {@code kakaoTicket} 은 카카오 본인 확인 뒤 받은 15분짜리 확인증이다.
 * {@code website} 는 사람 눈에 보이지 않는 칸이다 — 값이 있으면 자동 입력기다.
 */
public record SignupRequest(
        String email,
        String username,
        String password,
        String passwordConfirm,
        String website,
        String kakaoTicket
) {
}
