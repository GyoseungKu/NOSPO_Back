package kr.nospo.support;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.HandlerMapping;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestControllerAdvice
public class ApiErrors {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ApiErrors.class);

    public static Map<String, Object> body(String code) {
        return body(code, UUID.randomUUID(), List.of());
    }

    private static Map<String, Object> body(String code, UUID requestId, List<Map<String, String>> details) {
        return Map.of(
                "error",
                Map.of("code", code, "message", "요청을 처리할 수 없습니다.", "details", details),
                "meta",
                Map.of("requestId", requestId));
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    ResponseEntity<?> tooLarge(Exception ex) {
        return ResponseEntity.status(413)
                .header("Cache-Control", "no-store")
                .body(body("IMAGE_TOO_LARGE"));
    }

    @ExceptionHandler(
            org.springframework.web.multipart.support.MissingServletRequestPartException.class)
    ResponseEntity<?> missingPart(Exception ex) {
        return ResponseEntity.badRequest()
                .header("Cache-Control", "no-store")
                .body(body("INVALID_REQUEST"));
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<?> handle(ApiException ex, HttpServletRequest request) {
        var builder = ResponseEntity.status(ex.status())
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store");
        if (ex.retryAfter() > 0) builder.header("Retry-After", Long.toString(ex.retryAfter()));
        String route = positionPatchRoute(request);
        if (route == null) {
            return builder.body(ex.field() == null ? body(ex.code()) : body(ex.code(), UUID.randomUUID(),
                    List.of(Map.of("field", ex.field(), "reason", ex.reason()))));
        }
        String field = ex.field();
        String reason = ex.reason();
        if (field == null) {
            switch (ex.code()) {
                case "PRECONDITION_REQUIRED" -> { field = "If-Match"; reason = "MISSING"; }
                case "VERSION_MISMATCH" -> { field = "If-Match"; reason = "VERSION_MISMATCH"; }
                case "INVALID_POSITION", "POSITION_EXCEEDS_CURRENT" -> { field = "position"; reason = ex.code(); }
                default -> { }
            }
        }
        return builder.body(positionError(route, ex.status(), ex.code(), field, reason));
    }

    @ExceptionHandler({
        MethodArgumentNotValidException.class,
        HandlerMethodValidationException.class,
        IllegalArgumentException.class
    })
    ResponseEntity<?> invalidFields(Exception ex) {
        return ResponseEntity.status(422)
                .header("Cache-Control", "no-store")
                .body(body("VALIDATION_ERROR"));
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        MissingRequestHeaderException.class,
        MissingServletRequestParameterException.class,
        MethodArgumentTypeMismatchException.class
    })
    ResponseEntity<?> invalid(Exception ex, HttpServletRequest request) {
        String route = positionPatchRoute(request);
        if (route != null) {
            String field = ex instanceof MethodArgumentTypeMismatchException ? "draftId" : "body";
            String reason = ex instanceof MethodArgumentTypeMismatchException ? "INVALID_UUID" : "UNREADABLE_JSON";
            return ResponseEntity.badRequest().contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store")
                    .body(positionError(route, 400, "INVALID_REQUEST", field, reason));
        }
        return ResponseEntity.badRequest()
                .header("Cache-Control", "no-store")
                .body(body("INVALID_REQUEST"));
    }

    @ExceptionHandler(org.springframework.dao.ConcurrencyFailureException.class)
    ResponseEntity<?> retry(org.springframework.dao.ConcurrencyFailureException ex) {
        return ResponseEntity.status(409)
                .header("Retry-After", "1")
                .header("Cache-Control", "no-store")
                .body(body("REQUEST_IN_PROGRESS"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> unexpected(Exception ex, HttpServletRequest request) {
        if ((ex instanceof org.springframework.web.multipart.MultipartException
                        || ex instanceof HttpMediaTypeNotSupportedException)
                && imageUpload(request)) {
            return invalid(ex, request);
        }
        UUID requestId = UUID.randomUUID();
        log.error("API failure requestId={} type={}", requestId, ex.getClass().getSimpleName());
        return ResponseEntity.internalServerError()
                .header("Cache-Control", "no-store")
                .body(body("INTERNAL_ERROR", requestId, List.of()));
    }

    private static boolean imageUpload(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return ("POST".equals(request.getMethod()) && "/api/v1/admin/notices/images".equals(path))
                || ("PUT".equals(request.getMethod()) && path.matches("/api/v1/admin/books/[^/]+/cover"));
    }

    private static String positionPatchRoute(HttpServletRequest request) {
        if (!"PATCH".equals(request.getMethod())) return null;
        Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if ("/api/v1/me/shelf/{bookId}/progress".equals(route)) return "/api/v1/me/shelf/{bookId}/progress";
        if ("/api/v1/wiki/drafts/{draftId}".equals(route)) return "/api/v1/wiki/drafts/{draftId}";
        return null;
    }

    private static Map<String, Object> positionError(String route, int status, String code, String field, String reason) {
        UUID requestId = UUID.randomUUID();
        log.info("API request rejected requestId={} method=PATCH route={} status={} code={} field={} reason={}",
                requestId, route, status, code, field, reason);
        return body(code, requestId, field == null ? List.of() : List.of(Map.of("field", field, "reason", reason)));
    }
}
