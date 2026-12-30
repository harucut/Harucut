# 인증 플로우 (Java 재구현 기준)

> 이 문서는 **우리가 만든 것**을 기록한다. 회원 체인(`SecurityConfig`)만 다룬다 — 행사 참가·부스·결과 경로는
> `EventSecurityConfig` 의 별도 체인이 먼저 받고, 거기에는 회원 JWT 필터가 없다(ADR-0007 §2).
> 필터 순번은 Spring Security 7.1.0 `FilterOrderRegistration` 바이트코드에서 확인한 값이다.
> 2026-12-30 코드와 다시 대조했다.

관련 코드

| 파일 | 역할 |
|------|------|
| [`SecurityConfig`](../src/main/java/com/harucut/config/SecurityConfig.java) | 체인 구성, CORS, EntryPoint·AccessDeniedHandler 등록 |
| [`SecurityPaths`](../src/main/java/com/harucut/config/SecurityPaths.java) | 경로 규칙(PUBLIC·ADMIN·AUTHENTICATED_ONLY·BLOCKED_ALLOWED). OpenAPI 문서도 같은 목록을 읽는다 |
| [`OriginCheckFilter`](../src/main/java/com/harucut/auth/security/OriginCheckFilter.java) | 다른 출처의 쿠키 변경 요청을 403 `GEN-022` 로 거절. CORS·인증보다 먼저 돈다 |
| [`JwtAuthenticationFilter`](../src/main/java/com/harucut/auth/security/JwtAuthenticationFilter.java) | 토큰 추출 → 검증 → SecurityContext 채움 |
| [`CustomAuthenticationEntryPoint`](../src/main/java/com/harucut/auth/security/CustomAuthenticationEntryPoint.java) | 401을 공통 JSON 봉투로 |
| [`CustomAccessDeniedHandler`](../src/main/java/com/harucut/auth/security/CustomAccessDeniedHandler.java) | 필터에서 난 403을 공통 JSON 봉투로 (`GEN-021`, 정지 계정은 `AUTH-042`) |
| [`AuthenticatedUser`](../src/main/java/com/harucut/auth/security/AuthenticatedUser.java) | 토큰 클레임으로 만드는 principal. `UserStatus` → authority 매핑 |
| [`AccountStateInterceptor`](../src/main/java/com/harucut/auth/security/AccountStateInterceptor.java) | 관리·사진·행사 경로만 역할·상태를 DB에서 다시 본다 |
| [`GlobalExceptionHandler`](../src/main/java/com/harucut/common/exception/GlobalExceptionHandler.java) | `@PreAuthorize` 거부를 403 으로 (코드 결정은 `CustomAccessDeniedHandler` 와 같다) |

---

## 1. 시퀀스

실제 필터는 열 개가 넘지만, **결과를 가르는 건 아래 넷뿐이다.** 나머지(`Cors`, `SecurityContextHolder`, `HeaderWriter`, `Logout`, `Anonymous`…)는 조건에 따라 행동이 갈리지 않으므로 뺐다.

| 세로줄 | 왜 남겼나 |
|--------|-----------|
| `JwtAuthenticationFilter` | 우리가 만든 것. **탈출구 1**이 여기서 난다 |
| `ExceptionTranslationFilter` | 401이냐 403이냐를 **여기서 가른다** |
| `AuthorizationFilter` | `authorizeHttpRequests` 평가. **탈출구 2와 3**의 발원지 |
| `Controller (@PreAuthorize)` | **탈출구 4**. 필터가 아니라 서블릿 안쪽 |

```mermaid
sequenceDiagram
    autonumber
    participant B as 브라우저
    participant J as JwtAuthenticationFilter
    participant E as ExceptionTranslationFilter
    participant A as AuthorizationFilter
    participant C as Controller<br/>(@PreAuthorize AOP)

    B->>J: GET /api/auth/status<br/>Cookie: accessToken=eyJ...

    alt ① 토큰 있는데 불량 — 서명·만료·type≠ACCESS
        Note over J: clearContext() 후 (공개 경로면 익명으로 계속 간다)<br/>보호 경로면 EntryPoint를 직접 호출
        J-->>B: 401 AUTH-011 / 012
        Note over J,C: E·A·C를 아예 안 거친다.<br/>여기서 체인이 끊긴다

    else ② 토큰 없음
        Note over J: token == null → 아무것도 안 함
        J->>E: 통과 (컨텍스트는 익명)
        E->>A: try { 아래 전부 }
        A-->>E: AccessDeniedException
        Note over E: 익명이네 → sendStartAuthentication()<br/>→ EntryPoint
        E-->>B: 401 AUTH-010

    else ③ 토큰 유효
        Note over J: parse → type==ACCESS 확인<br/>→ 클레임만으로 AuthenticatedUser 구성 (DB 조회 없음)<br/>→ SecurityContext 채움
        J->>E: 통과
        E->>A: try { 아래 전부 }

        alt 경로 규칙에서 권한 부족 (탈퇴 요청·정지 상태로 일반 API, 일반 사용자로 /api/admin)
            A-->>E: AccessDeniedException
            Note over E: 익명이 아니네 → AccessDeniedHandler
            E-->>B: 403 GEN-021 / AUTH-042
        else 경로 규칙은 통과했는데 @PreAuthorize 거부
            A->>C: 통과
            Note over C: AccessDeniedException이<br/>DispatcherServlet 안에서 터짐
            C-->>B: 403 GEN-021 / AUTH-042 (@RestControllerAdvice가 잡음)
        else 권한 있음
            A->>C: 통과
            C-->>B: 200 { data: { userStatus } }
        end
    end
```

**그림에서 읽어야 할 것 넷**

1. **①의 응답 화살표가 `E`·`A`·`C`를 가로질러 되돌아간다.** 우리 필터가 `E`보다 **왼쪽(=앞)**이라 예외를 던져봐야 `E`가 못 잡는다. 그래서 EntryPoint를 직접 부르고 체인을 끊는다.
2. **②는 `A`가 던지고 `E`가 받는다.** 화살표가 오른쪽에서 왼쪽으로 되돌아온다 — `E`가 `A`보다 앞에 있으니 가능한 일이다. `E`는 이미 콜스택 아래에 `try/catch`로 앉아 있다.
3. **③의 403은 두 곳에서 난다.** 경로 규칙(`hasRole`·`hasAnyRole`)에서 막히면 `A`가 던지고 `E`가 `CustomAccessDeniedHandler`를 부른다. `@PreAuthorize`에서 막히면 AOP 안이라 `E`까지 올라가지 않고 `@RestControllerAdvice`가 먼저 낚아챈다. 두 곳이 같은 `CustomAccessDeniedHandler.deniedCode()`로 코드를 정하므로 응답은 같다.
4. **③에 DB 화살표가 없다.** role·status는 토큰 클레임이다. 예외는 토큰이 `BLOCKED`일 때뿐이다 — 그때만 지금 상태를 조회해서 정지 해제가 토큰 만료를 기다리지 않게 한다.

### 로그인은 이 중 어디에도 안 걸린다

```mermaid
sequenceDiagram
    autonumber
    participant B as 브라우저
    participant J as JwtAuthenticationFilter
    participant A as AuthorizationFilter
    participant C as AuthController

    B->>J: POST /api/harucut/login<br/>{ email, password }
    Note over J: 쿠키도 Bearer도 없음 → 그냥 통과
    J->>A: 통과
    Note over A: SecurityPaths.PUBLIC에 있음 → permitAll
    A->>C: 통과
    Note over C: LoginService<br/>비밀번호 대조 → 토큰 발급<br/>→ CookieManager
    C-->>B: 200 + Set-Cookie: accessToken, refreshToken
```

`formLogin`·`httpBasic`을 껐고 `UsernamePasswordAuthenticationFilter`는 `/login` POST만 보므로 우리 경로와 무관하다.
**로그인은 Security가 손대지 않는 평범한 컨트롤러다.** Security는 "통과시켜라"만 하고 빠진다.

### 참고 — 전체 필터 순서

요청은 왼쪽 기둥을 타고 내려가고 응답은 되돌아 올라온다. 한 번 호출되고 끝나는 게 아니라,
`chain.doFilter()` 안쪽에 다음 필터가 통째로 들어있는 **재귀 구조**다.

| 순번 | 필터 | 하는 일 |
|------|------|---------|
| 2 | `DisableEncodeUrlFilter` | URL에 세션ID 안 붙임 |
| – | **`OriginCheckFilter`** | **우리가 만든 것.** `CorsFilter` 바로 앞. 다른 출처의 쿠키 변경 요청을 403 `GEN-022` 로 거절 |
| – | `CorsFilter` | Origin 검사. 허용 목록 밖이면 여기서 끝 |
| 6 | `SecurityContextHolderFilter` | 빈 컨텍스트 준비 (STATELESS라 세션 조회 안 함) |
| 8 | `HeaderWriterFilter` | 보안 헤더 부착 |
| 10 | `LogoutFilter` | |
| **14 앞** | **`JwtAuthenticationFilter`** | **우리가 만든 것.** 토큰 추출 → 검증 → 컨텍스트 채움 |
| 28 | `AnonymousAuthenticationFilter` | 컨텍스트가 비었으면 익명으로 채움 |
| 30 | `ExceptionTranslationFilter` | 아래 전부를 `try/catch`로 감쌈. 401/403을 가름 |
| 31 | `AuthorizationFilter` | `authorizeHttpRequests` 평가 |
| — | `DispatcherServlet` → `@PreAuthorize`(AOP) → Controller | 여기부터는 필터 바깥 |

순번은 Spring Security 7.1.0 `FilterOrderRegistration` 바이트코드에서 읽은 값이다.
우리 필터는 `addFilterBefore(..., UsernamePasswordAuthenticationFilter.class)`로 붙였으니 **14번 바로 앞**이다.

`csrf`·`formLogin`·`httpBasic`을 껐기 때문에 `CsrfFilter`·`UsernamePasswordAuthenticationFilter`·`BasicAuthenticationFilter`는 체인에 없다.

---

## 2. 시나리오 — 보호 API (`GET /api/auth/status`)

```
브라우저
   │  GET /api/auth/status
   │  Cookie: accessToken=eyJ...
   ▼
JwtAuthenticationFilter
   │  ① resolveToken: 쿠키 우선 → 없으면 Bearer 폴백
   │  ② JwtTokenService.parse(token)
   │       서명 불일치·형식 오류 → BusinessException(AUTH-011)
   │       만료               → BusinessException(AUTH-012)
   │  ③ claims.type() != ACCESS → CustomAuthenticationException(AUTH-011)
   │  ④ AuthenticatedUser.from(claims)  — DB를 안 읽는다
   │       status가 BLOCKED일 때만 지금 상태를 조회해 바꿔 끼운다
   │  ⑤ UsernamePasswordAuthenticationToken.authenticated(
   │         principal, null, principal.authorities())
   │     → SecurityContextHolder에 저장
   ▼
AuthorizationFilter        AUTHENTICATED_ONLY → authenticated() → 익명 아님 → 통과
   │                       (일반 API는 anyRequest().hasAnyRole("USER","ADMIN"))
   ▼
AuthStatusController       @AuthenticationPrincipal AuthenticatedUser
   ▼
200  { "code": "GEN-000", "status": 200, "data": { "userStatus": "ACTIVE" } }
```

---

## 3. 빠져나가는 지점 네 곳

같은 401·403이라도 **누가 만들었느냐가 다르다.** 이걸 구분 못 하면 에러 코드가 왜 다른지 설명이 안 된다.

| # | 상황 | 만드는 주체 | 결과 |
|---|------|-------------|------|
| 1 | 토큰이 **있는데** 불량 (보호 경로) | `JwtAuthenticationFilter`가 EntryPoint를 **직접 호출** | 401 `AUTH-011` / `AUTH-012` |
| 2 | 토큰이 **없음** | `AuthorizationFilter` 거부 → `ExceptionTranslationFilter`가 EntryPoint 호출 | 401 `AUTH-010` |
| 3 | 인증은 됐는데 **경로 규칙**에서 권한 부족 | `AuthorizationFilter` 거부 → `ExceptionTranslationFilter`가 `CustomAccessDeniedHandler` 호출 | 403 `GEN-021` / 정지면 `AUTH-042` |
| 4 | 인증은 됐는데 **메서드 규칙**에서 권한 부족 | `@PreAuthorize` → `@RestControllerAdvice` | 403 `GEN-021` / 정지면 `AUTH-042` |

이 넷 말고도 컨트롤러 앞에서 403을 내는 곳이 둘 있다 — `OriginCheckFilter`(`GEN-022`, 체인 맨 앞)와
`AccountStateInterceptor`(관리·사진·행사 경로에서 DB의 지금 상태로 다시 판정)다.

### 왜 1번은 예외를 안 던지고 직접 호출하나

`JwtAuthenticationFilter`는 순번 14 앞, `ExceptionTranslationFilter`는 30이다.
**우리가 더 앞이라 여기서 던진 예외는 아무도 안 잡는다.** 서블릿 컨테이너까지 올라가 500이 된다.
그래서 `reject()`에서 `SecurityContextHolder.clearContext()` 후 `entryPoint.commence()`를 직접 부르고 `return`으로 체인을 끊는다.
덕분에 `AUTH-011` / `AUTH-012` 코드가 보존된다.

공개 경로에서는 401을 내지 않고 익명으로 체인을 계속 태운다. 만료된 access 쿠키를 든 브라우저가
로그인·재발급·로그아웃까지 막히면 안 되기 때문이다.

### 왜 refresh 토큰을 access 자리에 넣으면 거부하나

필터는 `claims.type() != ACCESS` 면 `AUTH-011` 이다. 옛 Kotlin 구현은 서명과 만료만 봐서 refresh 토큰으로도
일반 API가 통과했다 — 30분짜리 보호가 14일짜리가 되고, 재발급에서만 하는 Redis 대조(회전·재사용 감지)를 건너뛴다.

### 왜 4번은 필터를 안 거치나

`@PreAuthorize`는 **필터가 아니라 AOP 인터셉터**(`AuthorizationManagerBeforeMethodInterceptor`)다.
`@EnableMethodSecurity`가 등록하고, 컨트롤러 빈을 프록시로 감싼다.
따라서 거부는 **DispatcherServlet 안쪽**에서 터지고, `@RestControllerAdvice`가 먼저 잡는다.
`ExceptionTranslationFilter`까지 올라가지 않으므로 이 경로에서는 `AccessDeniedHandler`가 불리지 않는다.

### 그런데 왜 `AccessDeniedHandler`를 등록했나

3번 때문이다. 경로 규칙의 거부는 `AuthorizationFilter`가 **서블릿 밖에서** 던져 `@RestControllerAdvice`가 못 잡는다.
핸들러가 없으면 Spring 기본 403이 나가서 프론트가 읽는 공통 봉투가 깨진다.
관리자 경로는 `SecurityPaths.ADMIN`의 `hasRole("ADMIN")`과 컨트롤러의 `@PreAuthorize`를 **둘 다** 건다 —
새 관리자 컨트롤러가 애너테이션을 빠뜨려도 일반 사용자에게 열리지 않는다.

---

## 4. authority 매핑

`AuthenticatedUser.authorities()` — `CustomUserPrincipal`(로컬 로그인의 `UserDetails`)도 이 메서드에 위임한다.

| `UserStatus` | authority |
|--------------|-----------|
| `ACTIVE` | `user.userRole` (`ROLE_USER` 또는 `ROLE_ADMIN`) |
| `DELETED_REQUESTED` | `ROLE_DELETED_REQUESTED` **하나만** |
| `BLOCKED` | `ROLE_BLOCKED` **하나만** |
| `DELETED` | 빈 목록 |

정지(`BLOCKED`) 계정의 로그인·소셜 로그인·앱 코드 교환·재발급은 탈퇴 요청 계정처럼 정상으로 되고 토큰에 `BLOCKED` 가 실린다. 쓸 수 있는 것은 내 정보·탈퇴·복구·상태 조회·로그아웃뿐이고, 그 밖은 403 `AUTH-042` 다(`jwt-authorization-claims.md` 4절).

`DELETED_REQUESTED`가 `ROLE_USER`를 잃는 이유는 **fail-closed**다.
새 API를 만들 때마다 "탈퇴 요청한 사람 막아야지"를 기억할 필요 없이, 기본이 차단이고 허용할 것만 명시한다.
`ROLE_USER`를 유지한 채 `ROLE_DELETED_REQUESTED`만 추가했다면 반대가 된다 — 기본이 허용이고, 막을 곳을 하나하나 기억해야 한다.

빈 목록이 아닌 이유는 `POST /api/harucut/reactivate`(`@PreAuthorize("hasRole('DELETED_REQUESTED')")`) 때문이다.
authority가 아예 없으면 탈퇴 취소조차 못 한다.

**이 설계는 기본 규칙이 `anyRequest().hasAnyRole("USER", "ADMIN")`이라서 성립한다.**
`authenticated()`였다면 `DELETED_REQUESTED`도 익명이 아니므로 전부 통과한다 — 옛 Kotlin 구현이 그 상태였다.

대신 `SecurityPaths.AUTHENTICATED_ONLY` 는 역할을 보지 않게 열어 둔다. `GET /api/auth/status` 까지 막으면
프론트가 상태를 읽어 복구 화면으로 보낼 길이 사라지고, `POST /api/harucut/reactivate` 는 탈퇴 취소 그 자체다.
프론트는 임의의 API에서 403을 받으면 상태를 조회해 `DELETED_REQUESTED` 면 복구 안내로 보낸다 — 토큰은 유효하므로 로그아웃시키지 않는다.

---

## 5. 확인 방법

실제 체인을 눈으로 보려면 로그 레벨을 올린다.

```yaml
logging:
  level:
    org.springframework.security.web.DefaultSecurityFilterChain: INFO
```

기동 시 `Will secure any request with filters: ...` 한 줄에 순서대로 찍힌다.
