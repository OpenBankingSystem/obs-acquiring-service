package ua.obs.acquiring.domain;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Money back to the buyer. The content is fixed at creation; createdBy is null when the bank or a terminal made the refund. */
public record Refund(UUID id, UUID paymentId, UUID clientId, UUID createdBy, long amountMinor, String currency, String reason, RefundState state, long revision,
        byte[] content, String hash, SigningRequest signing, String processingRefundId, String failureCode, Instant createdAt, Instant updatedAt) {
    public static final String ATTEMPTS_EXHAUSTED = "DISPATCH_ATTEMPTS_EXHAUSTED";

    public Refund signing(SigningRequest request, Instant now) {
        require(RefundState.READY);
        return new Refund(id, paymentId, clientId, createdBy, amountMinor, currency, reason, state, revision, content, hash, request, null, null, createdAt, now);
    }
    public Refund authorize(UUID requestId, Instant now) {
        require(RefundState.READY);
        if (signing == null || !signing.requestId().equals(requestId)) throw AcquiringProblem.conflict("SIGNING_REQUEST_CHANGED");
        return next(RefundState.AUTHORIZED, processingRefundId, null, now);
    }
    public Refund queue(Instant now) {
        if (state != RefundState.AUTHORIZED && !retryable()) throw AcquiringProblem.conflict("INVALID_REFUND_STATE");
        return next(RefundState.QUEUED, null, null, now);
    }
    public Refund sending(Instant now) {
        if (state != RefundState.QUEUED && state != RefundState.SENDING) throw AcquiringProblem.conflict("INVALID_REFUND_STATE");
        return next(RefundState.SENDING, null, null, now);
    }
    public Refund requeue(Instant now) { require(RefundState.SENDING); return next(RefundState.QUEUED, null, null, now); }
    public Refund accepted(String bankId, Instant now) { require(RefundState.SENDING); return next(RefundState.IN_BANK, bankId, null, now); }
    public Refund fail(String code, Instant now) { require(RefundState.SENDING); return next(RefundState.FAILED, null, code, now); }
    public Refund executed(Instant now) { require(RefundState.IN_BANK); return next(RefundState.EXECUTED, processingRefundId, null, now); }
    public Refund rejected(String code, Instant now) { require(RefundState.IN_BANK); return next(RefundState.REJECTED, processingRefundId, code, now); }
    public Refund cancel(Instant now) {
        if (!Set.of(RefundState.READY, RefundState.AUTHORIZED).contains(state)) throw AcquiringProblem.conflict("INVALID_REFUND_STATE");
        return next(RefundState.CANCELLED, null, null, now);
    }
    public SignedDocument document() { return new SignedDocument(SignedDocument.REFUND, id, clientId, revision, content, hash, signing); }
    /** Only an unknown outcome may be sent again; the processing deduplicates by the refund ID. */
    public boolean retryable() { return state == RefundState.FAILED && ATTEMPTS_EXHAUSTED.equals(failureCode); }
    /** Whether the buyer has or may still get this money. */
    public boolean reserves() { return switch (state) { case REJECTED, CANCELLED -> false; case FAILED -> retryable(); default -> true; }; }
    public void require(RefundState expected) { if (state != expected) throw AcquiringProblem.conflict("INVALID_REFUND_STATE"); }
    public void requireRevision(long expected) { if (revision != expected) throw AcquiringProblem.conflict("REVISION_CONFLICT"); }
    private Refund next(RefundState to, String bankId, String code, Instant now) {
        return new Refund(id, paymentId, clientId, createdBy, amountMinor, currency, reason, to, revision + 1, content, hash, signing, bankId, code, createdAt, now);
    }
}
