package com.example.authserver.service;

import lombok.extern.slf4j.Slf4j;
import com.example.authserver.integration.IntegrationMeter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.CookieManager;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 로그인 화면의 "회원가입"(2026-12-18). sj-lab 은 회원 DB 가 없고 QFieldCloud 계정을 그대로 쓰므로,
 * 가입도 QFieldCloud 웹 가입 양식({@code /accounts/signup/}, django-allauth)에 대신 보낸다.
 *
 * <p>QFieldCloud 에는 가입용 REST API 가 없다({@code /api/v1/auth/registration/} 은 404, 2026-12-18 확인).
 * 그래서 웹 양식과 똑같이 ① 양식을 받아 CSRF 값과 숨은 칸을 읽고 ② 같은 쿠키로 양식을 보낸다.
 * <ul>
 *   <li>302 = 가입됨(allauth 가 다음 화면으로 보낸다. 주소에 {@code confirm-email} 이 있으면 메일 확인이 필요하다)</li>
 *   <li>200 = 양식이 다시 왔다 = 칸마다 오류가 있다({@code <div class="invalid-feedback">})</li>
 *   <li>403 = CSRF 를 통과하지 못했다(양식이 바뀐 것이다)</li>
 * </ul>
 * 오류 문구는 영어로 오므로 자주 나오는 것만 한글로 바꾸고, 모르는 문구는 그대로 둔다(숨기지 않는다).
 * 웹 양식을 읽는 방식이라 QFieldCloud 를 올리면 칸 이름이 바뀔 수 있다 — 그때는 403 · 502 로 드러난다.
 */
@Service
@Slf4j
public class QfieldSignupService {

    private static final String SIGNUP_PATH = "/accounts/signup/";

    /** 화면 칸 이름 ↔ QFieldCloud 양식 칸 이름. */
    private static final Map<String, String> FIELD_NAMES = Map.of(
            "email", "email",
            "username", "username",
            "password1", "password",
            "password2", "passwordConfirm");

    private static final Pattern HIDDEN_INPUT = Pattern.compile(
            "<input\\b(?=[^>]*\\btype=\"hidden\")[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTR_NAME = Pattern.compile("\\bname=\"([^\"]*)\"");
    private static final Pattern ATTR_VALUE = Pattern.compile("\\bvalue=\"([^\"]*)\"");
    private static final Pattern FIELD_ID = Pattern.compile("\\bid=\"id_([a-z0-9_]+)\"");
    private static final Pattern FIELD_ERROR = Pattern.compile(
            "<div class=\"invalid-feedback\">\\s*([^<]*?)\\s*</div>");
    private static final Pattern ALERT = Pattern.compile(
            "<div class=\"alert[^\"]*\"[^>]*>(.*?)</div>", Pattern.DOTALL);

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

    /** 가입 결과. {@code created} 가 false 면 {@code fieldErrors} · {@code formErrors} 에 까닭이 있다. */
    public record SignupResult(boolean created, boolean emailConfirmation,
                               Map<String, List<String>> fieldErrors, List<String> formErrors) {
        static SignupResult ok(boolean emailConfirmation) {
            return new SignupResult(true, emailConfirmation, Map.of(), List.of());
        }
    }

    public SignupResult signUp(String email, String username, String password, String passwordConfirm) {
        // 가입 한 번마다 쿠키를 따로 둔다(CSRF 쿠키가 다른 사람 가입과 섞이면 안 된다). 302 를 직접 보려고 따라가지 않는다.
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .cookieHandler(new CookieManager())
                .build();
        String signupUrl = trimmedBaseUrl() + SIGNUP_PATH;

        HttpResponse<String> formPage = send(client, HttpRequest.newBuilder(URI.create(signupUrl))
                .header("Accept-Language", "en")
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build());
        if (formPage.statusCode() != 200) {
            log.error("QFieldCloud 가입 양식 응답 오류: {}", formPage.statusCode());
            throw AuthException.upstreamError("QFieldCloud 가입 화면을 열지 못했습니다.");
        }
        Map<String, String> fields = hiddenInputs(formPage.body());
        if (!fields.containsKey("csrfmiddlewaretoken")) {
            log.error("QFieldCloud 가입 양식에 CSRF 값이 없습니다 — 양식이 바뀌었을 수 있습니다.");
            throw AuthException.upstreamError("QFieldCloud 가입 양식을 읽지 못했습니다.");
        }
        fields.put("email", email);
        fields.put("username", username);
        fields.put("password1", password);
        fields.put("password2", passwordConfirm);

        HttpResponse<String> posted = send(client, HttpRequest.newBuilder(URI.create(signupUrl))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept-Language", "en")
                // Django 는 https 에서 Referer 가 같은 사이트인지 본다(없으면 CSRF 403).
                .header("Referer", signupUrl)
                .timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString(formEncode(fields), StandardCharsets.UTF_8))
                .build());

        int status = posted.statusCode();
        if (status == 301 || status == 302 || status == 303) {
            String location = posted.headers().firstValue("Location").orElse("");
            log.info("QFieldCloud 가입 완료(다음 화면: {})", location);
            return SignupResult.ok(location.contains("confirm-email"));
        }
        if (status == 200) {
            SignupResult result = parseErrors(posted.body());
            if (result.fieldErrors().isEmpty() && result.formErrors().isEmpty()) {
                log.error("QFieldCloud 가입 양식이 오류 없이 다시 왔습니다.");
                throw AuthException.upstreamError("QFieldCloud 가입 결과를 알 수 없습니다.");
            }
            return result;
        }
        log.error("QFieldCloud 가입 응답 오류: {}", status);
        throw AuthException.upstreamError("QFieldCloud 가입 요청이 받아들여지지 않았습니다.");
    }

    /** 다시 온 양식에서 칸마다 오류를 읽는다. 오류 바로 앞의 {@code id="id_칸"} 이 그 칸이다. */
    static SignupResult parseErrors(String html) {
        Map<String, List<String>> fieldErrors = new LinkedHashMap<>();
        Matcher m = FIELD_ERROR.matcher(html);
        while (m.find()) {
            String before = html.substring(Math.max(0, m.start() - 1500), m.start());
            Matcher idMatcher = FIELD_ID.matcher(before);
            String field = null;
            while (idMatcher.find()) {
                field = idMatcher.group(1);
            }
            String key = field == null ? null : FIELD_NAMES.get(field);
            String text = translate(unescape(m.group(1)));
            if (text.isBlank()) {
                continue;
            }
            fieldErrors.computeIfAbsent(key == null ? "form" : key, k -> new ArrayList<>()).add(text);
        }
        List<String> formErrors = new ArrayList<>(fieldErrors.getOrDefault("form", List.of()));
        fieldErrors.remove("form");
        Matcher a = ALERT.matcher(html);
        while (a.find()) {
            String text = translate(unescape(a.group(1).replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim()));
            if (!text.isBlank()) {
                formErrors.add(text);
            }
        }
        return new SignupResult(false, false, fieldErrors, formErrors);
    }

    /** 자주 나오는 Django · allauth 문구만 한글로. 모르는 문구는 그대로 돌려준다. */
    static String translate(String message) {
        String m = message.trim();
        String lower = m.toLowerCase();
        if (lower.startsWith("enter a valid email")) return "이메일 주소 형식이 올바르지 않습니다.";
        if (lower.contains("already registered with this e")) return "이미 가입된 이메일입니다.";
        if (lower.startsWith("a user with that username already exists")) return "이미 쓰고 있는 아이디입니다.";
        if (lower.startsWith("username can not be used")) return "쓸 수 없는 아이디입니다. 다른 아이디를 골라 주세요.";
        if (lower.startsWith("enter a valid username")) return "아이디에는 영문, 숫자와 @ . + - _ 만 쓸 수 있습니다.";
        if (lower.startsWith("this password is too short")) return "비밀번호는 8자 이상이어야 합니다.";
        if (lower.startsWith("this password is too common")) return "너무 흔한 비밀번호입니다. 다른 비밀번호를 써 주세요.";
        if (lower.startsWith("this password is entirely numeric")) return "숫자로만 된 비밀번호는 쓸 수 없습니다.";
        if (lower.contains("too similar to")) return "아이디나 이메일과 너무 비슷한 비밀번호입니다.";
        if (lower.startsWith("you must type the same password")) return "비밀번호가 서로 다릅니다.";
        if (lower.startsWith("this field is required")) return "꼭 입력해야 합니다.";
        return m;
    }

    static Map<String, String> hiddenInputs(String html) {
        Map<String, String> fields = new LinkedHashMap<>();
        Matcher m = HIDDEN_INPUT.matcher(html);
        while (m.find()) {
            String tag = m.group();
            Matcher name = ATTR_NAME.matcher(tag);
            if (!name.find()) {
                continue;
            }
            Matcher value = ATTR_VALUE.matcher(tag);
            fields.put(name.group(1), value.find() ? unescape(value.group(1)) : "");
        }
        return fields;
    }

    private static String unescape(String s) {
        return s.replace("&#x27;", "'").replace("&#39;", "'").replace("&quot;", "\"")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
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
            log.error("QFieldCloud 가입 요청 실패: {}", e.getMessage());
            throw AuthException.upstreamError("QFieldCloud에 연결하지 못했습니다.");
        }
    }

    private String trimmedBaseUrl() {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }
}
