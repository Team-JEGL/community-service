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

Java 25, PostgreSQL 18, Kafka가 필요합니다. 먼저 `platform-common` 저장소에서 `./gradlew publishToMavenLocal`로 공통 모듈(`common-contracts` 1.7.0 포함)을 게시합니다.

| 환경 변수 | 용도 |
| --- | --- |
| `COMMUNITY_DB_URL`, `COMMUNITY_DB_USER`, `COMMUNITY_DB_PASSWORD` | Flyway와 서비스가 쓰는 DB |
| `COMMUNITY_JWT_ISSUER`, `COMMUNITY_JWT_JWK_SET_URI`(선택) | OIDC 발급자와 JWKS 주소 |
| `COMMUNITY_KAFKA_BOOTSTRAP_SERVERS` | Kafka 주소. 로컬 기본값은 `localhost:9092` |
| `COMMUNITY_GLOBAL_SPACE_ID` | GLOBAL 공간의 UUID v7. 첫 시작 때 공간을 만들며 이후 바꿀 수 없습니다 |
| `COMMUNITY_SYSTEM_PRINCIPAL_ID` | 자동 처리의 실행자로 기록할 SYSTEM 주체의 UUID v7 |
| `COMMUNITY_CREW_MAX_OPEN_PER_USER` | 사용자당 CREW 개설 수 상한 |
| `COMMUNITY_SPACE_MEMBER_LIMIT_MAX`, `COMMUNITY_SPACE_MEMBER_LIMIT_DEFAULT` | 인원 상한의 최대값과 생략 시 기본값 |

수치와 ID는 계약이 정하지 않은 운영 설정이라 기본값이 없습니다. 빠지면 시작하지 않습니다.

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
- 차단 조회에는 `community.social.base-url`(HTTPS, 테스트는 로컬 루프백)과 `community.social.token`(외부에서 공급하는 단기 서비스 토큰)이 필요합니다. 토큰 발급·갱신은 구현 범위 밖입니다. 사용자 토큰은 전달하지 않습니다. 값이 없거나 조회가 실패하면 발송·수락·승인은 503과 Retry-After로 응답하고, 신청 목록과 받은 초대 목록은 확인하지 못한 항목을 제외합니다.
- social-service의 내부 관계 조회는 svc-community에 `social.relationship.internal:read`만 허용합니다. 발급 매핑(auth-service #35)과 호출 허용 목록(social-service #7)은 각 저장소에 병합됐습니다. 두 변경의 배포와 svc-community 운영 등록은 아직이며, 이 서비스에는 토큰 자동 갱신이 없습니다. 실제 연동 전에 모두 필요합니다.
- `community.access:check`는 서비스 주체 전용입니다. 사용자·관리자 토큰으로 판정할 수 없습니다. GLOBAL은 SPACE_VIEW만 허용합니다. 관리자 상태 전이는 사용자 토큰의 `community.space:admin`, ADMIN 역할과 MFA를 검사합니다. 실제 계정 검증과 발급은 auth의 책임입니다.
- 감사 레코드는 변경 및 outbox와 같은 트랜잭션에서 저장합니다. 자유 입력 사유는 검증 후 멱등 비교 해시에만 반영합니다. 감사에는 상태별 서버 사유 코드와 최초 이벤트 ID를 남깁니다.

### 오류 응답 계약

`createSpaceJoinRequest`, `closeSpaceJoinRequest`, `approveSpaceJoinRequest`, `revokeSpaceInvitation`, `declineSpaceInvitation`, `acceptSpaceInvitation`의 UUID 오류는 ai-team PR #110에 따라 실제 HTTP 400 VALIDATION_FAILED 응답을 각 작업의 스키마로 검증합니다.

만료된 초대의 거절·회수와 종료된 공간에서 관리자가 하는 초대 회수·가입 신청 거절은 409입니다(ai-team PR #111·#112). 요청 본문을 받는 8개 작업은 지원하지 않는 Content-Type을 415 UNSUPPORTED_MEDIA_TYPE으로 거부합니다(PR #112). 모두 실제 HTTP 응답을 계약으로 검증합니다. 계약 사본은 원본과 동일하게 유지합니다.
