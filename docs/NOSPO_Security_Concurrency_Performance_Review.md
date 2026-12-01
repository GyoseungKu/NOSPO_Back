# NOSPO 백엔드 보안·동시성·성능 점검

최초 점검은 `main`의 `d5d8fde`를 기준으로 회원·인증·약관·탈퇴, Book·서재, Wiki, AI 질문·관계도, 토큰 원장, 공지와 이미지를 검토했습니다. 2026-11-30 후속 점검은 `969fa81`의 인증·메일·자원 점유 경로를 Festa_2026과 Likelion_SYU_SSO의 변경 이력 및 로컬 진단 결과와 대조했습니다. 프로젝트별 측정 환경과 NOSPO의 검증 범위는 [테스트 결과](#테스트-결과)에 기록했습니다.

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
| P4 | 인증·CPU·메모리 | Argon2id가 DB 잠금 밖에서 실행돼도 로그인·가입 급증 시 CPU·메모리와 요청 스레드를 점유 | 높음 · 코드 확인, 부하 측정 필요 |
| P5 | DB 연결·동시성 | 동일 회원 행이나 공유 IP의 요청 제한 행에 대기가 몰리면 다른 API도 연결 획득을 기다릴 수 있음 | 높음 · SSO에서 일부 재현, NOSPO 부하 측정 필요 |
| P6 | 이메일 지연 | 발송은 DB 트랜잭션 밖에서 진행되며, 순차 처리 중 느린 SMTP나 쿼터 초과가 메일 큐를 지연시킬 수 있음 | 높음 · 코드 확인, 큐 지연 측정 필요 |
| P7 | 전체 API 지연 | Tomcat 요청·예약 작업·DB 연결의 포화가 겹칠 때 인증 외 API의 꼬리 지연이 커질 수 있음 | 높음 · 병목 분리 측정 필요 |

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

### P4. 비밀번호 해싱 비용과 트랜잭션 경계

**이전 프로젝트에서 확인한 내용** · Likelion_SYU_SSO의 로컬 진단에서 BCrypt cost 10은 워밍업 5회 후 20회 측정 기준 p50 약 69ms, p95 약 75ms였습니다. 이후 `08b9387`에서 짧게 자격 증명을 읽고 트랜잭션 밖에서 BCrypt를 검증한 뒤, 쓰기 트랜잭션에서 잠금을 잡아 회원 상태와 검증한 해시가 그대로인지 재확인하도록 바꿨습니다. 로컬 BCrypt 측정값은 NOSPO의 Argon2id 처리 시간과 별개입니다. [SSO 진단 결과](https://github.com/GyoseungKu/Likelion_SYU_SSO/blob/6a55811/audit/performance-2026-09-22/README.md) · [SSO 로그인 변경](https://github.com/GyoseungKu/Likelion_SYU_SSO/commit/08b9387)

**NOSPO 현재 상태** · `Argon2PasswordEncoder` 설정은 솔트 16바이트, 출력 32바이트, 병렬도 1, 메모리 19,456 KiB, 반복 2회입니다. 로그인은 해시 조회 후 트랜잭션 밖에서 검증하며, 존재하지 않는 계정에도 더미 해시를 검사합니다. 검증 뒤 활성 회원과 자격 증명을 잠그고 해시가 그대로일 때 세션을 발급합니다. 가입·비밀번호 재설정·이메일 로그인 추가도 비밀번호 해시를 쓰기 트랜잭션 전에 계산합니다. 이 경계는 해싱 시간만큼 DB 연결이나 잠금을 보유하는 문제를 줄입니다. 동시 검증이 급증하면 Argon2id 전용 메모리와 CPU 사용량은 늘고, 동기 HTTP 처리는 결과가 나올 때까지 요청 스레드를 사용합니다. [해싱 설정](../modules/identity/adapter-integration/src/main/java/kr/nospo/identity/integration/JwtIdentityCrypto.java) · [로그인 서비스](../modules/identity/application/src/main/java/kr/nospo/identity/application/AuthService.java) · [잠금 SQL](../modules/identity/adapter-persistence/src/main/java/kr/nospo/identity/persistence/JdbcAccountStore.java) · [가입](../modules/account-lifecycle/application/src/main/java/kr/nospo/lifecycle/application/SignupService.java) · [재설정](../modules/identity/application/src/main/java/kr/nospo/identity/application/PasswordResetService.java) · [이메일 로그인 추가](../modules/identity/application/src/main/java/kr/nospo/identity/application/EmailLoginService.java)

**개선과 검증** · 해시 강도와 더미 검증을 유지하면서 먼저 로그인·가입의 동시 해싱 수, 검증 p95, CPU·GC·프로세스 메모리, 다른 API의 p95를 같은 시간축에 기록합니다. 필요하면 DB 잠금 전에 요청 경로나 해싱 작업에 동시 실행 상한을 적용하고, 상한에 도달한 요청은 무한 대기 없이 반환하도록 설계합니다. 트랜잭션을 시작한 뒤 실행 슬롯을 기다리는 구조는 피합니다. 로그인과 비밀번호 변경·탈퇴를 동시에 실행해 오래된 해시로 세션을 만들 수 없는지 확인합니다.

### P5. 급격한 사용자 증가와 Hikari 연결 풀 점유

**이전 프로젝트에서 확인한 내용** · SSO의 로컬 H2 실험에서 Hikari 연결 4개 중 하나가 동일 계정의 행 잠금을 잡고, 나머지 3개가 그 행을 기다리면서 풀을 채웠습니다. 그동안 무관한 중복 확인도 약 526ms 후 연결을 얻지 못했습니다. 서로 다른 계정을 사용한 대조군에서는 다른 계정의 작업과 중복 확인이 완료됐습니다. 별도 실험에서는 `afterCompletion`의 `REQUIRES_NEW` 감사 저장이 외부 연결이 반환되기 전에 추가 연결을 요청해 저장이 누락됐습니다. SSO는 로그인 트랜잭션이 자원을 반환한 뒤 감사 저장을 실행하게 변경했고 인스턴스별 풀 20개, 획득 제한 1초, 포화 관측을 설정했습니다. Festa 소스는 풀 상한을 50개로 설정합니다. 이 값과 시험 수치는 각각의 환경을 설명합니다. [SSO 동일 계정 재현](https://github.com/GyoseungKu/Likelion_SYU_SSO/blob/6a55811/audit/performance-2026-09-22/festa-load-followup.md) · [SSO 연결 관리 변경](https://github.com/GyoseungKu/Likelion_SYU_SSO/blob/08b9387/audit/performance-2026-09-22/connection-management.md) · [Festa 설정](https://github.com/GyoseungKu/Festa_2026/blob/4712eefeafabc7cd384cdc88da64b9a29bc2a2c0/src/main/resources/application.properties)

**NOSPO 현재 상태** · 저장소의 `application.properties`에는 Hikari 크기와 연결 획득 제한을 따로 지정하지 않습니다. 실제 값은 운영 환경에서 확인해야 합니다. 로그인은 IP와 이메일 기준의 DB 요청 제한을 순서대로 확인하고, 성공 시 짧은 쓰기 트랜잭션에서 회원·계정 행을 잠급니다. 같은 계정에 여러 요청이 들어오거나 프록시 뒤에서 다수 요청이 하나의 IP로 식별되면 같은 카운터 행 또는 회원 행을 기다릴 수 있습니다. `DatabaseGuard`는 카운터를 `REQUIRES_NEW`로 저장하지만 현재 로그인 경로에서는 세션 발급 트랜잭션 전에 호출합니다. 향후 바깥 트랜잭션에서 이를 부르는 호출자가 생기면 두 번째 연결이 필요한지 확인해야 합니다. [애플리케이션 설정](../src/main/resources/application.properties) · [로그인](../modules/identity/application/src/main/java/kr/nospo/identity/application/AuthService.java) · [DB 요청 제한](../modules/support/src/main/java/kr/nospo/support/DatabaseGuard.java)

**개선과 검증** · 실제 `maximumPoolSize`, `minimumIdle`, `connectionTimeout`과 MySQL 총 연결 예산을 먼저 수집합니다. `인스턴스 수 × 인스턴스별 풀 상한`에 다른 앱과 운영용 연결을 합쳐 판단합니다. 연결 획득 대기와 SQL·행 잠금 대기는 서로 다른 구간이므로 별도로 측정합니다. 같은 계정·서로 다른 계정·공유 IP·서로 다른 IP를 나눠 시험하고, 로그인과 함께 약관·도서·서재 조회의 지연과 성공률을 확인합니다. 포화가 재현되면 오래 걸리는 트랜잭션과 중첩 연결을 먼저 줄이고, 풀 설정 변경 전후 성공 처리량과 DB 대기를 비교합니다.

### P6. 이메일 큐 지연과 SMTP 장애의 격리

**이전 프로젝트에서 확인한 내용** · SSO의 로컬 시험은 트랜잭션 안에서 SMTP 발송을 대기시키자 연결 4개가 모두 점유되고 무관한 조회도 연결 획득에 실패함을 보여줬습니다. Festa는 SSO를 호출하는 API 중 메일 발송 관련 두 POST의 응답 대기 기본값만 5초에서 15초로 분리했습니다. Festa의 가입 환영·탈퇴 메일은 별도 제한된 실행 풀을 사용하고, SMTP 계정 전환은 명시적인 발송 한도 응답에서만 시도합니다. SSO도 발송 계정 전환을 적용했고 가입 환영 메일을 일시 비활성화할 수 있게 했습니다. [SSO SMTP 지연 재현](https://github.com/GyoseungKu/Likelion_SYU_SSO/blob/6a55811/audit/performance-2026-09-22/README.md) · [Festa 타임아웃 변경](https://github.com/GyoseungKu/Festa_2026/commit/6a1d577) · [Festa 메일 실행 풀](https://github.com/GyoseungKu/Festa_2026/blob/4712eefeafabc7cd384cdc88da64b9a29bc2a2c0/src/main/java/org/syu_likelion/Festa_2026/auth/WelcomeEmailConfig.java) · [Festa 계정 전환](https://github.com/GyoseungKu/Festa_2026/commit/475168c) · [SSO 메일 정책](https://github.com/GyoseungKu/Likelion_SYU_SSO/commit/598e414) · [SSO 환영 메일 제어](https://github.com/GyoseungKu/Likelion_SYU_SSO/commit/97c4475)

**NOSPO 현재 상태** · 발급 요청은 인증 데이터와 암호화된 메일 작업을 같은 트랜잭션에 저장하고 `202`로 접수 결과를 반환합니다. 워커는 짧은 트랜잭션으로 작업을 선점해 반환한 뒤 SMTP를 호출하고, 별도 트랜잭션에서 결과를 기록합니다. 따라서 SSO에서 관측한 SMTP 대기 중 DB 연결 보유와 경로가 다릅니다. NOSPO에서는 최대 20건을 한 번에 읽어 순차 처리하고, 현재 설정의 SMTP 연결·읽기·쓰기 제한은 각각 5초·10초·10초입니다. 각 제한은 메일 한 건의 전체 소요 시간과 별개입니다. SMTP가 느리면 다음 이메일과 같은 스케줄러의 예약 작업도 기다립니다. `202`는 접수, DB의 `ACCEPTED`는 SMTP 수락을 뜻합니다. 실제 받은편지함 도착에는 수신 서버 처리가 추가됩니다. [인증 발급](../modules/identity/application/src/main/java/kr/nospo/identity/application/EmailVerificationService.java) · [발송과 재시도](../modules/identity/application/src/main/java/kr/nospo/identity/application/EmailDeliveryService.java) · [선점과 상태 저장](../modules/identity/adapter-persistence/src/main/java/kr/nospo/identity/persistence/JdbcIdentityStore.java) · [SMTP 설정](../src/main/resources/application.properties)

**개선과 검증** · P2의 전용 실행 풀로 SMTP를 격리하고, 아웃박스를 대기열로 유지한 상태에서 워커 슬롯이 있는 만큼만 선점합니다. 발송 동시성은 공급자 제한에 맞추고, 가장 오래된 대기 시간·접수부터 SMTP 수락까지의 p95·재시도·만료·영구 실패를 집계합니다. 임대 만료, 종료·재시작, 수락 직후 상태 반영 실패도 재현합니다. DB 상태 갱신은 현재 임대 토큰을 확인합니다. SMTP 수락과 DB 저장 사이에 프로세스가 종료되면 임대 만료 뒤 발송이 재시도되어 수신자에게 중복 메일이 갈 수 있습니다. 계정 전환을 검토할 때는 명시적 쿼터 오류와 성공 여부가 불명확한 타임아웃을 다르게 처리합니다. 스테이징에서 느린 SMTP와 일시·영구 실패를 주입해 접수 API와 다른 예약 작업의 지연, 인증 기한 안의 발송률을 확인합니다.

### P7. Tomcat 요청 스레드와 전체 API 지연

**이전 프로젝트에서 확인한 내용** · Festa는 Tomcat 요청 스레드 상한을 400으로, SSO는 500으로 설정했습니다. SSO 문서는 CPU·DB 여유가 있는 경우에 효과를 기대하고, DB 잠금이나 해싱이 병목이면 스레드 증가가 더 많은 대기와 메모리 사용으로 이어질 수 있다고 설명합니다. Festa는 관리자 모니터링에서 Hikari active·idle·pending·max를 함께 조회합니다. [Festa Tomcat 설정 변경](https://github.com/GyoseungKu/Festa_2026/commit/b0fb6a2) · [SSO 스레드 설정과 검증 기준](https://github.com/GyoseungKu/Likelion_SYU_SSO/blob/416a808c630456c33d5eb22a10c97da34d460b59/audit/performance-2026-09-22/tomcat-500.md) · [Festa Hikari 관측](https://github.com/GyoseungKu/Festa_2026/blob/4712eefeafabc7cd384cdc88da64b9a29bc2a2c0/src/main/java/org/syu_likelion/Festa_2026/monitoring/SystemMonitoringService.java)

**NOSPO 현재 상태** · 로그인 해싱과 외부 도서 검색은 동기 요청 경로에 있습니다. 공용 풀에서 DB 연결을 기다리는 시간도 요청 처리를 지연시킬 수 있습니다. AI SSE 전송과 질문 생성 일부는 별도 가상 스레드를 사용하지만, 그 작업의 DB 조회는 같은 데이터소스를 사용합니다. SMTP는 HTTP 요청에서 분리돼 있고, 현재 기본 예약 스케줄러에서 다른 배치와 실행 지연을 공유합니다. Tomcat 요청 스레드, 스케줄러 스레드, Hikari 연결은 서로 다른 자원이며 각각 관측해야 합니다. [로그인](../modules/identity/application/src/main/java/kr/nospo/identity/application/AuthService.java) · [외부 도서 검색](../modules/book/adapter-integration/src/main/java/kr/nospo/book/integration/KakaoBookSearchProvider.java) · [AI 스트림](../modules/ai/adapter-web/src/main/java/kr/nospo/ai/web/AiQuestionStreams.java) · [AI 질문 워커](../modules/ai/adapter-worker/src/main/java/kr/nospo/ai/worker/AiQuestionWorker.java)

**개선과 검증** · 로그인과 가입이 급증할 때도 약관·서재 조회를 일정하게 보내 API별 성공 RPS, 오류율, p50·p95·p99를 수집합니다. 같은 시간축에 Tomcat busy/current/max, Hikari active/pending/acquire timeout과 연결 보유 시간, CPU·GC·메모리, DB 행 잠금, 메일 큐 나이와 스케줄 지연을 기록합니다. Actuator 의존성은 있으므로 운영에서 수집할 수 있는 지표와 접근 권한을 먼저 확인합니다. 요청은 많아지는데 성공 RPS가 정체되어 있으면 어떤 자원이 먼저 포화되는지 확인하고 해당 경로만 제한·격리합니다. 변경 전후 동일한 도착률과 계정 분포를 사용하고, 부하를 제거한 뒤 대기열과 API 지연이 평소 수준으로 돌아오는 시간도 비교합니다.

## AI 상용 운영 추가 점검

2026-12-01 기준 `main`의 `3d8662c`에서 사용자 증가, 외부 모델 장애, 재배포, 차감과 답변 품질을 검토했습니다. 아래 우선순위는 코드에서 확인한 동작과 운영에 필요한 검증을 근거로 합니다.

### 동시 연결·생성·공급자 한도

| 제한 | 현재 값과 의미 |
| --- | --- |
| 브라우저 SSE 연결 | **서버 인스턴스당 최대 64개**. 대기 중인 작업의 구독과 재연결도 슬롯을 사용합니다. 상한 도달 시 SSE 연결 요청이 `429`를 받으며, 접수된 작업은 독립적으로 계속 처리됩니다. [SSE 구현](../modules/ai/adapter-web/src/main/java/kr/nospo/ai/web/AiQuestionStreams.java) |
| 질문 실행 | **서버 인스턴스당 최대 2개**. 접수 API는 `202`를 돌려주고 작업을 DB에 저장합니다. 접수 후 180초가 작업 기한이므로 대기가 길수록 생성에 쓸 시간이 줄어듭니다. [질문 접수](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiQuestions.java) · [질문 워커](../modules/ai/adapter-worker/src/main/java/kr/nospo/ai/worker/AiQuestionWorker.java) |
| 관계도 실행 | 승인 Wiki의 인물·관계를 서버에서 가공하고, 예약 워커가 한 배치에서 최대 20건을 순차 처리합니다. 현재 구현은 OpenAI를 호출하지 않습니다. [관계도 생성](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiGraphs.java) · [관계도 큐](../modules/ai/adapter-persistence/src/main/java/kr/nospo/ai/persistence/JdbcAiGraphStore.java) |
| OpenAI 사용량 | 실제 프로젝트와 모델의 요청량·토큰량 한도를 확인해야 합니다. 같은 프로젝트의 키를 여러 개 만들어도 공용 한도는 그대로 적용됩니다. 실제 운영 프로젝트의 RPM·TPM 값은 이번 점검에서 확인하지 않았습니다. [OpenAI 한도](https://developers.openai.com/api/docs/guides/rate-limits) |

예를 들어 질문 한 건이 워커 슬롯을 평균 10초 사용하면, 두 슬롯의 단순 계산상 상한은 서버 한 대당 분당 12건입니다. 스케줄러 간격·DB 처리·공급자 제한·긴 응답을 반영하면 실제 성공 처리량은 이보다 낮을 수 있습니다. 운영에서는 큐 대기 p95와 완료율을 함께 봐야 합니다.

### 출시 전에 확인할 사항

| 우선순위 | 확인한 문제 | 대응과 검증 기준 |
| --- | --- | --- |
| 높음 | **큐가 차도 계속 접수됩니다.** 동일 대화의 중복 실행은 제한하지만 새 대화를 포함한 회원 전체 대기 상한과 전역 큐 상한이 없습니다. 접수 후 오래 기다리면 생성 시작 전에도 만료될 수 있고, 그동안 토큰이 예약됩니다. | 회원별·전체 대기 상한과 최대 허용 큐 지연을 정하고, 용량이 부족하면 예약 전에 거절합니다. 접수율·큐 나이·실행 전 만료율을 확인합니다. [질문 접수](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiQuestions.java) |
| 높음 | **외부 장애와 사용량 한도를 한 오류로 처리합니다.** 어댑터는 비정상 HTTP 응답에서 상태·제한 헤더를 보존하지 않고 워커는 일반 생성 실패로 처리합니다. 앱 토큰 한 개 차감과 외부 모델의 실제 사용량·과금도 서로 다른 지표입니다. | 한도·잔액/인증·일시 장애를 구분하고, 일시 장애만 작업 기한과 제한 헤더를 지키며 재시도합니다. 답변 일부를 보낸 경우 중복 답변·외부 비용을 고려해 자동 재시도 여부를 별도로 정합니다. 모델별 입력·출력 토큰, 공급자 오류, 예산 알림과 중단 동작을 검증합니다. [OpenAI 어댑터](../modules/ai/adapter-integration/src/main/java/kr/nospo/ai/integration/OpenAiAnswerProvider.java) · [토큰 정산](../modules/credit/application/src/main/java/kr/nospo/credit/application/AiCreditService.java) · [OpenAI 응답 헤더](https://developers.openai.com/api/docs/guides/rate-limits) |
| 높음 | **재배포로 실행 중인 질문이 끊기면 현재 워커는 그 질문을 이어받지 않습니다.** `RUNNING`은 다시 선점하지 않으며, 워커가 돌아오면 기한을 지난 작업을 실패로 정리합니다. 작업 종료 전 영구 장애가 나면 예약 해제도 지연됩니다. 중간에 저장된 답변은 일부 실패에서 재연결 시 보일 수 있습니다. | 재배포 시 새 작업 선점을 멈추고 진행 작업을 정리합니다. 재처리는 임대와 기존 워커의 늦은 쓰기를 막는 조건을 함께 설계합니다. 워커 강제 종료 전후 DB 결과·원장·예약을 대조하고, 프론트는 실패한 부분 답변을 완료로 표시하지 않습니다. [질문 워커](../modules/ai/adapter-worker/src/main/java/kr/nospo/ai/worker/AiQuestionWorker.java) · [선점·만료·델타 SQL](../modules/ai/adapter-persistence/src/main/java/kr/nospo/ai/persistence/JdbcAiQuestionStore.java) |
| 높음 | **연결 수를 올리면 DB와 프록시 부담도 증가합니다.** 현재 SSE는 350ms 간격으로 상태를 확인하고 응답 조각마다 접근 범위를 다시 조회합니다. 생성 워커도 조각마다 회원 행을 잠그고 DB에 저장합니다. | 회원별 연결 상한과 중복 구독 제한을 적용합니다. DB 저장을 묶고 연결/이벤트당 조회 수를 측정합니다. SSE가 막히면 같은 `jobId`의 상태와 저장 결과로 전환해 새 질문이 중복 접수되지 않도록 합니다. 프록시 버퍼링·유휴 타임아웃·재연결을 실제 배포 환경에서 확인합니다. [SSE](../modules/ai/adapter-web/src/main/java/kr/nospo/ai/web/AiQuestionStreams.java) · [델타 저장](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiQuestions.java) · [작업 조회](../modules/ai/adapter-web/src/main/java/kr/nospo/ai/web/AiQuestionController.java) |
| 높음 | **권한·답변 품질·차감 기준을 사용자에게 설명할 수 있어야 합니다.** 진도가 낮아져 결과를 볼 수 없어도 작업은 차감될 수 있습니다. 승인 근거가 비어 있으면 모델을 호출하지 않고 안내문을 내지만 현재는 성공으로 처리해 1토큰을 차감합니다. 출처 검증은 승인 범위의 UUID를 골라내며 답변 내용이 출처에 의해 뒷받침되는지 검증하지 않습니다. | 실행·정산 시 진도와 서재 상태를 재확인합니다. 근거 없음·중도 실패·성공의 표시와 차감 정책을 결정합니다. 다른 회원의 결과, 권한 변경, 근거 부족, 허용 범위 밖 내용을 포함하는 답변을 회귀 테스트합니다. [질문 생성·정산·출처](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiQuestions.java) |
| 중간 | **큰 Wiki의 질문·관계도 요청이 차단될 수 있습니다.** 전체 공개 스냅샷이 60,000바이트를 넘으면 접수에서 `503`이 반환됩니다. 질문은 이전 대화 최대 10쌍도 함께 보내므로 스냅샷 자체의 바이트 상한으로 전체 OpenAI 토큰 비용을 제어하기 어렵습니다. | 현재 진도 안에서 질문에 필요한 근거·최근 대화만 선별하고, 전체 입력을 토큰 단위로 제한합니다. 큰 위키와 긴 대화에서 응답률·사용량·근거 정확도를 측정합니다. [질문·관계도 서비스](../modules/ai/application/src/main/java/kr/nospo/ai/application/AiQuestions.java) · [대화 이력 SQL](../modules/ai/adapter-persistence/src/main/java/kr/nospo/ai/persistence/JdbcAiQuestionStore.java) |
| 상용 배포 전 확인 | **외부 전송 범위와 보존을 확인해야 합니다.** 질문·일부 대화 이력·승인 위키 문맥을 OpenAI로 전송하며 API 요청에는 `store=false`를 설정합니다. OpenAI의 악용 모니터링 데이터 보존은 이 요청 필드와 별도입니다. | 운영·개발 프로젝트 키를 분리하고, 전송 데이터·제공자 보존 설정·NOSPO 대화 삭제 정책을 확인합니다. 원문 질문·답변과 인증 키를 운영 로그에 남기지 않으며, 공급자 요청 ID와 집계 지표로 장애를 추적합니다. [요청 구성](../modules/ai/adapter-integration/src/main/java/kr/nospo/ai/integration/OpenAiAnswerProvider.java) · [OpenAI 데이터 보존](https://developers.openai.com/api/docs/guides/your-data) |

초기에는 큐 포화 시 접수 제한, 실패 시 정산 복구, SSE 대체 조회를 먼저 마련합니다. 이후 스테이징에서 다계정 동시 질문, 큰 위키, 공급자 429·5xx, 워커 강제 종료를 각각 실행하고 접수→실행 대기·첫 답변 조각·최종 완료의 p95, Hikari 대기, 모델 사용량, 예약 잔류·중복 차감을 함께 관측합니다. 서버를 늘리기 전 여러 인스턴스가 같은 프로젝트 한도를 공유하도록 호출량을 조절합니다.

이번 점검에서 `AiCreditsAndQuestionsTests` 6개와 `WikiBookAiIntegrationTests` 1개가 통과했습니다. H2와 모의 OpenAI 응답을 사용했습니다. 운영 공급자 한도와 실제 최대 처리량은 스테이징 검증 항목입니다.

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

### 최초 점검에서 실행한 테스트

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

### 후속 점검에서 대조한 결과와 NOSPO 부하 시나리오

2026-11-30 후속 점검에서는 두 저장소의 기록과 NOSPO 코드를 대조했습니다. SSO의 연결 4개 포화와 BCrypt 시간은 H2·모의 SMTP를 이용한 로컬 진단이며, Festa의 100 VU 사례는 SSO 후속 보고서에 인용된 과거 관측입니다. NOSPO의 테스트 736개는 위 최초 기능 회귀 결과입니다. 이번 문서 보강에서는 테스트와 운영 부하 시험을 새로 실행하지 않았습니다. [SSO 진단 환경](https://github.com/GyoseungKu/Likelion_SYU_SSO/blob/6a55811/audit/performance-2026-09-22/README.md) · [Festa 100 VU 사례의 검증 범위](https://github.com/GyoseungKu/Likelion_SYU_SSO/blob/6a55811/audit/performance-2026-09-22/festa-load-followup.md)

| 시나리오 | 비교 및 관측 항목 | 확인 기준 |
| --- | --- | --- |
| 로그인 급증 | 같은 계정과 다계정을 분리하고, 여러 IP와 프록시 뒤 공유 IP 조건을 비교. 해싱 시간, CPU, DB 연결 획득·보유 시간, 카운터와 회원 행 잠금 대기 수집 | 지연이 시작되는 자원을 식별하고, 비밀번호 변경·탈퇴와 동시에 이전 해시로 접근할 수 없는지 확인 |
| 메일 지연·실패 | 모의 SMTP에 정상 지연·느린 응답·일시 실패·영구 실패를 주입. 요청 `202`, 큐 대기, SMTP 수락, 예약 작업의 시작 시간을 각각 기록 | SMTP가 느려도 접수 API와 무관한 기능이 유지되고, 만료·재시도·임대 회수 규칙이 동작하는지 확인 |
| 전체 API 혼합 부하 | 도서·약관·서재 조회를 고정 비율로 보내면서 로그인·가입·AI 요청을 단계적으로 올리고 다시 줄임. Tomcat·Hikari·스케줄러 지표와 API별 꼬리 지연을 함께 기록 | 성공 RPS, 무관한 조회의 오류율과 p95·p99, 부하 제거 후 회복 시간의 변경 전후 차이 확인 |

### 별도 환경에서 확인할 항목

| 환경 | 검증 범위와 기준 |
| --- | --- |
| MySQL 8.4 | Docker를 사용할 수 있는 환경에서 `sh gradlew :test --tests '*MySql*Tests'`를 실행합니다. 삭제 워커 중복 실행·임대 회수, 복구와 삭제의 경계, 재동의·카카오 가입의 행 잠금, 통합 마이그레이션을 확인합니다. 앞선 점검의 로컬 MySQL 초기화는 실패했고, 이번 전체 실행에는 MySQL 전용 테스트를 포함하지 않았습니다. [MySQL 삭제 테스트](../src/test/java/kr/nospo/nospo_backend/MySqlPurgeTests.java) · [MySQL 약관 경합 테스트](../src/test/java/kr/nospo/nospo_backend/MySqlConsentHistoryTests.java) · [MySQL 통합 테스트](../src/integrationWikiTest/java/kr/nospo/nospo_backend/wiki/MySqlWikiBookAiIntegrationTests.java) |
| 브라우저·프록시·다중 서버 | 두 탭 재발급, 허용 Origin과 HTTPS 쿠키, `ETag` 노출, SSE 재연결·버퍼링, 인스턴스 간 카카오 커서를 실제 배포 흐름에서 확인합니다. |
| 스테이징 부하 | 수정 전후 동일 데이터로 요청량·활성 SSE·스냅샷 크기·큐 부하를 바꿉니다. p95, 요청당 쿼리, Hikari 풀 대기, 큐 지연, 예약 해제 및 중복 정산 수를 기록합니다. 이번 점검에서는 부하 수치를 측정하지 않았습니다. |
| 운영 설정과 보안 도구 | 삭제 워커 활성화와 적체, OAuth 콜백·CORS·쿠키 설정, Swagger 공개 범위를 배포 환경에서 확인합니다. 실제 외부 GPT·카카오 실계정 호출, 배포 인프라 점검, 의존성 CVE 스캔은 이번 리포지토리 회귀 테스트 범위 밖입니다. |
