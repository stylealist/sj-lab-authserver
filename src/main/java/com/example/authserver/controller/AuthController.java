package com.example.authserver.controller;

import com.example.authserver.dto.LoginRequest;
import com.example.authserver.dto.LoginResponse;
import com.example.authserver.service.AuthException;
import com.example.authserver.service.JwtService;
import com.example.authserver.service.QfieldAccount;
import com.example.authserver.service.QfieldCloudAuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequiredArgsConstructor
public class AuthController {

    private final QfieldCloudAuthService qfieldCloudAuthService;
    private final JwtService jwtService;

    @Value("${auth.cookie.name:sj_session}")
    private String cookieName;

    /**
     * 로컬 http 개발 환경에서는 Secure 쿠키가 저장되지 않으므로 local 프로파일에서만 false로 둔다.
     * 그 밖의 환경(운영 등)은 반드시 true여야 한다.
     */
    @Value("${auth.cookie.secure:true}")
    private boolean cookieSecure;

    /** 체험용 계정. 비밀번호가 페이지·저장소에 노출되지 않도록 환경변수(Secret)로만 주입한다. */
    @Value("${auth.demo.username:}")
    private String demoUsername;

    @Value("${auth.demo.password:}")
    private String demoPassword;

    /** QFieldCloud 계정(아이디/비밀번호)으로 로그인해 sj-lab 서비스용 JWT를 발급받는다. */
    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        return issueSession(request.username(), request.password());
    }

    /** 로그인 페이지의 "체험용 계정으로 로그인" 버튼. 설정되지 않았으면 503(일반 로그인은 영향 없음). */
    @PostMapping("/login/demo")
    public ResponseEntity<LoginResponse> demoLogin() {
        if (demoUsername.isBlank() || demoPassword.isBlank()) {
            throw AuthException.demoNotConfigured();
        }
        return issueSession(demoUsername, demoPassword);
    }

    private ResponseEntity<LoginResponse> issueSession(String rawUsername, String password) {
        QfieldAccount account = qfieldCloudAuthService.verifyCredentials(rawUsername, password);
        String username = account.username();
        String token = jwtService.issueToken(username, account.organizationAdmin());
        LoginResponse body = new LoginResponse(token, jwtService.expirationSeconds(), username);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, sessionCookie(token, jwtService.expirationSeconds()).toString())
                .body(body);
    }

    /**
     * 발급한 토큰이 아직 유효한지 확인한다(다른 서비스가 검증을 위임할 때 쓴다).
     * {@code qfc_org_admin} 은 로그인할 때 QFieldCloud 조직에서 admin 역할이었는지다 — 관리자 페이지가 읽는다.
     */
    @GetMapping("/me")
    public Map<String, Object> me(@RequestHeader("Authorization") String authorizationHeader) {
        String token = authorizationHeader.startsWith("Bearer ")
                ? authorizationHeader.substring(7)
                : authorizationHeader;
        JwtService.TokenClaims claims = jwtService.parseToken(token);
        return Map.of(
                "username", claims.username(),
                JwtService.ORG_ADMIN_CLAIM, claims.organizationAdmin());
    }

    /**
     * SSO 로그인 페이지({@code /login.html})가 쓴다. 이 서버(로그인 페이지) 자신의 오리진에 이미
     * 유효한 세션 쿠키가 있으면, 로그인 폼을 다시 보여주지 않고 새 토큰을 조용히 발급해 준다.
     * 세션 쿠키가 없거나 만료됐으면 401 — 이때는 로그인 폼을 보여줘야 한다.
     */
    @GetMapping("/session")
    public LoginResponse session(@CookieValue(name = "${auth.cookie.name:sj_session}", required = false) String sessionToken) {
        if (sessionToken == null || sessionToken.isBlank()) {
            throw AuthException.invalidToken();
        }
        // 세션 쿠키에는 QFieldCloud 토큰이 없어 역할을 다시 물을 수 없다 — 로그인 때 확인한 값을 이어받는다.
        // 그래서 QFieldCloud 에서 역할을 바꾸면 다음 로그인(세션 쿠키 수명 안, 최대 12시간)부터 반영된다.
        JwtService.TokenClaims claims = jwtService.parseToken(sessionToken);
        String token = jwtService.issueToken(claims.username(), claims.organizationAdmin());
        return new LoginResponse(token, jwtService.expirationSeconds(), claims.username());
    }

    /** 이 서버(로그인 페이지) 자신의 세션 쿠키만 지운다 — 각 사이트에 이미 내려준 토큰은 자연 만료될 때까지 유효하다. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout() {
        ResponseCookie cleared = ResponseCookie.from(cookieName, "")
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path("/")
                .maxAge(0)
                .build();
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, cleared.toString())
                .build();
    }

    private ResponseCookie sessionCookie(String token, long maxAgeSeconds) {
        return ResponseCookie.from(cookieName, token)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path("/")
                .maxAge(maxAgeSeconds)
                .build();
    }

    @ExceptionHandler(AuthException.class)
    public ResponseEntity<Map<String, String>> handleAuthException(AuthException e) {
        return ResponseEntity.status(e.status()).body(Map.of("message", e.getMessage()));
    }
}
