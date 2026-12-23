package com.example.authserver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import com.example.authserver.integration.IntegrationMeter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 회원가입 본인 확인 — 카카오(2026-12-18 사용자 요청: "1. 휴대폰인증 2. 카카오 인증 3. 이메일인증" 중 가능한 높은 순위).
 * 휴대폰 인증은 문자 발송 서비스(유료 · 발신번호 등록) 키가 없어 지금은 할 수 없어 카카오로 했다.
 *
 * <p>흐름: 로그인 화면이 카카오 동의 화면을 연다 → 카카오가 로그인 화면으로 {@code code} 를 들고 돌아온다 →
 * {@link #verify(String)} 가 그 코드로 토큰을 받고 {@code /v2/user/me} 로 카카오 회원번호를 확인한다 →
 * 15분짜리 <b>가입 확인증</b>을 준다. 가입({@code POST /signup})은 이 확인증이 있어야 받는다.
 *
 * <ul>
 *   <li>카카오 회원번호는 <b>어디에도 그대로 남기지 않는다</b> — 확인증에는 서명 키로 만든 해시만 담는다(확인증은 화면이 읽을 수 있다).</li>
 *   <li>확인증은 로그인 출입증과 <b>다른 키</b>로 서명한다. 같은 키면 확인증을 출입증처럼 {@code /auth/me} 에 내밀 수 있다.</li>
 *   <li>카카오 토큰은 회원번호를 한 번 묻는 데만 쓰고 버린다(저장하지 않는다).</li>
 *   <li>키({@code KAKAO_REST_API_KEY})는 임장 노트 알림과 같은 카카오 앱 것이다. 그 앱의 Redirect URI 에
 *       로그인 화면 주소가 등록돼 있어야 한다(없으면 카카오가 KOE006 화면을 띄운다).</li>
 * </ul>
 */
@Service
@Slf4j
public class KakaoVerifyService {

    static final long TICKET_SECONDS = 15 * 60;
    private static final String TICKET_PURPOSE = "signup-kakao";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    /** 한 번 쓴 확인증(서버 메모리). 확인증마다 가입은 한 번이다. */
    private final Map<String, Long> usedTickets = new ConcurrentHashMap<>();

    /** 관리자 페이지 "외부 연동" 탭의 이름 · 기록기(2026-12-23). 시험에서 직접 만들면 빈 기록기다. */
    public static final String METER_ID = "kakao-login";
    private IntegrationMeter meter = IntegrationMeter.detached();

    private final String restApiKey;
    private final String clientSecret;
    private final String redirectUri;
    private final boolean required;
    private final SecretKey ticketKey;
    private final byte[] hashKey;

    public KakaoVerifyService(
            @Value("${auth.kakao.rest-api-key:}") String restApiKey,
            @Value("${auth.kakao.client-secret:}") String clientSecret,
            @Value("${auth.kakao.redirect-uri:https://api.sj-lab.co.kr/auth/login.html}") String redirectUri,
            @Value("${auth.signup.require-kakao:true}") boolean required,
            @Value("${auth.jwt.secret}") String jwtSecret) {
        this.restApiKey = restApiKey == null ? "" : restApiKey.trim();
        this.clientSecret = clientSecret == null ? "" : clientSecret.trim();
        this.redirectUri = redirectUri;
        this.required = required;
        // 로그인 출입증과 다른 키 — 같은 비밀값에서 용도를 붙여 따로 만든다.
        this.ticketKey = Keys.hmacShaKeyFor(sha256((jwtSecret + "|" + TICKET_PURPOSE).getBytes(StandardCharsets.UTF_8)));
        this.hashKey = sha256((jwtSecret + "|kakao-id").getBytes(StandardCharsets.UTF_8));
    }

    @Autowired
    void setIntegrationMeter(IntegrationMeter meter) {
        this.meter = meter;
        meter.register(METER_ID, "카카오 본인 확인", "카카오", "회원가입 전 본인 확인", this::configured, null);
    }

    /** 가입에 카카오 확인을 요구하는가(설정). */
    public boolean required() {
        return required;
    }

    /** 키가 있어 카카오 확인을 할 수 있는가. */
    public boolean configured() {
        return !restApiKey.isEmpty();
    }

    public String authorizeUrl(String state) {
        requireConfigured();
        return "https://kauth.kakao.com/oauth/authorize?response_type=code"
                + "&client_id=" + enc(restApiKey)
                + "&redirect_uri=" + enc(redirectUri)
                + "&state=" + enc(state == null ? "" : state);
    }

    /** 카카오가 돌려준 코드로 회원번호를 확인하고 가입 확인증을 만든다. */
    public Verified verify(String code) {
        requireConfigured();
        if (code == null || code.isBlank()) {
            throw new AuthException("카카오 확인 코드가 없습니다.", HttpStatus.BAD_REQUEST);
        }
        StringBuilder form = new StringBuilder("grant_type=authorization_code")
                .append("&client_id=").append(enc(restApiKey))
                .append("&redirect_uri=").append(enc(redirectUri))
                .append("&code=").append(enc(code.trim()));
        if (!clientSecret.isEmpty()) {
            form.append("&client_secret=").append(enc(clientSecret));
        }
        JsonNode token = call(HttpRequest.newBuilder(URI.create("https://kauth.kakao.com/oauth/token"))
                .header("Content-Type", "application/x-www-form-urlencoded;charset=utf-8")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(form.toString()))
                .build(), "토큰");
        String accessToken = token.path("access_token").asText("");
        if (accessToken.isEmpty()) {
            throw AuthException.upstreamError("카카오 확인에 실패했습니다.");
        }
        JsonNode me = call(HttpRequest.newBuilder(URI.create("https://kapi.kakao.com/v2/user/me"))
                .header("Authorization", "Bearer " + accessToken)
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build(), "회원 정보");
        long id = me.path("id").asLong(0);
        if (id == 0) {
            throw AuthException.upstreamError("카카오 회원 정보를 받지 못했습니다.");
        }
        String nickname = me.path("kakao_account").path("profile").path("nickname").asText(
                me.path("properties").path("nickname").asText(""));
        String hash = kakaoHash(id);
        return new Verified(issueTicket(hash), nickname, TICKET_SECONDS, hash);
    }

    String issueTicket(String hash) {
        Instant now = Instant.now();
        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .subject(hash)
                .claim("purpose", TICKET_PURPOSE)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(TICKET_SECONDS)))
                .signWith(ticketKey)
                .compact();
    }

    /** 가입 직전에 확인증을 검사한다. 맞으면 카카오 해시, 아니면 예외. {@code consume} 이면 다시 쓰지 못하게 표시한다. */
    public String checkTicket(String ticket, boolean consume) {
        if (ticket == null || ticket.isBlank()) {
            throw new AuthException("카카오 본인 확인을 먼저 해 주세요.", HttpStatus.BAD_REQUEST);
        }
        Claims claims;
        try {
            claims = Jwts.parser().verifyWith(ticketKey).build().parseSignedClaims(ticket.trim()).getPayload();
        } catch (JwtException | IllegalArgumentException e) {
            throw new AuthException("카카오 확인이 만료됐습니다. 다시 확인해 주세요.", HttpStatus.BAD_REQUEST);
        }
        if (!TICKET_PURPOSE.equals(claims.get("purpose", String.class))) {
            throw new AuthException("카카오 확인이 올바르지 않습니다. 다시 확인해 주세요.", HttpStatus.BAD_REQUEST);
        }
        long nowMs = System.currentTimeMillis();
        usedTickets.entrySet().removeIf(e -> e.getValue() < nowMs);
        if (usedTickets.containsKey(claims.getId())) {
            throw new AuthException("이미 가입에 쓴 카카오 확인입니다. 다시 확인해 주세요.", HttpStatus.BAD_REQUEST);
        }
        if (consume) {
            usedTickets.put(claims.getId(), claims.getExpiration().getTime());
        }
        return claims.getSubject();
    }

    /** 카카오 회원번호의 해시(서명 키를 섞는다 — 회원번호를 알아도 거꾸로 맞춰 볼 수 없게). */
    String kakaoHash(long id) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hashKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(Long.toString(id).getBytes(StandardCharsets.UTF_8))).substring(0, 32);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode call(HttpRequest request, String what) {
        HttpResponse<String> response;
        long t0 = IntegrationMeter.start();
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            meter.failException(METER_ID, t0, e);
            Thread.currentThread().interrupt();
            throw AuthException.upstreamError("카카오에 연결하지 못했습니다.");
        } catch (Exception e) {
            meter.failException(METER_ID, t0, e);
            log.error("카카오 {} 요청 실패: {}", what, e.getMessage());
            throw AuthException.upstreamError("카카오에 연결하지 못했습니다.");
        }
        JsonNode body;
        try {
            body = objectMapper.readTree(response.body());
        } catch (Exception e) {
            body = objectMapper.createObjectNode();
        }
        if (response.statusCode() / 100 != 2) {
            // 카카오 오류 코드만 남긴다(본문에는 사람 정보가 없지만 키 · 코드가 섞일 수 있어 통째로 찍지 않는다).
            String kakaoCode = body.path("error_code").asText(body.path("code").asText(""));
            // 앱 설정 오류만 키 문제로 센다. 만료된 확인 코드(400 · 401)는 카카오가 정상으로 답한 것이다.
            meter.record(METER_ID, t0, "KOE006".equals(kakaoCode) || "KOE010".equals(kakaoCode) ? "CONFIG_ERROR"
                    : response.statusCode() == 400 || response.statusCode() == 401 ? null
                    : IntegrationMeter.codeOfStatus(response.statusCode()) == null ? "UPSTREAM_ERROR"
                    : IntegrationMeter.codeOfStatus(response.statusCode()), response.statusCode());
            log.warn("카카오 {} 응답 오류: {} {}", what, response.statusCode(), kakaoCode);
            if ("KOE006".equals(kakaoCode)) {
                throw AuthException.upstreamError("카카오 앱에 이 로그인 화면 주소가 등록되지 않았습니다(KOE006).");
            }
            if ("KOE010".equals(kakaoCode)) {
                throw AuthException.upstreamError("카카오 앱 설정(Client Secret)이 맞지 않습니다(KOE010).");
            }
            if (response.statusCode() == 400 || response.statusCode() == 401) {
                throw new AuthException("카카오 확인이 만료됐거나 올바르지 않습니다. 다시 확인해 주세요.", HttpStatus.BAD_REQUEST);
            }
            throw AuthException.upstreamError("카카오 확인에 실패했습니다.");
        }
        meter.ok(METER_ID, t0);
        return body;
    }

    private void requireConfigured() {
        if (!configured()) {
            throw new AuthException("카카오 본인 확인이 준비되지 않았습니다.", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 카카오 확인 결과. {@code kakaoHash} 는 서버 안에서만 쓴다(응답에 싣지 않는다). */
    public record Verified(String ticket, String nickname, long expiresIn, String kakaoHash) {
    }
}
