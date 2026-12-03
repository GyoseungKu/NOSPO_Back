# NOSPO 프론트엔드 연동 가이드

로그인부터 서재·Wiki·AI·관리자 화면까지 연동 순서를 설명합니다. 전체 요청·응답은 [기능·API 명세 v2.1](NOSPO_Function_API_v2.1.md)과 실행 중인 백엔드의 `/v3/api-docs`에서 확인합니다. 아래 경로의 공통 접두사는 `/api/v1`입니다.

## API 주소와 인증

| 항목 | 브라우저에서 처리할 내용 |
| --- | --- |
| API 주소 | 운영 `https://api.nospo.cloud/api/v1`, 로컬 `http://localhost:8080/api/v1`을 사용합니다. 아래 `requestJson` 예제의 `apiOrigin`에는 `/api/v1` 앞의 주소를 전달합니다. |
| Swagger | 백엔드의 `/swagger-ui.html`을 열고 **현재 서버**를 선택합니다. **Authorize**에 액세스 토큰을 입력합니다. |
| Bearer | 본인·관리자 API에 `Authorization: Bearer <accessToken>`을 보냅니다. |
| 쿠키 | 로그인·가입·재발급·로그아웃·OAuth 교환과 관리자 공지 요청에 `credentials: "include"`를 사용합니다. |
| CORS | `https://nospo.cloud`, `https://www.nospo.cloud`, `https://dev.nospo.cloud`를 백엔드 `AUTH_ALLOWED_ORIGINS`에 등록합니다. API 서버에서 Swagger를 실행하려면 `https://api.nospo.cloud`도 포함합니다. |
| 파일 | 프로필·위키·공지 이미지의 multipart 필드명은 `file`입니다. 관리자 도서 표지 업로드는 `image`를 사용합니다. `FormData`는 브라우저가 boundary를 포함한 `Content-Type`을 설정합니다. |

Access 토큰은 15분 유효합니다. Refresh 쿠키는 HttpOnly이고 `SameSite=Lax`, `Path=/api/v1/auth`를 사용합니다. 프론트와 API가 서로 다른 사이트에 있다면 CORS가 허용돼도 쿠키 전송이 제한될 수 있습니다. 쿠키가 필요한 운영 흐름은 동일 사이트 주소나 프론트의 동일 출처 API 프록시로 연결하고, 실제 브라우저에서 로그인 후 재발급을 확인합니다. [인증 구현 계약](Auth_API_Implementation.md)

### 공통 응답과 오류

JSON 성공 응답은 `{ data, meta }`이고, 실패는 `{ error: { code, message, details }, meta }`입니다. `meta.requestId`는 오류 문의나 서버 로그 대조에 사용합니다. `204`는 빈 본문, OAuth 이동은 `302`, 이미지는 바이트, SSE는 `text/event-stream`으로 처리합니다. 프록시나 CORS 단계에서는 공통 JSON 없이 실패할 수 있습니다.

```ts
export async function requestJson<T>(
  apiOrigin: string,
  path: string,
  init: RequestInit = {},
  accessToken?: string,
) {
  const headers = new Headers(init.headers);
  if (accessToken) headers.set("Authorization", `Bearer ${accessToken}`);

  const response = await fetch(new URL(`/api/v1${path}`, apiOrigin), {
    ...init,
    headers,
    credentials: init.credentials ?? "include",
  });
  const isJson = response.headers.get("Content-Type")?.includes("application/json");
  const body = response.status !== 204 && isJson
    ? await response.json().catch(() => undefined)
    : undefined;

  if (!response.ok) {
    throw {
      status: response.status,
      code: body?.error?.code,
      details: body?.error?.details,
      requestId: body?.meta?.requestId,
      retryAfter: response.headers.get("Retry-After"),
    };
  }

  return { data: body?.data as T | undefined, etag: response.headers.get("ETag") };
}
```

`path`에는 `/me`, `/ai/questions`처럼 접두사 뒷부분을 전달합니다. JSON 본문은 호출부에서 `JSON.stringify`와 `Content-Type: application/json`을 지정합니다. 이미지와 SSE에는 전용 처리기를 사용합니다.

| 응답 | 화면 처리 |
| --- | --- |
| `401` | 인증이 필요한 요청에서 `POST /auth/token/refresh`를 한 번 시도합니다. 동시 401 요청은 같은 재발급을 기다리게 합니다. 재발급도 실패하면 인증 상태를 지우고 로그인 화면으로 이동합니다. |
| `403 TERMS_RECONSENT_REQUIRED` | `GET /me/consents/pending`으로 대상 약관을 읽고 `POST /me/consents`로 동의합니다. |
| `403 SHELF_REQUIRED` / `SPOILER_SCOPE_EXCEEDED` | 서재와 현재 진도를 다시 확인하고 범위를 벗어난 결과를 화면에서 숨깁니다. |
| `404 RESOURCE_NOT_FOUND` | 목록을 갱신합니다. 카카오 검색 임시 ID로 서재 등록 중이었다면 재검색을 안내합니다. |
| `409 IDEMPOTENCY_CONFLICT` | 처음 전송한 본문을 확인합니다. 내용을 바꿔 다시 제출할 때는 새 키를 사용합니다. |
| `412 VERSION_MISMATCH` / `428 PRECONDITION_REQUIRED` | 상세 GET으로 최신 본문과 `ETag`를 받고 사용자 변경을 재적용합니다. |
| `422` | `error.code`와 `details`를 보고 입력 오류를 표시합니다. |
| `429 RATE_LIMITED` | `Retry-After`를 읽을 수 있으면 그 시간만큼 기다립니다. 인증 발송 화면에서는 발송 성공 응답의 `resendAvailableAt`도 사용합니다. |
| `503 BOOK_PROVIDER_UNAVAILABLE` / `AI_UNAVAILABLE` | 외부 서비스 또는 AI 기능을 사용할 수 없는 상태를 표시합니다. |

목록은 서버의 `nextCursor`를 그대로 전달합니다. 필터·정렬·계정이 바뀌면 목록과 커서를 함께 초기화합니다. 독서 통계는 `Asia/Seoul` 기준입니다. 기간 날짜는 `YYYY-MM-DD`, 월은 `YYYY-MM`을 씁니다.

### 멱등성 키와 ETag

- `Idempotency-Key`는 논리 요청마다 `crypto.randomUUID()`로 생성합니다. 네트워크 오류로 동일한 본문을 재전송할 때 같은 키를 사용합니다. 새 질문이나 내용을 바꾼 제출에는 새 키를 발급합니다.
- 이메일·카카오 가입, 로그인 수단 연결 완료, 탈퇴, Wiki 제출·관리자 결정, AI 질문·관계도 생성, 관리자 토큰 조정·환불에 UUID 요청 키를 사용합니다.
- 진도와 Wiki 쓰기는 최근 GET 또는 변경 응답의 `ETag`를 따옴표째 `If-Match`에 넣습니다. 한 Wiki 초안의 하위 편집 요청은 순차 실행합니다.

## 계정과 메인 화면

### 이메일 가입과 비밀번호 재설정

1. `GET /terms`로 가입 약관을 읽습니다. 닉네임·이메일 중복 확인은 `GET /auth/availability/nickname`과 `GET /auth/availability/email`을 사용합니다.
2. `POST /auth/signup/email-verifications`에 이메일을 보냅니다. 메일 링크의 fragment에서 `token`을 읽어 `POST /auth/signup/email-verifications/confirm`에 전달한 뒤 URL에서 제거합니다.
3. `emailProof`, 닉네임, 연락처, 비밀번호, 현행 약관 전체의 동의 선택을 `POST /auth/signup`에 보냅니다. 필수 약관에는 동의해야 합니다.
4. 가입이나 로그인 응답의 `data.accessToken`으로 `GET /me`를 호출해 회원 정보를 조회합니다. 재발급은 Refresh 쿠키로 수행합니다.
5. 비밀번호 재설정은 `POST /auth/password-resets` → `/verify` → `/complete` 순서입니다. 변경 완료 후 로그인 화면으로 이동합니다.

### 카카오 OAuth와 재인증

로그인은 브라우저를 `GET /auth/kakao/authorize?returnPath=/shelf`로 이동시킵니다. `returnPath`에는 서버가 허용한 상대 경로를 사용합니다. 운영 프론트 콜백 `https://www.nospo.cloud/auth/kakao/callback`에서 `exchangeCode` 또는 오류 코드를 읽고 주소에서 제거합니다. 정상 코드는 `POST /auth/kakao/exchange`에 `{ "exchangeCode": "..." }`로 한 번 교환합니다.

| `data.result` | 다음 동작 |
| --- | --- |
| `LOGIN_SUCCESS` | `data.auth.accessToken`을 사용하고 서버의 `returnPath`로 이동 |
| `SIGNUP_REQUIRED` | `signupProof`로 가입 화면 표시. 화면 복원에는 `POST /auth/signup/kakao/context` 사용 |
| `EXISTING_ACCOUNT` | 기존 계정 로그인 후 카카오 연결 화면으로 안내 |
| `REAUTH_SUCCESS` | 반환된 `reauthProof`를 목적에 맞는 API에 사용 |
| `LINK_READY` | `linkProof`와 UUID 요청 키로 `POST /me/login-methods/kakao` 호출 |

카카오 재인증과 연결의 교환에는 흐름을 시작한 회원 세션의 Bearer 토큰을 보냅니다. 카카오 가입에서 사용 가능한 이메일이 없으면 가입 이메일 인증에서 받은 `emailProof`를 함께 제출합니다. 비밀번호 재인증은 `POST /me/reauth/password`, 카카오 재인증은 `POST /me/reauth/kakao`에서 시작합니다. [카카오와 계정 연결 상세](Auth_API_Implementation.md)

### 메인과 내 정보

| 화면 | 사용 API |
| --- | --- |
| 메인 | `GET /me/reading/current`, `GET /me/reading/summary`, `GET /me/reading/calendar`, `GET /me/wiki/review-summary`, `GET /me/ai/credits` |
| 내 정보 | `GET /me`, `GET /me/login-methods`, `GET /me/consents` |
| 프로필 | `PATCH /me/nickname`, `PATCH /me/phone-number`, `PUT/GET/DELETE /me/profile-image` |
| 이메일·비밀번호 | 목적별 재인증 후 이메일 변경 인증과 확정. 비밀번호 변경 뒤 로그인 화면으로 이동 |

인증이 필요한 프로필·Wiki 이미지는 Bearer 헤더로 가져온 뒤 Blob URL로 표시합니다. 이미지가 바뀌거나 컴포넌트를 해제할 때 이전 Blob URL을 폐기합니다. 로그아웃이나 계정 변경 시 회원별 토큰·서재·진도 캐시를 초기화합니다. [내 정보 상세](Member_Profile_API_Implementation.md)

### 탈퇴와 복구

`GET /me/withdrawal-info`의 `deletes`, `retains`, `recoverable`을 화면에 표시합니다. 목적 `WITHDRAWAL`로 재인증하고 `POST /me/withdrawal`에 `reauthProof`, `confirmed: true`, UUID 요청 키를 보냅니다. `204` 후 액세스 토큰과 회원별 상태를 비웁니다.

현재 서버는 탈퇴 후 30일 동안 복구를 허용하며 `recoverable: true`를 반환합니다. v2.1에는 복구 없는 정책이 기재돼 있습니다. 현재 복구 경로는 `POST /auth/recovery/email-verifications`, `POST /auth/recovery/email-verifications/confirm`, `POST /auth/recovery/complete`입니다. [탈퇴 구현](Withdrawal_API_Implementation.md) · [복구 계약](Recovery_API_Implementation.md)

## 도서와 독서 진도

1. `GET /books/search?query=검색어&type=TITLE&bookType=BOOK`으로 검색합니다. `type`은 `TITLE`, `AUTHOR`, `ISBN`이고 `bookType`은 `BOOK`, `WEB_NOVEL`입니다.
2. 선택 결과의 `bookId`를 `POST /me/shelf`에 보냅니다. 본문 예시는 `{ "bookId": "<검색 결과 ID>", "position": { "unit": "PAGE", "value": 20 } }`입니다.
3. 등록 응답의 `data.book.bookId`를 상세·진도·Wiki·AI와 캐시에서 영구 판본 ID로 사용합니다. 카카오 검색 임시 ID는 캐시 만료나 서버 변경으로 조회가 실패할 수 있습니다.
4. `GET /me/shelf/{bookId}/progress`의 `ETag`를 읽고, `PATCH`에 `If-Match`와 `{ "position": { "unit": "PAGE", "value": 30 } }`을 보냅니다.
5. 성공 응답의 새 `ETag`, `addedUnits`, `recordId`를 반영하고 독서 기록과 홈 통계를 갱신합니다.

서재 진도 PATCH의 `If-Match`에는 직전 진도 GET에서 받은 값을 따옴표까지 그대로 보냅니다. 초안 작성 지점 PATCH에는 직전 초안 조회나 편집에서 받은 초안 `ETag`를 보냅니다. 두 요청이 실패하면 HTTP 상태, `error.details[].field` 및 `reason`, `meta.requestId`를 확인합니다. `412 VERSION_MISMATCH`이면 대상 API에서 최신 버전을 다시 조회합니다.

웹소설은 `EPISODE`와 `GET /books/{bookId}/structure`를 사용합니다. 카카오 판본은 서재 등록 응답·목록·상세의 `book.coverUrl`에 일시 조회한 HTTPS 표지를 제공할 수 있습니다. 제공자 오류, 일치하는 ISBN이 없거나 한 응답의 새 조회 한도를 넘긴 경우에는 `null`이므로 기본 이미지를 표시합니다. 공용 도서 상세에는 영구 저장된 데이터만 반환합니다. `progressPercent: null`이면 현재 위치를 표시합니다. 최초 등록 위치는 독서량에서 제외되며 이후에는 최고 진도를 넘긴 분량만 집계합니다. [Book 요청과 응답 예제](NOSPO_Book_Development.md)

## Wiki 열람과 편집

1. `GET /books/{bookId}/wiki`의 `exists`로 빈 위키와 열람 화면을 구분합니다. `positionValue`를 생략하면 현재 진도에서 공개되는 프로필·이미지·관계가 표시됩니다.
   공개 인물 목록에서 아래 `sort` 값을 선택할 수 있습니다. 각 인물의 `affiliations`에는 조회 지점에서 유효한 `{ organizationId, name }`이 들어갑니다. `organizationId` 필터를 함께 사용할 수 있으며, 정렬·필터·조회 지점이 바뀌면 커서를 초기화합니다.
2. 편집을 시작할 때 `GET /me/wiki/drafts?bookId=...`를 조회합니다. 초안 한 개는 이어 쓰고, 여러 개면 선택 화면을 엽니다. 새 수정 초안은 `POST /wiki/drafts`에 `mode: "UPDATE"`, `wikiId`, `baseWikiVersion`, `position`을 보냅니다. 첫 Wiki 초안에는 `mode: "CREATE"`를 씁니다.
3. 인물·단체·프로필·세부 항목·관계는 최근 초안 `ETag`를 이어 사용합니다. 소속 관계는 현재 초안의 인물·단체 ID에서 선택합니다.
4. `POST /wiki/drafts/{draftId}/assets`에는 같은 초안의 직전 편집 응답 또는 초안 상세 GET에서 받은 `ETag`를 따옴표째 `If-Match`로 보냅니다. 업로드의 `201` 응답에서 받은 새 `ETag`와 `assetId`로 프로필의 `imageAssetId`를 저장합니다. 업로드나 프로필 저장이 `412 VERSION_MISMATCH`면 초안 상세를 다시 읽고 현재 내용과 비교해 재시도합니다. 업로드가 성공했다면 받은 `assetId`를 재사용합니다.
5. 미저장 변경을 폐기할 때는 화면의 로컬 상태를 비웁니다. 저장된 서버 초안 삭제는 별도 동작입니다. 일부 요청만 성공했다면 성공한 항목과 다시 저장할 항목을 표시합니다.

초안 편집과 검수의 `If-Match`에는 `"0"`처럼 강한 ETag를 사용합니다. 같은 숫자라도 `W/"0"`은 `412 VERSION_MISMATCH`를 반환합니다. 위키 응답은 `Cache-Control: no-store, no-transform`을 보내므로 운영 프록시를 거친 상세 조회에서도 강한 ETag가 유지되는지 확인합니다.

| 정렬 항목 | `sort` 값 |
| --- | --- |
| 기존 ID 순 | `ID` (기본값) |
| 이름 | `NAME` 오름차순, `NAME_DESC` 내림차순 |
| 소속 이름 | `AFFILIATION` 가나다순, `AFFILIATION_DESC` 역순 |
| 나이 | `AGE` 어린 순, `AGE_DESC` 나이 많은 순 |
| 중요도 | `IMPORTANCE` 높은 순, `IMPORTANCE_ASC` 낮은 순 |
| 최초 등장 | `FIRST_APPEARANCE` 이른 순, `FIRST_APPEARANCE_DESC` 늦은 순 |

인물 초안 프로필에 `age`(해당 공개 지점 기준 만 나이, 0 이상의 정수)와 `importance`(작성자 평가 1~5, 5가 가장 높음)를 선택 입력할 수 있습니다. 둘 다 기존 프로필과 동일하게 검수·승인을 거쳐 공개되며, 값이 없으면 `null`입니다. 누락된 값은 정렬 방향과 관계없이 마지막에 두고, 동률은 ID 순으로 정렬합니다. 프로필 전체 수정(`PUT`)에서 기존 값을 유지하려면 요청 본문에 포함합니다. 단체에는 나이·중요도 필드를 보내지 않습니다. 최초 등장은 응답의 `firstRevealAt`으로 확인할 수 있습니다.

소속명 정렬에서 복수 소속은 조회 지점에 유효한 소속 중 가나다순 첫 소속명을 양방향의 정렬 기준으로 사용합니다. 소속이 없는 인물은 마지막입니다. 특정 단체 소속만 보여주려면 `organizationId`로 필터링하고 원하는 `sort`를 함께 보냅니다.

### 제출과 검수

- 작성자는 `POST /wiki/drafts/{draftId}/submissions`에 `If-Match`와 UUID 키를 보내 제출합니다. 제출본은 고정되고 상태는 `PENDING`으로 바뀝니다.
- `GET /me/wiki/submissions`와 `GET /wiki/submissions/{submissionId}`로 내역을 읽습니다. 수정 요청에는 `POST /wiki/submissions/{submissionId}/revision-drafts`를 사용합니다. `200`이면 기존 초안, `201`이면 새 초안입니다.
- 관리자는 `GET /admin/wiki/submissions/{submissionId}`의 검수용 `ETag`를 사용합니다. 같은 경로 아래의 `/diff`에서 `baseVersion`, `currentVersion`, `versionConflict`, `changes`를 읽습니다.
- 관리자의 `/approve`, `/request-changes`, `/reject`에는 검수용 `If-Match`와 UUID 키를 보냅니다. 승인 요청의 `expectedWikiVersion`에는 `/diff`에서 읽은 현재 공개 버전을 넣습니다. 첫 승인은 `0`을 보내 버전 `1`을 발행합니다. 버전 `1`의 수정 초안은 `baseWikiVersion: 1`과 `expectedWikiVersion: 1`을 사용하고, 성공 응답의 `publishedWikiVersion`이 `2`입니다. 두 값이 현재 공개 버전과 다르면 `409 WIKI_VERSION_CONFLICT`가 반환됩니다.

승인 후 Wiki 버전과 공개 조회를 갱신합니다. 인물·단체 목록은 항상 최신 승인 버전을 사용하므로 이전 버전의 목록 커서를 버리고 첫 페이지부터 요청합니다. `positionValue`는 독서 위치이며, 생략하면 회원의 현재 진도를 적용합니다. 요청 위치가 현재 진도보다 높으면 `422 POSITION_EXCEEDS_CURRENT`를 반환합니다. 진도가 낮아지거나 서재에서 삭제한 뒤에는 이전 범위의 Wiki·AI 캐시를 화면에서 제거하고 서버 범위를 다시 적용합니다.

## AI 질문과 관계도

### 질문과 SSE

`POST /ai/questions`에 영구 `bookId`, `question`, 선택 `position`과 `conversationId`를 보냅니다. 질문마다 UUID 요청 키를 보냅니다. `202` 응답의 `eventsUrl`에는 이미 `/api/v1`이 포함돼 있습니다.

```ts
const response = await fetch(new URL(eventsUrl, apiOrigin), {
  headers: {
    Authorization: `Bearer ${accessToken}`,
    Accept: "text/event-stream",
    ...(lastEventId ? { "Last-Event-ID": lastEventId } : {}),
  },
  signal: controller.signal,
});
if (!response.ok || !response.body) throw new Error(`SSE 연결 실패 (${response.status})`);
const stream = response.body.pipeThrough(new TextDecoderStream());
// 빈 줄로 끝나는 완성된 이벤트까지 읽고 처리한 ID를 저장합니다.
```

Bearer 헤더와 재연결 헤더를 보낼 수 있는 fetch 기반 SSE 클라이언트를 사용합니다. 네트워크 청크를 합쳐 완성된 프레임의 `event`, `data`, `id`를 처리합니다. `keep-alive` 주석은 건너뜁니다.

| 이벤트 | 화면 동작 |
| --- | --- |
| `started` | 적용 지점, 질문·작업 ID 저장 |
| `delta` | `data.text`를 이어 붙이고 처리한 이벤트 ID의 중복 반영 방지 |
| `completed` | 인용과 `chargedCredits` 반영. 질문 결과와 잔액 다시 조회 |
| `failed` | 실패 상태와 사유 표시. 작업 상태와 잔액 다시 조회 |

끊기면 같은 `eventsUrl`에 마지막 처리 ID를 `Last-Event-ID`로 보냅니다. 서버 작업은 연결과 독립적으로 진행됩니다. `410 STREAM_REPLAY_EXPIRED`가 오면 `GET /ai/questions/{questionId}`로 저장 결과를 읽습니다. 후속 질문은 기존 `conversationId`로 요청합니다.

### 관계도와 토큰

1. `POST /ai/graphs`에 `bookId`와 선택 `position`을 보냅니다. 재생성이면 `regenerateFromGraphId`를 추가합니다.
2. `GET /ai/jobs/{jobId}`로 상태를 조회합니다. `QUEUED`와 `RUNNING`은 계속 확인하고, `SUCCEEDED`나 `FAILED`에서 폴링을 끝냅니다.
3. 성공 시 `data.result.graphId`로 `GET /ai/graphs/{graphId}`를 읽습니다. `nodes`와 `edges`의 ID를 연결하고, `regenerationRequired`로 재생성 필요 여부를 표시합니다.
4. `GET /me/ai/credits`의 `available`로 실행 버튼 상태를 정합니다. 작업 완료 후에는 서버의 예약·차감 결과와 잔액을 다시 읽습니다.

회원 거래는 `GET /me/ai/credit-transactions`와 `/{transactionId}`를 사용합니다. 관리자는 회원별 잔액·거래를 조회하고 토큰을 지급·회수합니다. 환불은 `POST /admin/ai/credit-transactions/{transactionId}/refund`에 사유와 UUID 키를 보냅니다. [AI와 토큰 계약](AI_Credit_API_Implementation.md)

## 관리자 공지와 약관

공개 공지는 `GET /notices`와 `GET /notices/{noticeId}`로 읽습니다. 관리자 공지 쓰기 전에 `GET /admin/notices`를 Bearer와 `credentials: "include"`로 호출하고 응답의 `X-CSRF-TOKEN`을 읽습니다. 등록·수정·삭제·`POST /admin/notices/images`는 같은 브라우저 세션 쿠키, CSRF 헤더, Bearer를 함께 보냅니다. 공지 Markdown을 화면에 표시할 때는 위험한 HTML을 차단합니다. [공지 연동 절차](NOSPO_Notice_Development.md)

약관 관리 화면은 `/admin/terms/versions`에서 목록·상세·초안 생성을 연결합니다. `PUT /admin/terms/versions/{termVersionId}/publication`에 `effectiveAt`과 `requiresReconsent`를 보냅니다. 시행 전에는 설정을 수정할 수 있습니다. 시행 이후 `409 TERM_ALREADY_EFFECTIVE`가 오면 읽기 전용으로 전환합니다.

## 배포 전 브라우저 확인

- [ ] 로그인 → 새로고침 → 재발급 → API 재호출이 이어지고 로그아웃 뒤 개인 상태가 초기화된다.
- [ ] 등록된 카카오 콜백으로 돌아와 교환 코드를 한 번 처리한다.
- [ ] 카카오 검색 결과를 등록한 뒤 상세·진도·Wiki·AI에서 영구 ID를 사용한다.
- [ ] 진도와 Wiki에서 `ETag`를 읽고, 오래된 버전 제출 시 최신 상태를 가져온다.
- [ ] Wiki 승인 전후와 진도 후퇴 시 프로필·관계·이미지의 공개 범위가 바뀐다.
- [ ] SSE 재연결과 관계도 폴링이 중복 생성을 일으키지 않고 완료 후 잔액이 서버와 일치한다.
- [ ] 관리자 공지 작성·이미지 업로드에서 CSRF 세션이 유지되고 일반 회원은 관리자 화면에 접근할 수 없다.
