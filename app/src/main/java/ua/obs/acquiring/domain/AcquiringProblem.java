package ua.obs.acquiring.domain;

/** Stable failure code without request content. */
public final class AcquiringProblem extends RuntimeException {
    public enum Kind { INVALID, UNPROCESSABLE, UNAUTHENTICATED, FORBIDDEN, NOT_FOUND, CONFLICT, UNAVAILABLE }
    private final Kind kind;
    public AcquiringProblem(Kind kind, String code) {
        super(code, null, false, false);
        this.kind = kind;
    }
    public Kind kind() { return kind; }
    public String code() { return getMessage(); }

    public static AcquiringProblem invalid(String code) { return new AcquiringProblem(Kind.INVALID, code); }
    public static AcquiringProblem conflict(String code) { return new AcquiringProblem(Kind.CONFLICT, code); }
    public static AcquiringProblem forbidden(String code) { return new AcquiringProblem(Kind.FORBIDDEN, code); }
    public static AcquiringProblem unavailable(String code) { return new AcquiringProblem(Kind.UNAVAILABLE, code); }
    public static AcquiringProblem notFound(String code) { return new AcquiringProblem(Kind.NOT_FOUND, code); }
    public static AcquiringProblem unprocessable(String code) { return new AcquiringProblem(Kind.UNPROCESSABLE, code); }
}
