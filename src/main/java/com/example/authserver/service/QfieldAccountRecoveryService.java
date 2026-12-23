package com.example.authserver.service;

import lombok.extern.slf4j.Slf4j;
import com.example.authserver.integration.IntegrationMeter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 로그인 화면의 "아이디 · 비밀번호 찾기"(2026-12-18).
 * sj-lab 은 회원 DB 가 없고 QFieldCloud 계정을 그대로 쓰므로,
 * 찾기도 QFieldCloud 비밀번호 재설정 양식({@code /accounts/password/reset/})에 대신 보낸다.
 *
 * <p>계정이 있으면 QFieldCloud 가 그 이메일로 아이디와 비밀번호를 바꾸는 링크를 보낸다.
 * 계정이 없어도 같은 화면(302 → {@code /accounts/password/reset/done/})으로 끝나므로,
 * 여기도 같은 안내만 돌려준다. 있는 이메일인지 알려 주지 않는다.
 * 메일 링크는 QFieldCloud 화면에서 열리고, 비밀번호를 바꾼 뒤 이 로그인 화면에서 다시 로그인한다.
 */
@Service
@Slf4j
public class QfieldAccountRecoveryService {

    public static final String SENT_MESSAGE =
            "그 이메일로 계정이 있으면 아이디와 비밀번호를 바꾸는 링크를 보냈습니다. "
                    + "메일이 없으면 스팸함을 확인해 주세요. "
                    + "링크는 QFieldCloud 화면에서 열리고, 비밀번호를 바꾼 뒤 이 화면에서 로그인하면 됩니다.";

    private static final String RESET_PATH = "/accounts/password/reset/";
    private static final Pattern FIELD_ERROR = Pattern.compile(
            "<div class=\"invalid-feedback\">\\s*([^<]*?)\\s*</div>");

    /** 관리자 페이지 "외부 연동" 탭의 기록기(2026-12-23). 시험에서 직접 만들면 빈 기록기다. */
    private IntegrationMeter meter = IntegrationMeter.detached();

    @Autowired
    void setIntegrationMeter(IntegrationMeter meter) {
        this.meter = meter;
        meter.register(QfieldCloudAuthService.METER_ID, "QFieldCloud 계정", "QFieldCloud",
                "로그인 확인 · 관리자 역할 · 회원가입 · 비밀번호 찾기", () -> true, null);
    }

    @Value("${qfield.base-url:https://qfield.sj-lab.co.kr}")
    private String baseUrl;

    /** 재설정 메일을 요청한다. 형식 오류만 예외로 알리고, 계정 유무는 알리지 않는다. */
    public void requestReset(String email) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .cookieHandler(new CookieManager())
                .build();
        String resetUrl = trimmedBaseUrl() + RESET_PATH;

        HttpResponse<String> formPage = send(client, HttpRequest.newBuilder(URI.create(resetUrl))
                .header("Accept-Language", "en")
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build());
        if (formPage.statusCode() != 200) {
            log.error("QFieldCloud 비밀번호 재설정 양식 응답 오류: {}", formPage.statusCode());
            throw AuthException.upstreamError("비밀번호 찾기 화면을 열지 못했습니다.");
        }
        Map<String, String> fields = QfieldSignupService.hiddenInputs(formPage.body());
        if (!fields.containsKey("csrfmiddlewaretoken")) {
            log.error("QFieldCloud 비밀번호 재설정 양식에 CSRF 값이 없습니다.");
            throw AuthException.upstreamError("비밀번호 찾기 양식을 읽지 못했습니다.");
        }
        fields.put("email", email);

        HttpResponse<String> posted = send(client, HttpRequest.newBuilder(URI.create(resetUrl))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept-Language", "en")
                .header("Referer", resetUrl)
                .timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString(formEncode(fields), StandardCharsets.UTF_8))
                .build());

        int status = posted.statusCode();
        String location = posted.headers().firstValue("Location").orElse("");
        if (accepted(status, location)) {
            log.info("QFieldCloud 비밀번호 재설정 요청을 넘김(다음 화면: {})", location);
            return;
        }
        if (status == 200) {
            String error = emailError(posted.body());
            if (error != null) {
                throw new AuthException(error, HttpStatus.BAD_REQUEST);
            }
            log.error("QFieldCloud 비밀번호 재설정 양식이 오류 없이 다시 왔습니다.");
            throw AuthException.upstreamError("비밀번호 찾기 결과를 알 수 없습니다.");
        }
        log.error("QFieldCloud 비밀번호 재설정 응답 오류: {}", status);
        throw AuthException.upstreamError("비밀번호 찾기 요청이 받아들여지지 않았습니다.");
    }

    /** 302 로 완료 화면에 가면 메일을 보냈거나, 없는 메일이라 같은 화면으로 끝낸 것이다. */
    static boolean accepted(int status, String location) {
        return (status == 301 || status == 302 || status == 303)
                && location != null
                && location.contains("/accounts/password/reset/done");
    }

    /** 양식이 다시 온 경우의 이메일 칸 오류. 없으면 null. */
    static String emailError(String html) {
        Matcher m = FIELD_ERROR.matcher(html == null ? "" : html);
        if (!m.find()) {
            return null;
        }
        String text = QfieldSignupService.translate(m.group(1));
        return text.isBlank() ? null : text;
    }

    private static String formEncode(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        fields.forEach((k, v) -> {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8));
        });
        return sb.toString();
    }

    private HttpResponse<String> send(HttpClient client, HttpRequest request) {
        long t0 = IntegrationMeter.start();
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            // 양식 오류 · 이미 있는 아이디도 QFieldCloud 가 정상으로 답한 것이다(5xx 만 실패로 센다)
            meter.record(QfieldCloudAuthService.METER_ID, t0,
                    response.statusCode() >= 500 ? "UPSTREAM_ERROR" : null, response.statusCode());
            return response;
        } catch (InterruptedException e) {
            meter.failException(QfieldCloudAuthService.METER_ID, t0, e);
            Thread.currentThread().interrupt();
            throw AuthException.upstreamError("QFieldCloud에 연결하지 못했습니다.");
        } catch (Exception e) {
            meter.failException(QfieldCloudAuthService.METER_ID, t0, e);
            log.error("QFieldCloud 비밀번호 찾기 요청 실패: {}", e.getMessage());
            throw AuthException.upstreamError("QFieldCloud에 연결하지 못했습니다.");
        }
    }

    private String trimmedBaseUrl() {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }
}
