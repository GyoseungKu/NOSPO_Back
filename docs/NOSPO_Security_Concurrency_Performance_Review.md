# NOSPO 백엔드 보안·동시성·성능 점검

점검 기준은 `main`의 `d5d8fde`입니다. 회원·인증·약관·탈퇴, Book·서재, Wiki, AI 질문·관계도, 토큰 원장, 공지와 이미지의 주요 경로를 코드·스키마·자동 테스트로 확인했습니다. 실행 결과와 배포 환경에서 확인할 항목은 [테스트 결과](#테스트-결과)에 기록했습니다.

## 발견 사항과 우선순위

| ID | 분야 | 발견 사항 | 우선순위·판정 |
| --- | --- | --- | --- |
| S1 | 가용성·성능 | AI 스트림 64개 슬롯을 회원별 제한 없이 공유하며, 연결마다 반복 조회 | 높음 · 코드 확인 |
| S2 | 세션·권한 | 스트림 배치 도중 세션 폐기나 필수 약관 변경이 즉시 반영되지 않을 수 있음 | 높음 · 코드 확인 |
| S3 | 데이터 보존 | 탈퇴 30일 이후 실제 삭제는 운영 설정으로 워커를 활성화해야 실행 | 높음 · 운영 설정 확인 필요 |
| C1 | 권한 변경·정산 | 대기 중 진도 하향 또는 서재 제거 후, 열 수 없는 결과가 성공 처리·차감될 수 있음 | 높음 · 코드 확인 |
| C2 | 토큰 회전 | 같은 세션의 동시 재발급으로 정상 사용자도 세션 폐기 가능 | 높음 · 서버 정책 확인, 프론트 검증 필요 |
| C3 | 다중 인스턴스 | 카카오 도서 임시 ID와 커서가 인스턴스 메모리에 종속 | 다중 인스턴스 배포 전 · 코드 확인 |
| P1 | 조회 비용 | 관계도 목록과 Wiki 공개 조회에서 본문·스냅샷을 반복 로드 | 중간 · 코드 확인, 부하 측정 필요 |
| P2 | 작업 지연 | 기본 스케줄러 한 스레드에서 관계도·메일 작업이 다른 예약 작업을 지연시킬 수 있음 | 중간 · 코드 확인, 부하 측정 필요 |
| P3 | 저장 비용·보존 | Wiki 재시도 응답의 24시간 만료가 주기적 물리 삭제로 이어지지 않음 | 중간 · 코드 확인 |

여기서 **코드 확인**은 관련 경로와 방어 장치를 직접 확인했다는 뜻입니다. 아래의 수정 후 검증 기준은 회귀 테스트 설계이며, 실행한 자동 테스트의 결과는 하단 표를 기준으로 읽으면 됩니다.

## 보안과 개인정보

### S1. AI 스트림 연결과 요청 비용

**개념** · SSE는 서버가 HTTP 연결을 열어 둔 채 이벤트를 보내는 방식입니다. 동시 연결의 상한은 서버 전체 자원을 보호합니다. 회원별 상한을 함께 적용해야 공유 자원을 여러 회원에게 배분할 수 있습니다. 가상 스레드는 대기 스레드 비용을 줄여도 HTTP 연결과 DB 조회 비용은 발생합니다.

**현재 경로와 영향** · 인스턴스당 `Semaphore(64)`로 동시 연결을 제한합니다. 회원별·질문별 상한이 없어 같은 회원의 연결이 슬롯을 점유하면 다른 회원이 `429`를 받습니다. 작업이 진행 중이면 루프마다 세션·약관·질문·진도를 확인하고, 전송할 델타마다 질문과 진도를 다시 읽습니다. 조회 비용은 활성 연결 수와 전송할 델타 수에 따라 증가합니다. [스트림 구현](../modules/ai/adapter-web/src/main/java/kr/nospo/ai/web/AiQuestionStreams.java) · [질문 접근 검사](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiQuestions.java)

**해결 방법** · 인스턴스 전체 상한에 회원별 상한을 추가하고, 동일 질문의 중복 구독을 제한합니다. 연결이 정상 종료되거나 타임아웃·취소·쓰기 오류가 발생해도 점유를 해제합니다. 여러 인스턴스에서 동일한 회원별 상한이 필요하면 프록시 또는 원자적인 공유 상태에서 적용합니다. 폴링 비용은 빈 배치에서 간격을 점진적으로 늘리거나 새 델타 알림을 사용해 줄일 수 있습니다. 재연결 시 `Last-Event-ID` 이후의 델타를 이어 보내는 규칙을 유지합니다.

**수정 후 검증** · 회원 A가 개인 상한에 도달한 상태에서 회원 B는 구독할 수 있어야 합니다. 연결 취소·타임아웃·재연결 뒤에는 슬롯이 회수돼야 합니다. 연결 수와 메시지 수를 변화시키면서 활성 연결 수, 거절률, 응답 지연, DB 쿼리 수와 커넥션 풀 대기를 측정합니다.

### S2. 열린 스트림의 권한 변경

**개념** · 연결을 열 때 인증을 통과해도, 이후 로그아웃·토큰 만료·필수 약관 개정은 연결이 유지되는 동안 발생할 수 있습니다. 권한 확인과 데이터 전송 사이에 상태가 바뀌는 시차를 TOCTOU(Time of Check to Time of Use)라고 합니다.

**현재 경로와 영향** · 각 루프 시작에서 JWT 만료·세션·재동의를 확인합니다. 한 번 가져온 최대 100개 델타를 보내는 동안에는 질문 소유권과 스포일러 범위를 확인하지만, 세션이나 재동의를 다시 확인하지 않습니다. 종료 이벤트를 보낼 때도 같은 차이가 있습니다. 네트워크 전송이 느리면 권한 변경이 반영되기까지 더 걸릴 수 있습니다. [스트림 전송 루프](../modules/ai/adapter-web/src/main/java/kr/nospo/ai/web/AiQuestionStreams.java) · [재동의 검사](../modules/terms/application/src/main/java/kr/nospo/terms/application/ReconsentService.java)

**해결 방법** · 토큰 만료는 전송 직전 로컬에서 확인합니다. 세션 폐기와 필수 약관 변경은 활성 스트림에 종료 신호를 전달하거나 짧은 배치 단위로 재확인합니다. 허용할 최대 반영 시간과 배치 크기를 명확히 정하고, 종료 이벤트의 출처 데이터에도 같은 기준을 적용합니다. DB 조회를 단순히 델타마다 추가하면 S1의 비용이 커지므로, 반영 시간과 조회 수를 함께 검증합니다.

**수정 후 검증** · 답변 전송을 테스트에서 일시 정지한 뒤 로그아웃·필수 약관 변경·JWT 만료를 각각 발생시킵니다. 정해진 반영 시간 내에 스트림이 닫히고, 닫힌 연결에 후속 델타와 출처가 전송되지 않아야 합니다. 유효한 세션으로 재연결했을 때 권한 범위 안의 이벤트만 이어집니다.

### S3. 탈퇴 복구 기간과 실제 삭제

**개념** · 복구 기한은 계정을 되살릴 수 있는 기간입니다. 보존 기한이 끝난 데이터를 지우려면 실제 삭제 작업이 완료돼야 합니다. 워커가 멈추거나 재시도가 계속 실패하면 삭제 예정 데이터가 남습니다.

**현재 경로와 영향** · 탈퇴 시 30일 복구 기한과 암호화 아카이브를 같은 트랜잭션에 기록합니다. 자동 삭제 워커는 `nospo.withdrawal.purge-enabled=true`로 설정한 환경에서만 실행됩니다. 실제 운영의 활성화 상태와 만료 건수는 배포 환경에서 확인해야 합니다. [탈퇴 서비스](../modules/account-lifecycle/application/src/main/java/kr/nospo/lifecycle/application/WithdrawalService.java) · [삭제 워커](../modules/account-lifecycle/adapter-worker/src/main/java/kr/nospo/lifecycle/worker/PurgeWorker.java) · [삭제 설계와 운영 절차](Withdrawal_Purge_Implementation.md)

**해결 방법** · 운영 보존 정책에 맞춰 워커 활성화와 담당을 배포 설정에 명시합니다. 기한 초과 건수·가장 오래 지연된 건의 시간·재시도 횟수를 모니터링합니다. 아카이브, 서비스 DB, 백업의 보존 주기는 각 저장소에서 확인합니다. 여러 워커가 실행될 때는 기존 임대와 세대 검사로 중복 완료 및 복구 경합을 제어합니다.

**수정 후 검증** · 복구 기한 직전·직후, 워커 중단 및 임대 만료 후 재시작, 복구와 삭제의 경합을 테스트합니다. 탈퇴 회원의 데이터는 정책 범위에서 삭제되고, 공용 도서 판본·다른 회원 데이터는 유지돼야 합니다. 기존 `MySqlPurgeTests`가 이 경로의 일부를 검증합니다.

## 동시성과 데이터 정합성

### C1. AI 접수·실행·정산 사이의 진도 변경

**개념** · 비동기 작업의 `접수 → 실행 → 성공 정산 → 조회`는 서로 다른 시점에 발생합니다. 접수 때 확보한 스냅샷은 어떤 Wiki 버전과 범위를 사용했는지 재현하게 해 줍니다. 사용자 권한이 이후 바뀌는 경우를 처리하려면 실행과 결과 공개에 적용할 범위를 따로 정해야 합니다.

**현재 경로와 영향** · 접수 시 영구 `bookId`, 현재 진도와 요청 진도, Wiki 버전을 확인하고 토큰을 예약합니다. 질문 워커는 실행 전 활성 회원과 탈퇴 세대를 확인하고, 관계도 워커도 동일한 계정 상태를 확인합니다. 두 경로 모두 실행·정산할 때 서재 및 진도 범위를 다시 확인하지 않습니다. 결과 조회는 현재 진도와 서재를 확인하므로, 예약이 실제 차감으로 바뀐 뒤 결과가 차단될 수 있습니다. [질문 실행·정산](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiQuestions.java) · [관계도 실행·정산](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiGraphs.java)

**해결 방법** · 워커 실행 직전과 성공 정산 트랜잭션에서 작업에 저장된 적용 진도를 현재 진도와 비교하고, 서재에 남아 있는지 확인합니다. 불일치 시 작업을 실패 또는 취소 상태로 전환하고 예약 토큰을 한 번만 해제합니다. 외부 AI 호출은 DB 트랜잭션 밖에서 유지하고, 정산과 최종 상태 변경은 같은 트랜잭션에서 처리합니다. 이미 정상 발행된 결과는 이후 진도가 낮아졌을 때도 기존 조회 권한으로 보호합니다.

**수정 후 검증** · 작업을 대기 상태로 만든 다음 진도를 낮추거나 서재에서 삭제합니다. 실행 전 변경이면 외부 호출이 시작되지 않고, 실행 중 변경이면 최종 성공 차감과 결과 공개가 일어나지 않아야 합니다. 동일 작업을 두 워커가 집어도 예약 해제나 차감이 중복되지 않아야 합니다.

### C2. 동시에 갱신한 리프레시 토큰

**개념** · 회전 방식은 리프레시 토큰을 한 번 사용한 뒤 새 토큰을 발급합니다. 이전 토큰이 다시 사용되면 서버는 탈취 재사용과 브라우저 탭 간 정상 경합을 입력만으로 구별하기 어렵습니다.

**현재 경로와 영향** · DB가 토큰과 세션을 잠급니다. 먼저 도달한 요청이 토큰을 회전시키면, 같은 토큰으로 뒤따른 요청은 이미 사용된 토큰으로 분류돼 세션 전체를 폐기합니다. 첫 요청이 성공 응답을 받았어도 그 세션은 사용할 수 없게 됩니다. [재발급 서비스](../modules/identity/application/src/main/java/kr/nospo/identity/application/AuthService.java) · [세션과 토큰 잠금](../modules/identity/adapter-persistence/src/main/java/kr/nospo/identity/persistence/JdbcAccountStore.java)

**해결 방법** · 프론트에서 여러 `401` 요청이 하나의 재발급을 기다리게 합니다. 여러 탭이 같은 리프레시 쿠키를 공유하면 탭 간 잠금과 결과 전달까지 적용하고, 잠금을 얻은 탭은 다른 탭이 이미 갱신했는지 확인한 후 재발급 여부를 결정합니다. 서버의 재사용 감지 정책과 [프론트 연동 가이드](Frontend_Integration_Guide.md)를 기준으로 연동합니다.

**수정 후 검증** · 두 탭이 같은 세션에서 동시에 `401`을 받도록 브라우저 테스트를 수행합니다. 탭 전체에서 재발급은 한 번이고 두 탭이 갱신 결과를 사용해야 합니다. 백엔드 회귀 테스트는 실제로 이전 리프레시 토큰이 재사용됐을 때 세션 폐기를 보장합니다.

### C3. 임시 도서 검색 상태를 다중 서버에서 사용

**개념** · 인스턴스의 메모리 캐시는 다른 서버와 공유되지 않습니다. 같은 식별자를 계산할 수 있어도, 그 ID가 가리키는 임시 레코드는 해당 인스턴스에서 조회할 수 있어야 합니다.

**현재 경로와 영향** · 카카오 검색의 임시 책 정보와 다음 페이지 상태를 각각 JVM 캐시에 최대 5분 동안 저장합니다. 후속 요청이 다른 서버에 도착하거나 최초 서버의 캐시가 축출·초기화되면, 다음 검색 페이지를 이어 갈 수 없거나 서재 등록이 `404`로 끝날 수 있습니다. [임시 도서 캐시](../modules/book/application/src/main/java/kr/nospo/book/application/TransientBookCatalog.java) · [검색 커서](../modules/book/adapter-integration/src/main/java/kr/nospo/book/integration/KakaoBookSearchProvider.java) · [서재 등록](../modules/book/application/src/main/java/kr/nospo/book/application/ShelfEditionRegistration.java)

**해결 방법** · 운영 정책이 허용하는 임시 메타데이터만 TTL이 있는 공유 저장소에서 관리합니다. 검색 상태가 만료되면 프론트에서 검색을 다시 시작할 수 있게 기존 오류 계약을 사용합니다. 영구 등록 경로에는 현재의 도서 출처·원본 식별자 유일 제약을 유지합니다.

**수정 후 검증** · 인스턴스 A에서 검색한 뒤 B에서 다음 페이지와 서재 등록을 처리합니다. 두 인스턴스가 같은 판본을 동시에 영구 등록하면 영구 `bookId`가 하나여야 합니다. TTL 경계와 서버 재시작도 검증합니다.

## 성능과 운영

### P1. 관계도 목록·Wiki 공개 조회의 반복 작업

**개념** · N+1 조회는 목록을 한 번 읽은 뒤 항목마다 추가 조회를 실행하는 패턴입니다. 목록용 응답에 필요한 필드만 가져오는 프로젝션으로 본문 전송·파싱 비용을 줄일 수 있습니다. 권한에 따라 행이 숨겨지는 목록은 공개 여부를 판단한 뒤 페이지 경계를 계산해야 합니다.

**현재 경로와 영향** · 관계도 목록은 `SELECT *`로 성공 관계도 결과 본문을 포함해 가져옵니다. 항목별로 서재 진도를 확인하고, 현재 진도에 해당하는 항목은 최신 Wiki 버전 번호를 비교하기 위해 전체 승인 스냅샷을 로드·가공합니다. 보이는 결과가 적으면 여러 DB 배치를 읽습니다. Wiki 공개 목록도 페이지마다 승인 JSON 전체를 로드하고 공개 범위를 적용합니다. 실제 지연 시간과 처리량은 부하 측정이 필요합니다. [관계도 목록 서비스](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiGraphs.java) · [관계도 목록 SQL](../modules/ai/adapter-persistence/src/main/java/kr/nospo/ai/persistence/JdbcAiGraphStore.java) · [Wiki 공개 조회](../modules/wiki/application/src/main/java/kr/nospo/wiki/application/WikiPublic.java) · [Wiki 조회 SQL](../modules/wiki/adapter-persistence/src/main/java/kr/nospo/wiki/persistence/JdbcWikiStore.java)

**해결 방법** · 관계도 목록에는 결과 ID·판본·적용 진도·버전·생성 시각만 조회합니다. 동일 판본의 현재 진도를 요청 범위에서 재사용하고, Wiki 최신 버전은 본문 없는 조회를 사용합니다. Wiki 조회 비용이 병목이면 불변 승인 스냅샷의 버전별 캐시나 인물·관계 조회 모델을 도입합니다. 권한을 적용한 응답이나 회원 진도를 공유 캐시에 그대로 저장하면 다른 사용자의 범위와 섞일 수 있으므로, 재사용 데이터와 사용자별 필터링의 경계를 명확히 합니다.

**수정 후 검증** · 같은 책의 관계도가 많은 목록, 비공개 항목이 많은 목록, 큰 위키의 연속 페이지에서 쿼리 수와 SQL 실행 계획, 응답 p95, 응답 크기를 비교합니다. 결과 필터링 후의 `hasNext`와 커서 동작이 유지돼야 합니다. 현재 진도를 낮췄을 때 목록·상세·이미지·AI가 동일한 공개 범위를 적용하는지도 확인합니다.

### P2. 예약 작업 간 실행 지연

**개념** · 스케줄러는 언제 작업을 확인할지 결정합니다. 실행 풀이 실제 처리를 담당하면 오래 걸리는 작업이 다른 작업의 시작을 막는 시간을 줄일 수 있습니다. 여러 워커가 동일 작업을 읽는 환경에서는 DB에서 처리 소유권을 원자적으로 획득해야 합니다.

**현재 경로와 영향** · 저장소에는 별도 스케줄러 설정이 없으며, 현재 Spring Boot 의존성의 기본 스케줄러 풀 크기는 1입니다. 관계도 폴링은 큐에서 최대 20건을 가져와 같은 스레드에서 순차 처리합니다. 메일 워커도 예약 메서드에서 발송 처리를 실행합니다. DB 잠금이나 외부 SMTP 응답이 느릴 때 질문 폴링·타임아웃 정산·정리 작업이 뒤로 밀릴 수 있습니다. [관계도 폴링](../modules/ai/adapter-worker/src/main/java/kr/nospo/ai/worker/AiGraphWorker.java) · [질문 폴링](../modules/ai/adapter-worker/src/main/java/kr/nospo/ai/worker/AiQuestionWorker.java) · [메일 워커](../modules/identity/adapter-worker/src/main/java/kr/nospo/identity/worker/EmailWorker.java)

**해결 방법** · 스케줄러는 정해진 양만 읽고 작업별 제한된 실행 풀에 전달합니다. 워커 수와 큐 길이는 DB 풀 용량과 외부 API 한도에 맞춥니다. 질문의 조건부 상태 변경과 관계도의 회원 잠금 후 상태 재확인처럼 기존 처리 소유권 검사를 유지합니다. 워커 재시작 시 대기·실행 중 작업이 어떻게 만료되고 예약이 해제되는지도 함께 검증합니다.

**수정 후 검증** · 모의 메일 발송과 관계도 작업을 지연시킨 상태에서 질문 큐를 처리합니다. 큐 대기 시간·가장 오래된 작업의 시간·타임아웃률·DB 잠금 대기를 측정합니다. 워커 두 개가 같은 작업을 조회해도 실제 실행과 최종 정산은 한 번이어야 합니다.

### P3. Wiki 멱등성 기록의 보존과 삭제

**개념** · 멱등성은 같은 요청을 다시 받아도 상태 변경을 한 번만 일으키는 성질입니다. `Idempotency-Key`와 요청 지문은 동일 요청을 판단합니다. 응답 재사용 기간과 그 응답을 실제로 DB에서 지우는 시점은 별도입니다.

**현재 경로와 영향** · `wiki_request`는 24시간이 지난 동일 키가 다시 들어올 때만 그 키의 행을 삭제합니다. 주기적으로 모든 만료 행을 정리하는 작업은 없습니다. 제출 재시도 응답에는 스냅샷이 포함되어 제출 테이블 외에 복사본이 남습니다. 회원이나 초안이 삭제될 때의 외래 키 연쇄 삭제는 별개로 동작합니다. [재시도 기록 SQL](../modules/wiki/adapter-persistence/src/main/java/kr/nospo/wiki/persistence/JdbcWikiWorkflow.java) · [응답 저장](../modules/wiki/application/src/main/java/kr/nospo/wiki/application/WikiReviews.java) · [테이블 정의](../src/main/resources/db/migration/V17__wiki_workflow.sql)

**해결 방법** · `created_at` 인덱스를 새 Flyway 마이그레이션으로 추가하고, 만료 행을 작은 배치로 주기적으로 삭제합니다. 응답을 기존의 불변 제출 데이터로 복원할 수 있는 경로는 저장 데이터 크기를 줄이는 방안도 검토할 수 있습니다. 같은 키의 재시도 시 응답 계약과 권한 범위를 유지해야 합니다.

**수정 후 검증** · 24시간 이내의 동일 요청은 같은 결과를 돌려주고, 동일 키에 다른 요청은 충돌을 반환해야 합니다. 정리 배치와 승인·제출 재시도가 동시에 실행되어도 버전과 보상이 중복되지 않아야 합니다. 정리 전후 행 수, 만료 적체, DB 잠금 대기를 비교합니다.

## 현재 코드에서 확인한 보호 장치

| 개념 | 현재 적용 및 점검 결과 |
| --- | --- |
| 인증과 인가 | JWT로 호출자를 확인합니다. 일반 회원의 토큰 잔액·원장과 AI 결과는 회원 ID로 제한합니다. 관리자 토큰 조정·환불, 약관·Wiki 검수는 관리자 권한을 확인합니다. 소유권 검사는 다른 회원의 UUID를 알고 있어도 필요합니다. [보안 필터](../src/main/java/kr/nospo/nospo_backend/config/SecurityConfig.java) · [토큰 서비스](../modules/credit/application/src/main/java/kr/nospo/credit/application/AiCreditService.java) |
| CORS와 CSRF | CORS는 브라우저에서 허용할 Origin의 범위를 정합니다. CSRF 방어는 브라우저가 알아서 보내는 인증 정보가 있는 상태 변경 요청을 보호합니다. 이 서비스는 Origin을 명시적으로 허용하며 관리자 공지 쓰기에 전용 CSRF 검사를 적용합니다. Wiki·진도 편집의 `If-Match`와 `ETag`는 해당 경로의 CORS 설정으로 허용·노출합니다. 운영 Origin은 배포 설정을 기준으로 확인합니다. [보안 필터](../src/main/java/kr/nospo/nospo_backend/config/SecurityConfig.java) |
| 로그인 속도 제한과 세션 무효화 | 로그인은 IP·이메일 기준으로 요청 횟수를 제한합니다. 리프레시 토큰 회전과 재사용 감지로 세션을 관리합니다. 실제 프록시 뒤에서 여러 클라이언트의 IP가 어떻게 식별되는지는 운영에서 확인해야 합니다. [인증 서비스](../modules/identity/application/src/main/java/kr/nospo/identity/application/AuthService.java) |
| 낙관적 잠금 | `ETag`는 클라이언트가 읽은 버전이고 `If-Match`는 변경 요청의 전제 조건입니다. 같은 초안이나 진도를 동시에 읽고 편집했을 때 오래된 버전의 요청은 `412`로 실패합니다. 사용자는 최신 버전을 다시 읽고 변경 사항을 비교할 수 있습니다. [서재 서비스](../modules/book/application/src/main/java/kr/nospo/book/application/ShelfService.java) · [Wiki 초안](../modules/wiki/application/src/main/java/kr/nospo/wiki/application/WikiDrafts.java) |
| 비관적 잠금과 원자적 상태 변경 | DB 행 잠금은 관련 요청을 직렬화합니다. AI 질문 워커는 `QUEUED` 상태일 때만 `RUNNING`으로 전환합니다. 완료 시에는 회원 행 잠금 후 현재 상태를 다시 읽고, 원장 기록과 작업 결과를 같은 트랜잭션에서 변경합니다. [질문 서비스](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiQuestions.java) · [질문 상태 SQL](../modules/ai/adapter-persistence/src/main/java/kr/nospo/ai/persistence/JdbcAiQuestionStore.java) |
| DB 유일 제약과 트랜잭션 | 도서 출처와 원본 ID, Wiki 공개 버전, AI 작업별 차감, 원본 차감별 환불에 DB 유일 제약이 있습니다. Wiki 공개와 보상 지급은 같은 트랜잭션에서 수행합니다. 예상 기준 버전이 달라지면 승인 충돌을 응답합니다. [Book 스키마](../src/main/resources/db/migration/V12__book_catalog.sql) · [Wiki 스키마](../src/main/resources/db/migration/V14__wiki.sql) · [AI 원장](../src/main/resources/db/migration/V15__ai_credits.sql) · [환불 스키마](../src/main/resources/db/migration/V16__ai_graphs_and_refunds.sql) · [Wiki 검수](../modules/wiki/application/src/main/java/kr/nospo/wiki/application/WikiReviews.java) |
| 스포일러 범위와 이미지 | 승인 Wiki·AI 공개 범위는 영구 판본과 서재의 `currentPosition`을 사용합니다. `highestPosition`은 공개 범위 판단에 사용하지 않습니다. Wiki 이미지는 권한 판정 뒤에 본문을 읽고, 등록 시 PNG로 재인코딩합니다. 공개되지 않은 초안·미래 지점 이미지 보호는 API 테스트에 포함됩니다. [AI 문맥 연동](../src/integrationAi/java/kr/nospo/nospo_backend/wiki/PublishedWikiAiContext.java) · [Wiki 이미지](../modules/wiki/application/src/main/java/kr/nospo/wiki/application/WikiAssets.java) |

`ETag`는 동시 수정으로 인한 덮어쓰기를 막고, `Idempotency-Key`는 재시도로 인한 중복 처리를 막습니다. 예를 들어 Wiki 승인에서는 검수 대상 버전 검증과 함께, 승인에 대한 재시도 결과를 저장하는 장치가 필요합니다. 다른 트랜잭션에서 여러 회원 행을 잠그는 경우에는 공통 잠금 순서를 지켜야 교착 위험을 줄일 수 있습니다. H2 통과 여부와 별도로 MySQL에서 잠금 대기·교착·기한 경계를 검증해야 합니다.

## 테스트 결과

### 이번에 실행한 테스트

`sh gradlew test -PskipMysql --console=plain`을 실행했습니다. Gradle XML 보고서 기준 **24개 테스트 클래스, 736개 통과, 실패 0, 오류 0, 건너뜀 0**입니다. `-PskipMysql`로 제외된 `MySql*Tests`는 이 집계에 포함되지 않습니다. 앞선 집중 점검의 234개는 아래 전체 테스트에 포함된 경로로, 별도로 합산하지 않습니다.

| 검증 영역 | 실행된 클래스와 확인 범위 |
| --- | --- |
| 인증·세션 | [`EmailSignupTests`](../src/test/java/kr/nospo/nospo_backend/EmailSignupTests.java) 28개. 토큰 회전·재사용·로그아웃, 동시 가입 시 계정과 보상 중복 방지. |
| 약관·공지 | [`ConsentHistoryTests`](../src/test/java/kr/nospo/nospo_backend/ConsentHistoryTests.java) 137개, [`AdminTermsApiTests`](../src/test/java/kr/nospo/nospo_backend/AdminTermsApiTests.java) 2개. 재동의 게이트, 활성 세션·관리자 역할, 공지 CSRF·병렬 수정, 관리자 약관 발행. |
| 탈퇴·복구 | [`WithdrawalTests`](../src/test/java/kr/nospo/nospo_backend/WithdrawalTests.java) 99개, [`RecoveryTests`](../src/test/java/kr/nospo/nospo_backend/RecoveryTests.java) 97개. 동시 탈퇴 시 아카이브 한 건, 탈퇴와 토큰 재발급 경합, 동시 복구 시 세션 한 건. |
| 서재·진도 | [`ShelfApiTests`](../src/test/java/kr/nospo/nospo_backend/ShelfApiTests.java) 27개. 같은 판본 등록과 재등록 중복 방지, 동시 진도 패치와 현재 회차 유지. |
| Wiki 초안·발행 | [`WikiDraftApiTests`](../src/test/java/kr/nospo/nospo_backend/wiki/WikiDraftApiTests.java) 4개. 초안 권한과 버전, 승인 후 첫 공개, 미래 관계·이미지 접근 제한. |
| AI·토큰 | [`AiCreditsAndQuestionsTests`](../src/test/java/kr/nospo/nospo_backend/ai/AiCreditsAndQuestionsTests.java) 6개. 소유권과 관리자 권한, SSE 재생과 차감, 외부 응답 실패 시 예약 해제, 관계도 재생성·환불 중복 방지. |
| Book → Wiki → AI | [`WikiBookAiIntegrationTests`](../src/integrationWikiTest/java/kr/nospo/nospo_backend/wiki/WikiBookAiIntegrationTests.java) 1개. 영구 판본의 Wiki 승인과 보상, 현재 진도에 따른 질문 문맥·관계도 범위 검증. H2와 로컬 모의 AI 응답을 사용했습니다. |

같은 범위를 재실행하려면 아래 명령을 사용합니다.

```sh
sh gradlew test -PskipMysql --console=plain
sh gradlew :test -PskipMysql --tests '*AiCreditsAndQuestionsTests' --tests '*ShelfApiTests' \
  --tests '*WikiDraftApiTests' --tests '*WikiBookAiIntegrationTests' \
  --tests '*WithdrawalTests' --tests '*RecoveryTests' --console=plain
```

### 별도 환경에서 확인할 항목

| 환경 | 검증 범위와 기준 |
| --- | --- |
| MySQL 8.4 | Docker를 사용할 수 있는 환경에서 `sh gradlew :test --tests '*MySql*Tests'`를 실행합니다. 삭제 워커 중복 실행·임대 회수, 복구와 삭제의 경계, 재동의·카카오 가입의 행 잠금, 통합 마이그레이션을 확인합니다. 앞선 점검의 로컬 MySQL 초기화는 실패했고, 이번 전체 실행에는 MySQL 전용 테스트를 포함하지 않았습니다. [MySQL 삭제 테스트](../src/test/java/kr/nospo/nospo_backend/MySqlPurgeTests.java) · [MySQL 약관 경합 테스트](../src/test/java/kr/nospo/nospo_backend/MySqlConsentHistoryTests.java) · [MySQL 통합 테스트](../src/integrationWikiTest/java/kr/nospo/nospo_backend/wiki/MySqlWikiBookAiIntegrationTests.java) |
| 브라우저·프록시·다중 서버 | 두 탭 재발급, 허용 Origin과 HTTPS 쿠키, `ETag` 노출, SSE 재연결·버퍼링, 인스턴스 간 카카오 커서를 실제 배포 흐름에서 확인합니다. |
| 스테이징 부하 | 수정 전후 동일 데이터로 요청량·활성 SSE·스냅샷 크기·큐 부하를 바꿉니다. p95, 요청당 쿼리, Hikari 풀 대기, 큐 지연, 예약 해제 및 중복 정산 수를 기록합니다. 이번 점검에서는 부하 수치를 측정하지 않았습니다. |
| 운영 설정과 보안 도구 | 삭제 워커 활성화와 적체, OAuth 콜백·CORS·쿠키 설정, Swagger 공개 범위를 배포 환경에서 확인합니다. 실제 외부 GPT·카카오 실계정 호출, 배포 인프라 점검, 의존성 CVE 스캔은 이번 리포지토리 회귀 테스트 범위 밖입니다. |
