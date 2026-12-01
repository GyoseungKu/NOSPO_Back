package kr.nospo.support;

public class ApiException extends RuntimeException {
    private final int status;
    private final String code;
    private final long retryAfter;
    private final String field;
    private final String reason;

    public ApiException(int status, String code) {
        this(status, code, 0);
    }

    public ApiException(int status, String code, long retryAfter) {
        this(status, code, retryAfter, null, null);
    }

    public ApiException(int status, String code, String field, String reason) {
        this(status, code, 0, field, reason);
    }

    private ApiException(int status, String code, long retryAfter, String field, String reason) {
        super(code);
        this.status = status;
        this.code = code;
        this.retryAfter = retryAfter;
        this.field = field;
        this.reason = reason;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public long retryAfter() {
        return retryAfter;
    }

    public String field() { return field; }

    public String reason() { return reason; }
}
