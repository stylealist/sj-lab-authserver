package com.example.authserver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import com.example.authserver.integration.IntegrationMeter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * sj-lab 의 로그인 계정은 별도 회원 DB를 두지 않고 QFieldCloud 계정을 그대로 사용한다.
 * 매 로그인 요청마다(고정 서비스 계정이 아니라 사용자가 입력한 아이디/비밀번호로) QFieldCloud 의
 * {@code POST /api/v1/auth/login/} 에 그대로 위임해 검증한다. 이 계약은 mapservice-rest 의
 * QfieldMediaServiceImpl 이 쓰는 것과 동일하다({@code {"username","password"} -> {"token"}}).
 *
 * QFieldCloud 가 내려준 토큰은 **그 자리에서 조직 역할을 한 번 묻는 데만** 쓰고 버린다 — sj-lab
 * 서비스들은 이 서버가 새로 발급하는 자체 JWT({@link JwtService})만 신뢰한다.
 *
 * <p>조직 역할은 {@code GET /api/v1/users/{username}/organizations/} 의 {@code membership_role} 이다
 * (QFieldCloud 의 Organizations 화면에서 정하는 값: admin · creator · member, 소유자는 admin).
 * 서비스 계정이 아니라 <b>로그인한 사람 자신의 토큰</b>으로 묻는다 — 서비스 계정은 자기가 속하지 않은
 * 조직의 구성원 목록을 볼 수 없다(403, 2026-12-18 확인).
 */
@Service
@Slf4j
public class QfieldCloudAuthService {

    /** QFieldCloud OrganizationMember.Roles.ADMIN 의 저장 값. */
    private static final String ADMIN_ROLE = "admin";

    /** 관리자 페이지 "외부 연동" 탭의 이름. 가입 · 비밀번호 찾기도 같은 이름으로 센다. */
    public static final String METER_ID = "qfieldcloud";

    /** 관리자 페이지 "외부 연동" 탭의 기록기(2026-12-23). 시험에서 직접 만들면 빈 기록기다. */
    private IntegrationMeter meter = IntegrationMeter.detached();

    @Autowired
    void setIntegrationMeter(IntegrationMeter meter) {
        this.meter = meter;
        meter.register(QfieldCloudAuthService.METER_ID, "QFieldCloud 계정", "QFieldCloud",
                "로그인 확인 · 관리자 역할 · 회원가입 · 비밀번호 찾기", () -> true, null);
    }

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Value("${qfield.base-url:https://qfield.sj-lab.co.kr}")
    private String baseUrl;

    /** 로그인 성공 시 사용자명과 QFieldCloud 조직에서 admin 인 조직 목록을 돌려준다. */
    public QfieldAccount verifyCredentials(String username, String password) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("username", username);
        payload.put("password", password);

        String body;
        try {
            // 수동 문자열 조립 대신 Jackson으로 직렬화해 제어 문자(\n, \t 등)가 섞인 비밀번호도
            // 올바르게 이스케이프되도록 한다.
            body = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw AuthException.upstreamError("로그인 요청을 만들지 못했습니다.");
        }

        HttpRequest request = HttpRequest.newBuilder(URI.create(trimmedBaseUrl() + "/api/v1/auth/login/"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        long t0 = IntegrationMeter.start();
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            meter.failException(METER_ID, t0, e);
            log.error("QFieldCloud 로그인 요청 실패: {}", e.getMessage());
            throw AuthException.upstreamError("QFieldCloud에 연결하지 못했습니다.");
        }
        // 아이디 · 비밀번호가 틀린 것(400 · 401)은 QFieldCloud 가 정상으로 답한 것이다
        int status = response.statusCode();
        meter.record(METER_ID, t0, status >= 500 ? "UPSTREAM_ERROR" : null, status);

        if (response.statusCode() == 400 || response.statusCode() == 401) {
            throw AuthException.invalidCredentials();
        }
        if (response.statusCode() / 100 != 2) {
            log.error("QFieldCloud 로그인 응답 오류: {}", response.statusCode());
            throw AuthException.upstreamError("QFieldCloud 로그인 확인에 실패했습니다.");
        }

        String token;
        String qfieldUsername;
        try {
            JsonNode root = objectMapper.readTree(response.body());
            token = root.path("token").asText("");
            qfieldUsername = root.path("username").asText("");
            if (token.isBlank()) {
                throw AuthException.invalidCredentials();
            }
        } catch (AuthException e) {
            throw e;
        } catch (Exception e) {
            throw AuthException.upstreamError("QFieldCloud 로그인 응답을 읽지 못했습니다.");
        }

        // 조직 역할을 물을 때는 QFieldCloud 가 알려 준 정식 아이디를 쓴다(대소문자를 다르게 입력해도 맞게).
        String lookupName = qfieldUsername.isBlank() ? username : qfieldUsername;
        return new QfieldAccount(username, fetchAdminOrganizations(lookupName, token));
    }

    /**
     * 이 계정이 admin 역할인 조직 이름 목록. 조회에 실패해도 로그인은 막지 않고 빈 목록(관리자 아님)으로 둔다 —
     * 관리자 페이지 하나 때문에 지도·임장 노트 로그인까지 막히면 안 된다.
     */
    List<String> fetchAdminOrganizations(String username, String qfieldToken) {
        String path = "/api/v1/users/" + URLEncoder.encode(username, StandardCharsets.UTF_8).replace("+", "%20")
                + "/organizations/";
        HttpRequest request = HttpRequest.newBuilder(URI.create(trimmedBaseUrl() + path))
                .header("Authorization", "Token " + qfieldToken)
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        long t0 = IntegrationMeter.start();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            meter.record(METER_ID, t0, response.statusCode() >= 500 ? "UPSTREAM_ERROR" : null, response.statusCode());
            if (response.statusCode() / 100 != 2) {
                log.warn("QFieldCloud 조직 역할 조회 응답 오류: {} — 관리자 아님으로 처리", response.statusCode());
                return List.of();
            }
            return parseAdminOrganizations(response.body());
        } catch (Exception e) {
            if (e instanceof java.io.IOException || e instanceof InterruptedException) meter.failException(METER_ID, t0, e);
            log.warn("QFieldCloud 조직 역할 조회 실패: {} — 관리자 아님으로 처리", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 조직 목록 응답에서 {@code membership_role == "admin"} 인 조직 이름만 고른다. */
    List<String> parseAdminOrganizations(String body) throws java.io.IOException {
        JsonNode root = objectMapper.readTree(body);
        // 목록이 그대로 오거나, 페이지로 나뉘면 results 안에 온다.
        JsonNode items = root.isArray() ? root : root.path("results");
        List<String> result = new ArrayList<>();
        if (!items.isArray()) {
            return result;
        }
        for (JsonNode org : items) {
            if (ADMIN_ROLE.equalsIgnoreCase(org.path("membership_role").asText(""))) {
                String name = org.path("username").asText("");
                result.add(name.isBlank() ? "(이름 없음)" : name);
            }
        }
        return result;
    }

    private String trimmedBaseUrl() {
        return baseUrl.replaceAll("/+$", "");
    }
}
