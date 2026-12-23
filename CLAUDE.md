# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 프로젝트 개요

sj-lab 마이크로서비스 생태계의 로그인 서버(`sj-lab-authserver`)입니다. 회원 DB 없이 **QFieldCloud 계정**(`https://qfield.sj-lab.co.kr`)을 로그인 계정으로 그대로 사용합니다. Spring Boot 3.3.2 / Java 17 / Spring Cloud 2023.0.3, Eureka에 `SJ-LAB-AUTHSERVER`로 등록됩니다.

## 빌드 및 실행

```
mvnw.cmd clean package          # 빌드 (target/sj-lab-authserver.jar)
mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=local   # 로컬 실행 (local 프로파일 필수 — Eureka localhost:8761)
mvnw.cmd test
```

로컬에서는 총괄 허브의 `mapservice-rest\scripts\local-stack.ps1 start`가 이 서버까지 함께 띄운다(없으면 hub·mapservice 로그인 게이트 때문에 접속 자체가 안 됨). 비밀값 없이도 일반 로그인은 되고(JWT 키는 `local` 프로파일 기본값), 체험용 버튼만 `AUTH_DEMO_*`가 필요하며 스크립트가 허브의 `.claude\settings.local.json` `env`에서 주입한다.

Docker:
```
mvnw.cmd clean package
docker build -t sj-lab-authserver .
```

## 아키텍처

```
클라이언트 → POST /auth/login {username,password}
           → QfieldCloudAuthService 가 QFieldCloud POST /api/v1/auth/login/ 에 그대로 위임 검증
           → 성공하면 JwtService 가 이 서버만 서명하는 sj-lab 전용 JWT 발급 (QFieldCloud 토큰은 버림)
           → 응답: { accessToken, tokenType: "Bearer", expiresIn, username } + Set-Cookie(세션 쿠키)
```

- `QfieldCloudAuthService`: 고정 서비스 계정이 아니라 **매 로그인 요청의 사용자 아이디/비밀번호**를 그대로 QFieldCloud 로그인 API에 넘겨 검증한다. `mapservice-rest`의 `QfieldMediaServiceImpl`이 쓰는 것과 같은 API 계약(`{"username","password"} → {"token"}`)을 재사용했다. 400/401은 "아이디 또는 비밀번호가 올바르지 않습니다"로 401 매핑, 그 외 오류는 502.
- `JwtService`: `AUTH_JWT_SECRET`(HS256, 최소 32바이트)으로 서명하는 자체 JWT를 발급·검증한다. QFieldCloud가 내려준 토큰과는 별개이며, sj-lab 서비스들은 이 JWT만 신뢰하도록 설계한다.
- `SecurityConfig`: 이 서버 자신은 모든 요청을 permitAll로 열어 둔다(로그인 엔드포인트이므로). CSRF는 비활성화. **Spring Security 기본 로그아웃 필터도 명시적으로 꺼야 한다** — 안 끄면 `POST /logout`을 우리 `AuthController#logout()`보다 먼저 가로채 `/login?logout`으로 리다이렉트해 버린다(직접 겪은 문제, `.logout(AbstractHttpConfigurer::disable)` 참고).

### SSO(사이트 간 자동 로그인) — 2026-09-22 추가

`sj-lab-hub`, `sj-lab-mapservice`가 각각 로그인 화면을 갖는 대신, **이 서버가 서빙하는 하나의 로그인 페이지**(`GET /login.html`, `src/main/resources/static/login.html`)로 리다이렉트 방식으로 로그인한다. 별도 SSO 라이브러리나 공유 쿠키 도메인 설정 없이, 다음 흐름으로 "한 곳에서 로그인하면 다른 사이트도 로그인 상태"를 구현했다.

```
1. hub/mapservice 접속 시 로컬(localStorage)에 유효한 토큰이 없으면
   /auth/login.html?redirect_uri=<원래 주소> 로 리다이렉트 (프론트 쪽 gate, 아래 참고)
2. login.html 은 자기 자신의 오리진(=게이트웨이)에 세션 쿠키가 있는지 GET /auth/session 으로 먼저 확인
   - 있으면: 폼을 보여주지 않고 새 토큰을 받아 바로 3번으로
   - 없으면: 로그인 폼 표시 → 제출 시 POST /auth/login (성공하면 쿠키도 같이 내려옴)
3. login.html 이 redirect_uri 로 다시 이동하면서 토큰을 URL 해시(#auth_token=...)에 실어 보냄
4. 원래 사이트의 gate 스크립트가 해시에서 토큰을 꺼내 localStorage 에 저장하고 해시를 지움
```

- **쿠키(`sj_session`)는 이 로그인 페이지 자신의 오리진에만 쓰인다** — hub/mapservice 로는 전혀 전달되지 않는다(각 사이트는 3번 단계의 URL 해시로 받은 토큰을 **자기 localStorage**에 각자 저장). 그래서 쿠키의 `SameSite`/`Secure`/도메인 공유를 고민할 필요가 없다 — 로그인 페이지 자기 자신에게 다시 접속할 때만(=최상위 탐색, `SameSite=Lax`로 충분) "이미 로그인했는지" 확인하는 용도.
- `GET /session`: 쿠키만으로 인증(Authorization 헤더 불필요). 유효하면 **새 토큰을 발급**해 돌려준다(리프레시처럼 동작).
- **로그아웃 흐름**: 각 사이트의 `SjLabAuth.logout()`은 자기 localStorage를 지운 뒤 `/auth/login.html?...&logout=1`로 이동하고, `login.html`이 `logout=1`을 보면 세션 확인 대신 `POST /auth/logout`으로 세션 쿠키를 지운 뒤 폼을 보여준다. **이 단계를 빼면 로그인 페이지가 살아있는 세션 쿠키로 곧바로 새 토큰을 발급해 되돌려 보내 로그아웃이 안 된다**(2026-09-22 실제 발생).
- `POST /logout`: 이 서버(로그인 페이지)의 세션 쿠키만 지운다. **각 사이트가 이미 받아 간 토큰까지 무효화하지는 않는다** — 진짜 single-logout(다른 탭/사이트까지 전부 로그아웃)은 구현하지 않았다(아래 남은 작업 참고). 프론트의 `SjLabAuth.logout()`은 자기 localStorage를 지우고 로그인 페이지로 보내는 것까지만 한다.
- **체험용 계정(포트폴리오용)**: `login.html`의 "체험용 계정으로 로그인" 버튼은 `POST /auth/login/demo`만 호출하고, 계정 정보는 서버가 `AUTH_DEMO_USERNAME`/`AUTH_DEMO_PASSWORD`(운영은 k8s Secret `auth-demo-credentials`, optional)에서 읽는다. **아이디·비밀번호를 `login.html`이나 저장소 파일에 적지 말 것**(public 저장소 — 2026-09-22 처음엔 페이지 JS에 넣었다가 서버 처리로 바꿈. 그 기록이 git 히스토리에 남아 있으므로 QFieldCloud에서 데모 비밀번호를 교체했어야 함). 미설정이면 데모 버튼만 503. 데모 계정은 **QFieldCloud 어떤 프로젝트에도 멤버로 넣지 말 것**(우리 로그인은 계정 존재만 확인하므로 프로젝트 권한 없이도 동작). 백엔드 API는 토큰을 강제하지 않아 체험 사용자도 내업 등록·수정·삭제가 가능하다는 점에 유의.
- `redirect_uri` 오픈 리다이렉트 방지: `login.html`이 허용 오리진 목록(`localhost:3000` 허브, `localhost:4000` 지도, `localhost:4100` API 활용 페이지, `localhost:4200` 부동산 실거래, `localhost:4300` 관리자 페이지, `https://sj-lab.co.kr`, `https://www.sj-lab.co.kr`)에 없는 `redirect_uri`는 거부한다. **새 프론트(포트·도메인)를 추가하면 `login.html`의 `ALLOWED_REDIRECT_ORIGINS`도 같은 작업에서 고칠 것.** 빠뜨리면 로그인 자체는 되지만 원래 사이트로 돌아가지 않고 "…님, 로그인되었습니다."에서 멈춘다 (2026-09-29 `sj-lab-openapi-web` 4100, 2026-10-12 `sj-lab-estate-web` 4200 에서 실제 발생 — 허브 카드를 눌러도 부동산 페이지로 넘어가지 않는 증상으로 보였다). 운영은 `sj-lab.co.kr` 하위 경로라 목록을 더 고칠 필요가 없다.
- 프론트 쪽 gate 스크립트(`sj-lab-mapservice`의 `js/auth-gate.js`, `sj-lab-hub`·`sj-lab-openapi-web`·`sj-lab-estate-web`의 `public/index.html` 인라인 스크립트, **총 네 곳**)는 이 저장소가 아니라 각 프론트 저장소에 있다 — 로직은 동일하지만 빌드 도구가 달라(하나는 무빌드 정적 사이트, 하나는 webpack) 공유 모듈 대신 내용을 복제했다. 한쪽을 고치면 다른 쪽도 함께 고칠 것.

## 현재 범위와 남은 작업 (중요)

2026-09-22 기준 **"로그인 서버 + SSO 리다이렉트 로그인 페이지 + hub/mapservice 전면 게이트"까지** 구축했습니다(사용자 확정 범위). 다음은 의도적으로 하지 않았습니다 — 마음대로 확장하지 말고, 필요하면 사용자에게 먼저 확인할 것:

- **백엔드 API(mapservice-rest, scheduler)에 토큰 검증 강제 없음** — hub/mapservice는 화면 접근을 막지만(프론트 UX 게이트), API를 직접 호출하면 토큰 없이도 그대로 동작한다. 진짜 보안 경계가 필요해지면 게이트웨이 전역 필터(JWT 검증 후 헤더로 사용자명 전달 등)를 추가해야 한다.
- **진짜 single-logout 없음** — `/auth/logout`은 로그인 페이지 자신의 쿠키만 지운다. 한 사이트에서 로그아웃해도 다른 사이트는 토큰이 자연 만료(기본 12시간)될 때까지 로그인 상태로 남는다. 전 사이트 동시 로그아웃이 필요하면 iframe 기반 로그아웃 전파 등을 추가로 설계해야 한다.
- **역할은 하나뿐이다: QFieldCloud 조직 admin 여부**(2026-12-18 추가, 관리자 페이지용). 로그인할 때 사용자 본인의 QFieldCloud 토큰으로 `GET /api/v1/users/{아이디}/organizations/` 를 불러 `membership_role == admin` 인 조직이 있으면 JWT 에 `qfc_org_admin: true` 를 넣고 `/me` 가 함께 돌려준다. 서비스 계정으로는 남의 조직 구성원을 볼 수 없어(403) 이렇게 했다. QFieldCloud 토큰은 그 한 번만 쓰고 버린다.
  - **조회가 실패해도 로그인은 막지 않는다**(관리자 아님으로 둔다) — 관리자 페이지 하나 때문에 다른 사이트 로그인까지 막히면 안 된다.
  - `/session` 은 QFieldCloud 토큰이 없어 다시 묻지 못하고 **세션 쿠키 안의 값을 이어받는다.** 역할을 바꾸면 다시 로그인해야 반영된다.
  - 로그인 때 받은 사용자명(`username`)은 **입력한 값 그대로** 둔다(회원 기록의 키라서). 역할 조회에만 QFieldCloud 가 알려 준 정식 아이디를 쓴다.
  - 그 밖의 역할·회원 정보 캐시는 없다.
- **리프레시 토큰 없음** — `GET /session`이 쿠키 기반으로 비슷한 역할을 하지만, 쿠키 자체가 없는 상태(예: 다른 브라우저)에서는 다시 `/auth/login`을 호출해야 한다.
- **운영 프로파일(application-prod.yml) 없음** — 로컬(`local`)만 있다. 배포하려면 게이트웨이/스케줄러처럼 운영 Eureka 주소(`eureka.sj-lab.co.kr`)를 추가하고, `AUTH_JWT_SECRET`을 k8s Secret으로 주입해야 한다(저장소가 public이므로 절대 파일에 평문으로 넣지 말 것). `JwtService.validateSecret()`이 `local` 프로파일이 아닌데 기본 시크릿이면 기동 자체를 막으니, 배포 전 Secret을 빼먹으면 기동 실패 로그로 바로 드러난다. `auth.cookie.secure`도 마찬가지로 운영에서는 반드시 `true`(기본값)여야 한다.
- **`/auth/login`에 레이트 리미팅/잠금 없음** — 매 요청이 실제 QFieldCloud 로그인 API로 그대로 전달되므로, 지금 상태로 외부에 노출하면 무차별 대입 공격 통로가 된다. 로컬/사내망 밖으로 열기 전에 IP 또는 계정 단위 속도 제한을 추가할 것.

## 참고

- QFieldCloud base URL(`https://qfield.sj-lab.co.kr`)은 이미 다른 public 저장소(`mapservice-rest`)에도 공개돼 있어 비밀값이 아니다. 반면 `AUTH_JWT_SECRET`은 이 서버가 발급하는 세션 토큰의 서명 키이므로 반드시 환경변수로만 주입하고 저장소 파일에 적지 말 것.
- 테스트는 `AuthServerApplicationTests`(컨텍스트 로딩)와 `QfieldCloudAuthServiceTest`(조직 응답에서 admin 조직 고르기)다. **JDK 17 로 돌릴 것** — 더 새 JDK 면 Lombok 컴파일이 `TypeTag :: UNKNOWN` 으로 실패한다(`JAVA_HOME` 을 jdk-17 로).

## README 유지 규칙

- **이 저장소에 기능·API·화면·실행 방법·설정(환경변수/시크릿)·배포 방식이 추가되거나 바뀌면, 같은 작업에서 `README.md`도 함께 갱신할 것.** 코드만 고치고 README를 그대로 두지 말 것.
- 갱신 대상 예: 새 엔드포인트·화면·모듈, 빌드/실행 명령 변경, 포트·의존 서비스 변경, 환경변수·Secret 추가, 배포 절차 변경, 해결한 이슈·새로 생긴 한계.
- **README는 면접관·처음 보는 사람이 읽는 문서**다(이 프로젝트는 포트폴리오). 사용자·리뷰어 관점의 설명(무엇을·왜·어떻게 확인하는지)은 README에, 에이전트/내부 작업 규칙은 이 문서(CLAUDE.md)에 둔다.
- 문구가 실제 코드와 어긋나지 않는지 확인하고, 구현되지 않은 기능을 적지 말 것. 한계·미구현 항목은 숨기지 말고 "현재 한계"에 적는다.

## 통합 허브

저장소를 넘나드는 작업(DB → 백엔드 → 디스커버리 → 게이트웨이 → 프론트엔드)의 총괄 기준 저장소는 `C:\developer\workspace\sj-lab`입니다. 시스템 전체 구조·API 계약은 그 저장소의 `docs/system-architecture.md`, 로컬 포트·기동 순서·CORS는 `docs/dev-environment.md`에 있고, MCP(GitHub/DB)와 로컬 비밀값도 그 저장소에서만 관리합니다.

## 로그인 화면 접속 기록 (2026-12-18)

`login.html` 이 **폼이 실제로 보일 때(`showForm`) 한 번만** `POST /admin/visits` 에 `{site: "login"}` 을 보낸다(같은 오리진이라 상대 경로).
세션 쿠키로 조용히 돌려보내는 경우는 세지 않는다 — 사이트를 옮겨 다닐 때마다 생기는 일이라 사람이 화면을 본 것이 아니다.
출입증이 없으므로 관리자 서버가 IP 로 방문자를 가르고 IP 를 함께 남긴다(관리자만 본다, 2026-12-18).
폼 아래 "접속 기록(아이디 · IP)을 남긴다" 안내 한 줄(`.privacy`)은 2026-12-18 사용자 요청("문구 제거해줘")으로 뺐다. 기록은 그대로 남는다.

**출입증의 `qfc_org_admin` 을 다섯 사이트의 헤더도 읽는다**(2026-12-18) — 아이디 옆 "관리자 / 일반계정" 표시다. 서명 확인 없이 표시에만 쓰므로 이 값의 이름을 바꾸면 다섯 사이트의 로그인 확인 코드(`isOrgAdmin`)도 함께 고칠 것.

## 회원가입 (2026-12-18 사용자 요청: "로그인화면에 qfieldcloud 회원가입 할 수 있는 기능 만들어줘")

`POST /signup {email, username, password, passwordConfirm, website}` — `QfieldSignupService` 가 QFieldCloud **웹 가입 양식**(`/accounts/signup/`, django-allauth)에 대신 보낸다. 가입용 REST API 는 없다(`/api/v1/auth/registration/` 404, 2026-12-18 확인).

- 흐름: GET 양식 → 숨은 칸(`csrfmiddlewaretoken` 등) 읽기 → 같은 `CookieManager` 로 POST(`Referer` 필수 — 없으면 Django CSRF 403). **리다이렉트를 따라가지 않는다**(302 가 곧 "가입됨"). 302 주소에 `confirm-email` 이 있으면 메일 확인이 필요한 것이다.
- 200 이면 양식이 오류와 함께 다시 온 것이다. `<div class="invalid-feedback">` 바로 앞의 `id="id_칸"` 으로 칸을 정하고 `translate()` 가 자주 나오는 문구만 한글로 바꾼다(모르는 문구는 그대로 둔다). 화면 칸 이름은 `email · username · password · passwordConfirm` 이다(QFieldCloud 는 `password1 · password2`).
- 가입되면 곧바로 `issueSession` 으로 로그인까지 해 본다 — 되면 200(로그인과 같은 응답), 안 되면 202 + 안내. 로그인 화면은 200 이면 원래 사이트로, 202 면 로그인 창으로 돌아가 아이디를 채운다.
- **가입 창이 길면 카드 안의 칸만 스크롤한다**(2026-12-18). 브라우저 전체는 스크롤하지 않는다. 칸 오른쪽에 1rem 틈을 두어 스크롤막대가 글에 붙지 않게 한다. `가입하기` 는 스크롤 밖 아래(`.signup-foot`)에 고정한다. 로그인으로 돌아가는 버튼은 카드 왼쪽의 둥근 화살표(`#backBtn`, `aria-label="뒤로"`)이고, `SJ-LAB` 과 부제는 같은 줄에서 가운데 정렬이다. 화살표와 겹치지 않게 제목 좌우에 3rem 을 비운다. 아래의 "이미 계정이 있나요?" 줄은 없다. 로그인의 "계정이 없나요? 회원가입" 은 체험용 계정 버튼 아래다. 가입 창만 카드 최대 너비가 480px이다(로그인은 360px). 좁은 화면은 좌우 여백을 뺀 너비라 넘치지 않는다.
- **횟수 제한**은 `SignupRateLimiter`(IP 당 10분 10번 · 하루 계정 3개, 서버 메모리). IP 는 `X-Forwarded-For` 첫 값이다. 숨은 칸 `website` 에 값이 있으면 같은 꼴(400)로 거절한다.
- **계정을 실제로 만드는 기능이라 시험으로 가입을 보내지 말 것** — 오류 경로는 이미 있는 아이디(`demo`) · 다른 비밀번호 두 칸처럼 **반드시 실패하는 값**으로만 확인한다.
- QFieldCloud 를 올려 양식(칸 이름 · 오류 표시 방식)이 바뀌면 여기가 깨진다 — 502 "가입 양식을 읽지 못했습니다" 나 오류 없는 200 으로 드러난다.

## 아이디 · 비밀번호 찾기 (2026-12-18 사용자 요청: "아이디 / 비밀번호 찾기 기능도 만들어 줄 수 있어?")

`POST /account/recover {email, website}` — `QfieldAccountRecoveryService` 가 QFieldCloud 비밀번호 재설정 양식(`/accounts/password/reset/`)에 이메일을 대신 보낸다. 재설정용 REST API 는 쓰지 않는다.

- 계정이 있으면 QFieldCloud 가 그 메일로 아이디와 비밀번호를 바꾸는 링크를 보낸다(allauth 기본 메일). 링크는 `https://qfield.sj-lab.co.kr` 화면에서 열리고, 비밀번호를 바꾼 뒤 이 로그인 화면에서 다시 로그인한다.
- 계정이 없어도 QFieldCloud 가 같은 완료 화면(302 → `/accounts/password/reset/done/`)으로 끝낸다(2026-12-18 확인, 없는 주소 `nobody-sjlab-check@example.invalid`). 그래서 응답도 항상 같은 안내만 준다. 있는 이메일인지는 알려 주지 않는다.
- 이메일 형식이 아니면 400. 같은 IP 에서 10분에 5번을 넘기면 429(`AccountRecoveryRateLimiter`). 숨은 칸 `website` 에 값이 있으면 메일을 보내지 않고 같은 성공 안내만 준다.
- 시험으로 실재 계정 이메일을 보내지 말 것. 형식 오류와 없는 주소만 확인한다.

### 카카오 본인 확인 (2026-12-18 사용자 요청: "1. 휴대폰인증 2. 카카오 인증 3. 이메일인증" 중 가능한 높은 순위)

- **휴대폰 인증은 할 수 없어 카카오로 했다.** 문자 발송 서비스(NCP SENS 등) 키 · 발신번호 등록이 없고 유료다. 카카오 로그인으로 휴대폰 번호를 받는 것도 비즈 앱 심사가 필요하다. 문자 키가 생기면 `KakaoVerifyService` 와 같은 꼴(확인 → 확인증)로 더하면 된다.
- `KakaoVerifyService`: 동의 화면 주소 → 코드로 토큰 → `/v2/user/me` 의 회원번호 → **15분짜리 가입 확인증(JWT)**. 확인증은 로그인 출입증과 **다른 키**로 서명한다(같은 비밀값에서 용도를 붙여 만든다 — 같은 키면 확인증을 `/auth/me` 에 내밀 수 있다). 회원번호는 HMAC 해시로만 다루고 저장하지 않는다. 카카오 토큰도 버린다.
- 확인증은 **가입이 실제로 된 뒤에만 "썼음"** 으로 표시한다(아이디 중복으로 다시 보낼 때마다 카카오를 또 거치지 않게). 쓴 확인증 · 카카오 계정당 하루 1개 제한은 서버 메모리다.
- 돌아올 주소는 쿼리가 없는 `login.html` 이다(`auth.kakao.redirect-uri`, 로컬 `http://localhost:8100/auth/login.html`). 원래 사이트 주소와 적던 이메일 · 아이디는 화면이 떠나기 전에 sessionStorage 에 맡기고, 돌아오면 `state` 를 맞춰 본 뒤 주소창의 `code` 를 지운다. **카카오 앱의 Redirect URI 에 두 주소가 등록돼 있어야 한다**(없으면 KOE006, `sj-lab/docs/k8s-runbook.md` 5-5).
- 키는 임장 노트와 같은 `KAKAO_REST_API_KEY`(운영 Secret `kakao-credentials`, optional). `auth.signup.require-kakao`(기본 true)인데 키가 없으면 **가입만 닫힌다**(`/signup/status` → `open:false`, `/signup` → 503).
- 가짜 코드로 `/signup/kakao/verify` 를 부르면 카카오가 KOE320 으로 거절해 400 이 된다 — 키 · 설정이 맞는지 볼 때 쓴다. 실제 확인은 사람이 카카오에 로그인해야 하므로 에이전트가 끝까지 시험할 수 없다.

## 외부 연동 호출 기록(`integration/IntegrationMeter`, 2026-12-23)

관리자 페이지 "외부 연동" 탭이 이 서버가 바깥 서비스를 부른 결과를 모아 본다. 키는 이 서버의 Secret 에만 있어 관리자 서버가 직접 시험할 수 없으므로, **실제로 부른 결과를 메모리에 센다**(서버를 다시 띄우면 0 부터).

- **같은 두 클래스(`IntegrationMeter` · `IntegrationController`)가 sj-lab-estate · sj-lab-authserver · mapservice-rest 에 복사돼 있다**(패키지만 다르다). 한쪽을 고치면 셋을 함께 고치고, 응답 판(`format:1`)이나 칸을 바꾸면 sj-lab-admin 의 `IntegrationStatusService` 도 함께 고칠 것.
- 주소는 `GET <context>/internal/integrations`. **관리자 서버만 Eureka 로 직접 부른다.** 게이트웨이가 `/*/internal/**` 를 404 로 막고, 게이트웨이를 거친 요청(`X-Sj-Lab-Gateway` 헤더)은 이 컨트롤러도 404 로 답한다. `X-Forwarded-*` 로 가리지 말 것 — `forward-headers-strategy: framework` 가 컨트롤러에 닿기 전에 지운다(2026-12-23 실측).
- **새로 바깥을 부르는 곳을 만들면 기록기에 등록한다**: `meter.register(id, 이름, 공급처, 쓰는 곳, 키 있음 판단, 우리 쪽 하루 한도)` 후 `meter.track(id, () -> ...)` 로 감싸거나 `ok` · `record` · `failStatus` · `failException` 을 직접 부른다. 스스로 잠시 멈추는 곳은 `meter.block(id, 언제까지, 까닭)`.
- **실패로 세는 것은 키 · 설정 · 한도 · 상대 서버 오류(5xx) · 시간 초과 · 연결 실패뿐이다.** 결과 없음 · 틀린 비밀번호 · 400 은 상대가 정상으로 답한 것이라 성공으로 센다(키가 살아 있다는 뜻). 우리 쪽 한도 · 지역 밖 · 너무 가까움처럼 부르지 않은 것은 세지 않는다.
- 키 · 주소 · 응답 본문 · 사람 정보는 담지 않는다.
- 이 서버에 등록된 연동: `qfieldcloud`(로그인 · 조직 역할 · 가입 · 계정 찾기 — 네 서비스가 같은 id 로 센다) · `kakao-login`(가입 전 카카오 본인 확인). 서비스들은 setter 주입이라 단위 시험에서는 `IntegrationMeter.detached()` 가 기본값이다.
