# community-service

Team-JEGL의 공간(Community) 서비스입니다. 공간·정책·역할·멤버십을 소유합니다. Kotlin, Spring Boot, PostgreSQL, Kafka를 사용합니다.

## 범위

계약은 [community-v0.2.0](contracts/README.md)입니다. 1차 C1·C2 범위입니다.

- GLOBAL 아래 CREW 개설(`PERMISSION`), 공간 조회·수정·종료·보관, 정책, 역할, 구성원 목록·역할 변경·탈퇴·내보내기, OWNER 이전
- 예약 시작(SCHEDULED → ACTIVE)과 임시 공간 종료(→ CLOSED) 자동 처리
- 이벤트 8종을 `community.space.events`, `community.membership.events`, `community.policy.events`로 발행
- 가입 신청·승인·취소·거절, 초대·수락·거절·회수, 서비스 전용 접근 판정, 관리자 종료·보관과 감사 기록

2차 전용 경로는 403으로 닫혀 있습니다.
개설 요청 중 CHANNEL·`ENTITLEMENT_ITEM`·`AI_EVENT`는 409 `COMMUNITY_OPENING_METHOD_NOT_ALLOWED`, 하위 공간은 409 `COMMUNITY_POLICY_PENDING`입니다. 해당 flag를 켜면 구현이 없으므로 서비스가 시작되지 않습니다.

## 동작 규칙

- 볼 수 없는 공간은 없는 공간과 같은 404로 응답합니다. 종료·보관된 공간은 구성원에게 공간 자체만 보입니다.
- 개설은 한 트랜잭션에서 끝납니다. 실패하면 공간·이벤트·멱등 키가 남지 않으므로 같은 `Idempotency-Key`로 다시 요청할 수 있습니다.
- 결정 전 정책(`parentMembershipRule`, `retentionPolicy`, `defaultPublication`)은 항상 null이며, 값을 넣는 변경은 400으로 거부합니다.
- 끝난 멤버십 행은 지우지 않습니다. 다시 가입해도 `membershipVersion`이 이어서 늘어나야 하기 때문입니다.
- 이벤트는 outbox로 **at-least-once** 전달합니다. 한 공간의 이벤트는 토픽이 달라도 기록한 순서대로 최초 발행합니다. 소비자는 CloudEvent `id`로 중복을 제거해야 합니다.

## 실행

Java 25, PostgreSQL 19, Kafka가 필요합니다. 먼저 `platform-common` 저장소에서 `./gradlew publishToMavenLocal`로 공통 모듈(`common-contracts` 1.7.0 포함)을 게시합니다.

| 환경 변수 | 용도 |
| --- | --- |
| `COMMUNITY_DB_URL`, `COMMUNITY_DB_USER`, `COMMUNITY_DB_PASSWORD` | Flyway와 서비스가 쓰는 DB |
| `COMMUNITY_JWT_ISSUER`, `COMMUNITY_JWT_JWK_SET_URI`(선택) | OIDC 발급자와 JWKS 주소 |
| `COMMUNITY_KAFKA_BOOTSTRAP_SERVERS` | Kafka 주소. 로컬 기본값은 `localhost:9092` |
| `COMMUNITY_GLOBAL_SPACE_ID` | GLOBAL 공간의 UUID v7. 첫 시작 때 공간을 만들며 이후 바꿀 수 없습니다 |
| `COMMUNITY_SYSTEM_PRINCIPAL_ID` | 자동 처리의 실행자로 기록할 SYSTEM 주체의 UUID v7 |
| `COMMUNITY_CREW_MAX_OPEN_PER_USER` | 사용자당 CREW 개설 수 상한 |
| `COMMUNITY_SPACE_MEMBER_LIMIT_MAX`, `COMMUNITY_SPACE_MEMBER_LIMIT_DEFAULT` | 인원 상한의 최대값과 생략 시 기본값 |
| `COMMUNITY_SOCIAL_BASE_URL` | social-service 주소. HTTPS만 허용하며 예외는 `127.0.0.1`과 아래 호스트 목록입니다 |
| `COMMUNITY_SOCIAL_HTTP_HOSTS` | social-service 주소에 HTTP를 허용할 내부 호스트 이름. 쉼표로 구분하며 기본값은 비어 있습니다 |
| `COMMUNITY_SOCIAL_TOKEN_URL` | auth-service 토큰 주소. HTTPS만 허용하며 예외는 `127.0.0.1`뿐입니다 |
| `COMMUNITY_SOCIAL_CLIENT_ID` | auth-service에 등록한 클라이언트 ID. 기본값은 `svc-community` |
| `COMMUNITY_SOCIAL_CLIENT_SECRET` | `kid`가 있는 RSA 비공개 JWK(JSON). 저장소에 넣지 않습니다 |

수치와 ID는 계약이 정하지 않은 운영 설정이라 기본값이 없습니다. 빠지면 시작하지 않습니다. `COMMUNITY_SOCIAL_*`은 빠져도 시작하지만 초대 발송·수락과 가입 승인이 503이 됩니다.

`./gradlew bootRun`으로 시작합니다. API에는 audience가 `community-service`인 사용자 토큰과 `community.space:read` 또는 `community.space:write` scope가 필요합니다. 상태 확인 경로는 `/actuator/health`입니다.

## 검증

Docker를 사용할 수 있는 환경에서 `./gradlew build`를 실행하면 PostgreSQL 통합 테스트, 계약 검증, 정적 검사를 실행합니다.

## C2 연동 조건

- 초대 대상은 `user.profile.events`의 생성·수정 이벤트에서 사용자 ID만 저장한 조회 모델로 확인합니다. `community-profile-v1` 소비 그룹이 읽을 수 있는 이력부터 반영하므로 보존 기간 이전 사용자의 초기 동기화가 필요합니다. 미반영 사용자와 차단된 사용자는 같은 404로 처리합니다.
- 프로필 DB 저장 실패 시 1초 간격으로 재시도하고 복구 전에는 해당 파티션의 다음 메시지로 넘어가지 않습니다. 형식이 잘못된 입력은 본문 없이 파티션과 오프셋만 경고로 남깁니다.
- 가입이 성립하면 같은 사용자의 다른 대기 신청은 CANCELLED, 대기 초대는 REVOKED로 종료합니다. 이미 만료된 초대는 EXPIRED를 유지합니다. 탈퇴·강퇴 뒤에 이전 승인 절차를 재사용하지 않도록 정한 처리입니다.
- social 응답은 본문까지 2초, 64 KiB로 제한합니다. 목록은 여러 묶음에 같은 2초 한도를 적용합니다. 조회 후 공간을 잠그고 권한·상태·정원을 다시 검사합니다. 목록은 조회 실패 시 남은 행도 제외합니다.
- 감사 상태 코드는 SPACE_ACTIVE, SPACE_SCHEDULED, SPACE_CLOSED, SPACE_ARCHIVED이며 시각은 UTC 밀리초 단위입니다. 테스트는 ai-team 53489bd의 admin-audit-v0.1.0 스키마 사본으로 검증합니다.

- 초대 만료는 발송 시점의 `community.invitation.ttl`(기본 P7D)을 적용합니다. 만료된 초대는 조회 즉시 EXPIRED로 표시합니다.
- 차단 조회에는 auth-service에서 직접 발급받은 서비스 토큰을 씁니다. 사용자 토큰은 전달하지 않습니다. `client_credentials`와 `private_key_jwt`(RS256)로 `social.relationship.internal:read`만 요청하며, 토큰 대상은 auth-service가 `social-service`로 고정합니다.
- 토큰은 만료 60초 전부터 새로 발급받습니다. 수명이 2분보다 짧으면 절반이 지났을 때입니다. 동시 요청은 발급 한 번의 결과를 함께 쓰고, 발급에 실패해도 이전 토큰을 쓰지 않습니다. social이 401을 주면 토큰을 버리고 새 토큰으로 한 번만 다시 조회합니다. 발급과 재시도도 조회의 2초 한도에 들어갑니다.
- 설정이 없거나 발급·조회가 실패하면 발송·수락·승인은 503 `DEPENDENCY_UNAVAILABLE`과 Retry-After로 응답하고, 신청 목록과 받은 초대 목록은 확인하지 못한 항목을 제외합니다.
- `COMMUNITY_SOCIAL_HTTP_HOSTS`는 정확히 일치하는 호스트만 허용합니다. 대소문자도 구분합니다. 와일드카드·스킴·포트가 들어 있으면 시작하지 않습니다. 이 목록은 토큰 주소에 적용되지 않습니다.
- 발급·조회 실패는 `Social token failed: HTTP 400 (suppressed=0)`처럼 단계와 상태 코드 또는 예외 종류만 경고로 남깁니다. 같은 종류는 1분에 한 번만 남기며 `suppressed`는 그 사이 생략한 횟수입니다. `SocialConfigurationException`은 주소나 클라이언트 설정이 없거나 허용되지 않는다는 뜻입니다.

### 배포 전에 필요한 작업

auth-service #35·#36과 social-service #7은 병합됐지만 운영 설정에는 반영되지 않았습니다. 다음이 모두 끝나야 실제로 연동됩니다.

1. auth-service의 `auth.oauth.clients[]`에 `svc-community`를 등록합니다. `jwks-uri`는 `COMMUNITY_SOCIAL_CLIENT_SECRET`과 짝이 되는 공개 키를 제공해야 하고, `service-scopes`는 `social.relationship.internal:read`만 넣습니다.
2. `web-bff`의 `user-scopes`에 `community.space:read`와 `community.space:write`를 추가합니다. 관리자 상태 전이에는 `community.space:admin`도 필요합니다. 세 scope는 #36에서 정의했습니다.
3. #35·#36이 포함된 auth-service와 #7이 포함된 social-service를 배포합니다.
4. 이 서비스에 `COMMUNITY_SOCIAL_*`을 설정합니다. 토큰 주소는 클라이언트 인증의 `aud`로도 쓰이므로 auth-service 발급자 주소에 `/oauth2/token`을 붙인 값이어야 합니다. 다른 내부 주소를 쓰면 auth-service가 거부합니다.

`community.access:check`는 #36에서 정의만 했고 받을 수 있는 클라이언트가 없습니다. 허용 클라이언트를 정하기 전에는 실제 토큰으로 접근 판정을 호출할 수 없습니다.

### 접근 판정과 감사

- `community.access:check`는 서비스 주체 전용입니다. 사용자·관리자 토큰으로 판정할 수 없습니다. GLOBAL은 SPACE_VIEW만 허용합니다. 관리자 상태 전이는 사용자 토큰의 `community.space:admin`, ADMIN 역할과 MFA를 검사합니다. 실제 계정 검증과 발급은 auth의 책임입니다.
- 감사 레코드는 변경 및 outbox와 같은 트랜잭션에서 저장합니다. 자유 입력 사유는 검증 후 멱등 비교 해시에만 반영합니다. 감사에는 상태별 서버 사유 코드와 최초 이벤트 ID를 남깁니다.

### 오류 응답 계약

DB에 연결할 수 없거나 요청 중 연결이 끊기면 503 `DEPENDENCY_UNAVAILABLE`과 Retry-After로 응답합니다. 제약 위반이나 쿼리 취소 같은 다른 DB 오류는 500 `INTERNAL_ERROR`입니다.

`createSpaceJoinRequest`, `closeSpaceJoinRequest`, `approveSpaceJoinRequest`, `revokeSpaceInvitation`, `declineSpaceInvitation`, `acceptSpaceInvitation`의 UUID 오류는 ai-team PR #110에 따라 실제 HTTP 400 VALIDATION_FAILED 응답을 각 작업의 스키마로 검증합니다.

만료된 초대의 거절·회수와 종료된 공간에서 관리자가 하는 초대 회수·가입 신청 거절은 409입니다(ai-team PR #111·#112). 요청 본문을 받는 8개 작업은 지원하지 않는 Content-Type을 415 UNSUPPORTED_MEDIA_TYPE으로 거부합니다(PR #112). 모두 실제 HTTP 응답을 계약으로 검증합니다. 계약 사본은 원본과 동일하게 유지합니다.
