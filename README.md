# community-service

Team-JEGL의 공간(Community) 서비스입니다. 공간·정책·역할·멤버십을 소유합니다. Kotlin, Spring Boot, PostgreSQL, Kafka를 사용합니다.

## 범위

계약은 [community-v0.2.0](contracts/README.md)입니다. 1차 중 첫 번째 PR(C1)의 범위는 다음과 같습니다.

- GLOBAL 아래 CREW 개설(`PERMISSION`), 공간 조회·수정·종료·보관, 정책, 역할, 구성원 목록·역할 변경·탈퇴·내보내기, OWNER 이전
- 예약 시작(SCHEDULED → ACTIVE)과 임시 공간 종료(→ CLOSED) 자동 처리
- 이벤트 7종을 `community.space.events`, `community.membership.events`, `community.policy.events`로 발행

가입 신청, 초대, 접근 판정(`decideSpaceAccess`), 관리자 조치는 다음 PR(C2)에서 추가합니다. 그 경로와 2차 전용 경로는 지금 403으로 닫혀 있습니다.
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
