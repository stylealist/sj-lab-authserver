package com.example.authserver.controller;

import com.example.authserver.dto.LoginRequest;
import com.example.authserver.dto.LoginResponse;
import com.example.authserver.dto.RecoverRequest;
import com.example.authserver.dto.SignupRequest;
import com.example.authserver.service.AccountRecoveryRateLimiter;
import com.example.authserver.service.AuthException;
import com.example.authserver.service.JwtService;
import com.example.authserver.service.KakaoVerifyService;
import com.example.authserver.service.QfieldAccount;
import com.example.authserver.service.QfieldAccountRecoveryService;
import com.example.authserver.service.QfieldCloudAuthService;
import com.example.authserver.service.QfieldSignupService;
import com.example.authserver.service.SignupRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class AuthController {

    private final QfieldCloudAuthService qfieldCloudAuthService;
    private final JwtService jwtService;
    private final QfieldSignupService qfieldSignupService;
    private final SignupRateLimiter signupRateLimiter;
    private final KakaoVerifyService kakaoVerifyService;
    private final QfieldAccountRecoveryService accountRecoveryService;
    private final AccountRecoveryRateLimiter accountRecoveryRateLimiter;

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

    /**
     * 로그인 화면의 회원가입(2026-12-18). QFieldCloud 가입 양식에 대신 보내 계정을 만들고,
     * 곧바로 로그인까지 해 본다 — 되면 로그인과 같은 응답(200 + 세션 쿠키)이라 화면이 그대로 원래 사이트로 돌아간다.
     * <ul>
     *   <li>400 {@code {message, fields:{email|username|password|passwordConfirm:[..]}}} — 칸마다 까닭(한글)</li>
     *   <li>202 {@code {created:true, message}} — 계정은 만들어졌지만 바로 로그인되지 않았다(메일 확인 등)</li>
     *   <li>400 {@code fields.kakao} — 카카오 확인증이 없거나 만료 · 이미 씀(가입에 카카오 확인이 필요할 때, 2026-12-18)</li>
     *   <li>429 — 같은 IP 에서 너무 자주(10분 10번 · 하루 계정 3개) · 카카오 계정 하나로 하루 1개</li>
     *   <li>503 — 카카오 확인이 필요한데 키가 없다</li>
     *   <li>502 — QFieldCloud 에 닿지 못했거나 양식이 바뀌었다</li>
     * </ul>
     */
    /** 가입 화면이 처음에 묻는다 — 카카오 확인이 필요한지, 할 수 있는지. */
    @GetMapping("/signup/status")
    public Map<String, Object> signupStatus() {
        boolean required = kakaoVerifyService.required();
        boolean ready = kakaoVerifyService.configured();
        return Map.of("kakaoRequired", required, "kakaoReady", ready, "open", !required || ready);
    }

    /** 카카오 동의 화면 주소. {@code state} 는 화면이 만든 무작위 값이다(돌아왔을 때 화면이 맞춰 본다). */
    @GetMapping("/signup/kakao/authorize-url")
    public Map<String, Object> kakaoAuthorizeUrl(@RequestParam(name = "state", defaultValue = "") String state) {
        return Map.of("url", kakaoVerifyService.authorizeUrl(state));
    }

    /**
     * 카카오가 돌려준 코드를 확인하고 15분짜리 가입 확인증을 준다. 같은 IP 의 가입 시도 횟수에 함께 센다.
     * 응답에는 카카오 회원번호를 싣지 않는다(닉네임만 — 화면이 "누구로 확인됐는지" 보여 주는 데 쓴다).
     */
    @PostMapping("/signup/kakao/verify")
    public ResponseEntity<?> kakaoVerify(@RequestBody Map<String, String> body, HttpServletRequest http) {
        if (!signupRateLimiter.tryAttempt(clientIp(http))) {
            return signupError(HttpStatus.TOO_MANY_REQUESTS, "요청이 너무 잦습니다. 잠시 뒤에 다시 시도해 주세요.", Map.of());
        }
        KakaoVerifyService.Verified v = kakaoVerifyService.verify(body == null ? null : body.get("code"));
        if (!signupRateLimiter.kakaoAllowed(v.kakaoHash())) {
            return signupError(HttpStatus.TOO_MANY_REQUESTS, "이 카카오 계정으로는 오늘 이미 가입했습니다. 내일 다시 시도해 주세요.", Map.of());
        }
        return ResponseEntity.ok(Map.of("ticket", v.ticket(), "nickname", v.nickname(), "expiresIn", v.expiresIn()));
    }

    @PostMapping("/signup")
    public ResponseEntity<?> signup(@RequestBody SignupRequest request, HttpServletRequest http) {
        String email = trim(request.email());
        String username = trim(request.username());
        String password = request.password() == null ? "" : request.password();
        String passwordConfirm = request.passwordConfirm() == null ? "" : request.passwordConfirm();

        Map<String, List<String>> fields = new LinkedHashMap<>();
        if (email.isEmpty()) fields.computeIfAbsent("email", k -> new ArrayList<>()).add("이메일을 입력해 주세요.");
        if (username.isEmpty()) fields.computeIfAbsent("username", k -> new ArrayList<>()).add("아이디를 입력해 주세요.");
        if (password.isEmpty()) fields.computeIfAbsent("password", k -> new ArrayList<>()).add("비밀번호를 입력해 주세요.");
        else if (!password.equals(passwordConfirm)) fields.computeIfAbsent("passwordConfirm", k -> new ArrayList<>()).add("비밀번호가 서로 다릅니다.");
        if (!fields.isEmpty()) {
            return signupError(HttpStatus.BAD_REQUEST, "입력한 내용을 확인해 주세요.", fields);
        }
        // 사람 눈에 보이지 않는 칸에 값이 있으면 자동 입력기다 — 이유를 알려 주지 않고 같은 꼴로 거절한다.
        if (request.website() != null && !request.website().isBlank()) {
            return signupError(HttpStatus.BAD_REQUEST, "가입하지 못했습니다.", Map.of());
        }
        // 본인 확인(카카오). 확인증은 가입이 실제로 된 뒤에만 "썼음" 으로 표시한다 — 아이디 중복 같은 오류로
        // 다시 보낼 때마다 카카오를 또 거치게 하지 않으려고.
        String kakaoHash = null;
        if (kakaoVerifyService.required()) {
            if (!kakaoVerifyService.configured()) {
                return signupError(HttpStatus.SERVICE_UNAVAILABLE, "본인 확인(카카오)이 준비되지 않아 지금은 가입을 받을 수 없습니다.", Map.of());
            }
            try {
                kakaoHash = kakaoVerifyService.checkTicket(request.kakaoTicket(), false);
            } catch (AuthException e) {
                return signupError(HttpStatus.BAD_REQUEST, e.getMessage(), Map.of("kakao", List.of(e.getMessage())));
            }
            if (!signupRateLimiter.kakaoAllowed(kakaoHash)) {
                return signupError(HttpStatus.TOO_MANY_REQUESTS, "이 카카오 계정으로는 오늘 이미 가입했습니다. 내일 다시 시도해 주세요.", Map.of());
            }
        }
        String ip = clientIp(http);
        if (!signupRateLimiter.tryAttempt(ip)) {
            return signupError(HttpStatus.TOO_MANY_REQUESTS, "가입 요청이 너무 잦습니다. 잠시 뒤에 다시 시도해 주세요.", Map.of());
        }

        QfieldSignupService.SignupResult result = qfieldSignupService.signUp(email, username, password, passwordConfirm);
        if (!result.created()) {
            String message = result.formErrors().isEmpty() ? "입력한 내용을 확인해 주세요." : String.join(" ", result.formErrors());
            return signupError(HttpStatus.BAD_REQUEST, message, result.fieldErrors());
        }
        signupRateLimiter.recordCreated(ip);
        if (kakaoHash != null) {
            kakaoVerifyService.checkTicket(request.kakaoTicket(), true);
            signupRateLimiter.recordKakaoCreated(kakaoHash);
        }

        try {
            return issueSession(username, password);
        } catch (AuthException e) {
            String message = result.emailConfirmation()
                    ? "가입되었습니다. " + email + " 로 보낸 확인 메일의 링크를 누른 뒤 로그인해 주세요."
                    : "가입되었습니다. 방금 만든 아이디와 비밀번호로 로그인해 주세요.";
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("created", true, "message", message));
        }
    }

    /**
     * 아이디 · 비밀번호 찾기(2026-12-18). 이메일을 QFieldCloud 비밀번호 재설정 양식에 대신 보낸다.
     * 계정이 있어도 없어도 같은 안내를 돌려준다. 있는 이메일인지는 알려 주지 않는다.
     * <ul>
     *   <li>200 {@code {sent:true, message}} — 메일을 보냈거나, 없는 주소라 같은 말로 끝낸 것</li>
     *   <li>400 — 이메일 형식이 아님</li>
     *   <li>429 — 같은 IP 에서 10분에 5번을 넘음</li>
     *   <li>502 — QFieldCloud 에 닿지 못했거나 양식이 바뀌었다</li>
     * </ul>
     */
    @PostMapping("/account/recover")
    public ResponseEntity<Map<String, Object>> recover(@RequestBody(required = false) RecoverRequest request, HttpServletRequest http) {
        if (request != null && request.website() != null && !request.website().isBlank()) {
            return ResponseEntity.ok(sentBody());
        }
        String email = trim(request == null ? null : request.email());
        int at = email.indexOf('@');
        if (at < 1 || at == email.length() - 1 || email.indexOf('@', at + 1) >= 0) {
            throw new AuthException("이메일 주소 형식이 올바르지 않습니다.", HttpStatus.BAD_REQUEST);
        }
        if (!accountRecoveryRateLimiter.tryAcquire(clientIp(http))) {
            throw new AuthException("요청이 너무 잦습니다. 잠시 뒤에 다시 시도해 주세요.", HttpStatus.TOO_MANY_REQUESTS);
        }
        accountRecoveryService.requestReset(email);
        return ResponseEntity.ok(sentBody());
    }

    private static Map<String, Object> sentBody() {
        return Map.of("sent", true, "message", QfieldAccountRecoveryService.SENT_MESSAGE);
    }

    private static ResponseEntity<Map<String, Object>> signupError(HttpStatus status, String message, Map<String, List<String>> fields) {
        return ResponseEntity.status(status).body(Map.of("message", message, "fields", fields));
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    /** 게이트웨이 뒤에 있으므로 X-Forwarded-For 의 첫 값이 실제 접속한 곳이다. */
    private static String clientIp(HttpServletRequest http) {
        String forwarded = http.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return http.getRemoteAddr();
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
