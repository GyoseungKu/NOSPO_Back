# NOSPO Back-End

NOSPO의 Spring Boot API 서버입니다. 회원이 도서를 서재에 등록하고 독서 진도를 관리합니다. 같은 판본의 승인 Wiki를 읽은 범위까지 열람하고, 그 범위에서 AI 질문과 관계도를 사용할 수 있습니다.

- [프론트엔드 연동 가이드](docs/Frontend_Integration_Guide.md)
- [보안·동시성·성능 점검 보고서](docs/NOSPO_Security_Concurrency_Performance_Review.md)
- [기능·API 명세 v2.1](docs/NOSPO_Function_API_v2.1.md)
- [API 요약표](docs/NOSPO_API_Summary.xlsx)
- [모듈 구조](docs/NOSPO_Multi_Module_Study_Guide.md)

## 로컬 실행

Java 21과 MySQL 8.4가 필요합니다. MySQL에 로컬용 빈 데이터베이스를 만들고, 아래 변수를 프로젝트 루트의 Git 제외 파일 `env.properties` 또는 OS 환경변수로 설정합니다. `env.properties`에는 `KEY=value` 형식을 사용합니다.

| 설정 | 용도 |
| --- | --- |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | MySQL 접속. 예시 URL은 `jdbc:mysql://localhost:3306/nospo?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true` |
| `AUTH_ENCRYPTION_KEY`, `AUTH_HMAC_KEY`, `AUTH_JWT_KEY` | 각각 별도로 생성한 32바이트 난수의 Base64 값. 재시작 후에도 같은 키를 사용 |
| `AUTH_ALLOWED_ORIGINS` | 실제 프론트 Origin을 쉼표로 구분. 로컬 예시는 `http://localhost:5173` |
| `AUTH_EMAIL_CONFIRM_URL` | 이메일 인증용 프론트 페이지. 배포 예시는 `https://nospo.cloud/auth/email-confirm`. query·fragment 없이 설정 |
| `AUTH_SECURE_COOKIE` | HTTPS는 `true`. 로컬 HTTP에 한해 `false` |
| `KAKAO_REDIRECT_URI`, `KAKAO_FRONTEND_CALLBACK`, `KAKAO_RETURN_PATHS` | 백엔드 `/api/v1/auth/kakao/callback`의 전체 URL, 프론트 콜백 URL, 쉼표로 구분한 허용 상대 경로. 로컬 HTTP 콜백은 루프백 주소와 `AUTH_SECURE_COOKIE=false` 필요 |
| `KAKAO_CLIENT_ID`, `KAKAO_CLIENT_SECRET` | 카카오 로그인에 사용하는 REST API 키와 Secret. 책 검색은 동일 REST API 키 사용 |
| `SMTP_HOST`, `SMTP_PORT`, `SMTP_USERNAME`, `SMTP_PASSWORD`, `MAIL_FROM` | 메일 전송 설정. 로컬 메일 서버를 쓴다면 호스트와 포트를 직접 지정 |
| `SMTP_AUTH`, `SMTP_STARTTLS`, `SMTP_STARTTLS_REQUIRED`, `MAIL_WORKER_ENABLED` | SMTP 인증·TLS와 메일 발송 워커 설정 |
| `OPENAI_API_KEY`, `OPENAI_MODEL` | AI 질문과 관계도 근거 보강에 사용. 모델 기본값은 `gpt-5-mini`. Wiki와 기본 관계도는 키 없이 사용 가능 |
| `R2_ENABLED`, `R2_ENDPOINT`, `R2_REGION` | R2 연결 활성화(`true`), Cloudflare S3 API HTTPS 주소, 리전(기본값 `auto`) |
| `R2_ACCESS_KEY`, `R2_SECRET_KEY` | R2 버킷에 접근하는 S3 API 자격 증명. 서버 환경 또는 Git에서 제외된 `env.properties`에 설정 |
| `R2_BUCKET`, `R2_BASE_URL` | 이미지 버킷과 그 버킷에 연결된 HTTPS CDN 도메인 |
| `R2_PRIVATE_IMAGE_KEY` | 위키·프로필·공지 이미지 암호화 키. 무작위 32바이트를 Base64로 인코딩해서 설정하고 운영 인스턴스가 같은 키를 사용하도록 관리 |

키 생성 예시입니다. 각 키에 대해 별도로 실행합니다.

```sh
openssl rand -base64 32
sh gradlew bootRun
```

Windows에서는 `gradlew.bat bootRun`을 사용합니다. 기본 포트는 8080입니다. Flyway가 스키마를 적용합니다. V20은 이미지 객체 키와 삭제 대기열을 추가하고, V21은 AI 질문과 관계도의 위키 데이터 저장 컬럼을 확장합니다.

### R2 이미지 업로드

- 관리자 Bearer 토큰으로 `PUT /api/v1/admin/books/{bookId}/cover`를 호출합니다. `multipart/form-data`의 `image`에 5 MiB 이하의 정적 JPEG, PNG 또는 WebP 한 장을 넣습니다. 서버는 PNG로 재인코딩하고 공개 CDN에서 응답을 확인한 뒤 `data.coverUrl`을 저장하고 반환합니다. 같은 필드가 도서 상세, 서재, 홈 응답에 제공됩니다.
- 공개 표지는 `book-covers/{bookId}/{sha256}.png`에 저장하고 `R2_BASE_URL`로 제공합니다. 위키·프로필·공지 이미지는 같은 버킷의 `private/wiki/`, `private/profiles/`, `private/notices/`에 각각 임의 UUID 파일명으로 저장합니다.
- 비공개 이미지 객체는 AES-256-GCM으로 암호화합니다. 조회는 기존 API 권한을 확인한 뒤 서버에서 복호화해 반환합니다. `R2_ENABLED=false` 환경과 이전에 DB에 저장한 이미지는 DB 저장본을 사용합니다. 운영에서는 기존 객체 복호화를 위해 이미지 키를 백업합니다. R2 이미지의 삭제는 백그라운드에서 재시도하며, 탈퇴한 프로필은 복구 기간 동안 보관합니다.

첫 가입 전에 관리자 약관 API나 운영용 초기 마이그레이션을 통해 승인된 **필수 SERVICE·PRIVACY 약관**을 발행해야 합니다. 관리자 API는 이미 활성화된 관리자 계정이 필요합니다. 현행 약관이 없으면 가입은 `503 TERMS_NOT_CONFIGURED`를 반환합니다.

## 배포 주소

운영 배포에서 사용할 API 기본 주소는 `https://api.nospo.cloud/api/v1`입니다. 운영 환경에 아래 값을 적용합니다.

```properties
AUTH_ALLOWED_ORIGINS=https://api.nospo.cloud,https://nospo.cloud,https://www.nospo.cloud,https://dev.nospo.cloud
AUTH_EMAIL_CONFIRM_URL=https://nospo.cloud/auth/email-confirm
AUTH_SECURE_COOKIE=true
KAKAO_REDIRECT_URI=https://api.nospo.cloud/api/v1/auth/kakao/callback
KAKAO_FRONTEND_CALLBACK=https://www.nospo.cloud/auth/kakao/callback
```

카카오 개발자 콘솔에도 `KAKAO_REDIRECT_URI`를 정확히 등록합니다. 프록시에서 HTTPS를 종료하고 HTTP로 전달한다면 `SERVER_FORWARD_HEADERS_STRATEGY=framework`를 운영 환경에 설정해 백엔드가 콜백의 공개 URL을 `https://api.nospo.cloud`로 인식하도록 합니다. 전달 헤더는 신뢰하는 프록시에서 외부 입력을 덮어쓰고, 백엔드에는 해당 프록시를 통해서만 접근하도록 구성합니다. [인증 운영 설정](docs/Auth_API_Implementation.md#환경변수와-운영-설정)

## API 문서

- [Swagger UI](http://localhost:8080/swagger-ui.html)에서 **현재 서버**를 선택하고, 인증이 필요한 API는 **Authorize**에 액세스 토큰을 입력합니다.
- 배포 후에는 [운영 Swagger UI](https://api.nospo.cloud/swagger-ui.html)에서 확인합니다.
- Swagger에서 쓰기 요청이 `403 ORIGIN_NOT_ALLOWED`를 반환하면 `AUTH_ALLOWED_ORIGINS`에 브라우저 주소의 Origin을 추가하고 백엔드를 재시작합니다. `http://localhost:8080`과 `http://127.0.0.1:8080`은 각각 추가해야 하며, 이 주소들은 로컬 실행 설정에 사용합니다.
- [OpenAPI JSON](http://localhost:8080/v3/api-docs)을 도구에 가져올 수 있습니다.
- API 기본 경로는 `/api/v1`입니다. 본인·관리자 요청은 `Authorization: Bearer <accessToken>`을 사용합니다.

## 기능과 API

표의 경로에는 `/api/v1`을 붙입니다. 전체 필드·상태 코드·요청 모델은 기능·API 명세와 실행 중인 OpenAPI에서 확인할 수 있습니다.

| 기능 | 대표 API | 구현 범위 |
| --- | --- | --- |
| 인증·회원가입 | `POST /auth/login`, `POST /auth/token/refresh`, `POST /auth/signup`, `GET /auth/kakao/authorize`, `POST /auth/kakao/exchange` | 이메일 인증 가입, 카카오 OAuth, 재인증, 이메일·카카오 로그인 수단 추가, 비밀번호 재설정. [인증 계약](docs/Auth_API_Implementation.md) |
| 내 정보·탈퇴 | `GET /me`, `GET /me/profile-image`, `GET /me/withdrawal-info`, `POST /me/withdrawal` | 닉네임·연락처·이메일·비밀번호·프로필 관리, 탈퇴 및 복구. [프로필](docs/Member_Profile_API_Implementation.md) · [탈퇴](docs/Withdrawal_API_Implementation.md) · [복구](docs/Recovery_API_Implementation.md) |
| 약관·재동의 | `GET /terms`, `GET /me/consents/pending`, `POST /me/consents`, `/admin/terms/versions` | 가입 약관 조회, 동의 이력과 필수 재동의, 관리자 약관 초안 등록·조회·시행 설정 |
| 도서·서재 | `GET /books/search`, `GET /books/{bookId}`, `GET /books/{bookId}/structure`, `/me/shelf` | 제목·저자·ISBN 검색, 판본 상세, 웹소설 회차, 최근 검색, 서재 추가·삭제. 검색 결과를 등록한 뒤에는 응답의 영구 `data.book.bookId`를 사용. [Book 개발 문서](docs/NOSPO_Book_Development.md) |
| 독서 진도·통계 | `GET/PATCH /me/shelf/{bookId}/progress`, `GET /me/reading/records`, `GET /me/reading/current`, `GET /me/reading/summary`, `GET /me/reading/calendar` | 진도 갱신, 기록, 현재 읽는 책, 기간 통계와 월별 캘린더. 일반 도서는 `PAGE`, 웹소설은 `EPISODE`. 통계는 최고 진도 증가분을 집계 |
| Wiki 조회·편집 | `GET /books/{bookId}/wiki`, `/wiki/drafts`, `/wiki/assets/{assetId}` | 현재 진도 안의 승인된 인물·단체·프로필·항목·관계·이미지 조회. 본인 초안 저장과 수정 |
| Wiki 검수 | `POST /wiki/drafts/{draftId}/submissions`, `GET /me/wiki/submissions`, `/admin/wiki/submissions` | 제출본 고정, 관리자 비교·승인·수정 요청·반려, 재작성, 활동 이력과 검수 요약. 승인 시 공개 버전과 지정 보상을 함께 확정 |
| AI 질문·관계도 | `POST /ai/questions`, `POST /ai/graphs`, `GET /ai/jobs/{jobId}`, `GET /ai/questions/{questionId}/events` | 승인 Wiki 범위에서 질문, 스트리밍, 대화 이력, 관계도 생성·재생성 및 결과 조회. [AI 구현 문서](docs/AI_Credit_API_Implementation.md) |
| AI 토큰 | `GET /ai/credit-policy`, `GET /me/ai/credits`, `GET /me/ai/credit-transactions`, `/admin/members/{memberId}/ai/*` | 가입 5개 지급. 질문·관계도는 1개 예약 후 성공 시 차감. 거래 이력, 관리자 지급·회수·전액 환불, Wiki 승인 보상 |
| 공지 | `GET /notices`, `GET /notices/{noticeId}`, `/admin/notices` | 게시 공지 조회, 관리자 등록·수정·삭제·이미지 업로드. 관리자 쓰기는 Bearer 인증과 전용 CSRF 토큰 사용. [공지 연동 문서](docs/NOSPO_Notice_Development.md) |

### 공통 연동 계약

- 본인·관리자 API는 `Authorization: Bearer <accessToken>`을 사용합니다. 브라우저가 HttpOnly Refresh 쿠키를 처리합니다.
- 진도와 Wiki 편집은 서버의 최근 `ETag`를 `If-Match`로 보냅니다. 가입, 계정 연결 완료, Wiki 제출·결정, AI 생성, 토큰 조정·환불에는 요청별 UUID `Idempotency-Key`를 사용합니다.
- 독서 진도의 `currentPosition`이 Wiki·AI의 공개 상한입니다. 예전에 생성한 결과도 현재 진도가 낮아지면 조회 범위가 제한됩니다.
- 목록은 `items`, `nextCursor`, `hasNext`로 페이지를 이어갑니다. 인증, 요청 예제, 화면별 예외 처리는 [프론트엔드 연동 가이드](docs/Frontend_Integration_Guide.md)에 있습니다.

### v2.1과 현재 구현의 차이

- 탈퇴 안내는 현재 서비스 정책에 따라 `recoverable: true`를 반환합니다. 현재 서버는 30일 동안 복구할 수 있고, v2.1 문서에는 복구 없는 삭제가 기재돼 있습니다.
- v2.1 표에 없는 구현 경로는 프로필 이미지 조회, 관리자 공지 이미지 업로드, 계정 복구 3개입니다. 실제 경로와 호출 조건은 [프론트엔드 연동 가이드](docs/Frontend_Integration_Guide.md)에 정리돼 있습니다.
- Wiki 초안 목록은 최근 수정 시각순으로 표시합니다. 명세의 공통 기본 정렬은 생성 시각순입니다.

### AI 로컬 샘플

실제 데이터로 검증할 때는 기본 프로필에서 Book의 영구 판본, 독서 진도와 승인 Wiki를 사용합니다. 샘플만 실행할 때는 로컬 DB에서 `ai-local` 프로필을 사용합니다.

```sh
sh gradlew bootRun --args='--spring.profiles.active=ai-local'
```

샘플 도서 ID는 `00000000-0000-0000-0000-000000000101`이고 현재 진도는 40화입니다. `POST /api/v1/ai/questions`에 `{"bookId":"00000000-0000-0000-0000-000000000101","position":{"unit":"EPISODE","value":10},"question":"하린은 누구인가요?"}`를 보낼 수 있습니다. 실제 키를 사용하면 외부 API 호출 비용이 발생할 수 있습니다.

## 테스트

```sh
# MySQL 전용 테스트를 제외하고 회귀 실행
sh gradlew test -PskipMysql

# Docker를 실행한 뒤 MySQL Testcontainers까지 포함
sh gradlew test bootJar

# Swagger와 주요 API 선별 검증
sh gradlew :test --tests '*SwaggerUiTests' --tests '*AdminTermsApiTests' --tests '*WikiDraftApiTests' --tests '*AiCreditsAndQuestionsTests'
```

Docker를 사용할 수 없는 환경에서 기본 `test`를 실행하면 MySQL Testcontainers 테스트는 건너뜁니다. MySQL 검증이 필요한 배포 전에는 Docker를 실행한 상태에서 해당 테스트가 실제로 수행됐는지 리포트에서 확인합니다.

별도의 빈 MySQL에서 Book·Wiki·AI 통합을 검증하려면 `NOSPO_WIKI_TEST_MYSQL_URL`, `NOSPO_WIKI_TEST_MYSQL_USER`, `NOSPO_WIKI_TEST_MYSQL_PASSWORD`를 설정하고 `sh gradlew :test --tests 'kr.nospo.nospo_backend.wiki.WikiBookAiIntegrationTests'`를 실행합니다. 이 테스트는 마이그레이션을 적용하고 테스트 데이터를 씁니다. 질문과 메일 테스트는 대체 응답을 사용합니다.
