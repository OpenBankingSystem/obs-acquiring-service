package ua.obs.acquiring.domain;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Every step returns the next revision; the terms change only in DRAFT. */
public record Merchant(UUID id, UUID clientId, UUID createdBy, MerchantTerms terms, MerchantState state, long revision, String iban, byte[] content, String hash,
        SigningRequest signing, Tariff tariff, String processingMerchantId, String decisionCode, String callbackUrl, boolean callbackSecretSet, Instant createdAt, Instant updatedAt) {
    public static Merchant draft(Actor actor, MerchantTerms terms, Instant now) {
        return new Merchant(null, actor.clientId(), actor.userId(), terms, MerchantState.DRAFT, 1, null, null, null, null, null, null, null, null, false, now, now);
    }
    public Merchant replace(MerchantTerms next, Instant now) {
        require(MerchantState.DRAFT);
        return new Merchant(id, clientId, createdBy, next, state, revision + 1, null, null, null, null, null, null, null, callbackUrl, callbackSecretSet, createdAt, now);
    }
    public Merchant ready(String iban, byte[] content, String hash, Instant now) {
        require(MerchantState.DRAFT);
        return new Merchant(id, clientId, createdBy, terms, MerchantState.READY, revision + 1, iban, content, hash, null, null, null, null, callbackUrl, callbackSecretSet, createdAt, now);
    }
    /** The signature covers this revision, so opening a request does not change it. */
    public Merchant signing(SigningRequest request, Instant now) {
        require(MerchantState.READY);
        return new Merchant(id, clientId, createdBy, terms, state, revision, iban, content, hash, request, null, null, null, callbackUrl, callbackSecretSet, createdAt, now);
    }
    public Merchant submit(Instant now) { require(MerchantState.READY); return next(MerchantState.SUBMITTED, null, now); }
    public Merchant approve(Tariff tariff, String processingId, Instant now) {
        require(MerchantState.SUBMITTED);
        return new Merchant(id, clientId, createdBy, terms, MerchantState.ACTIVE, revision + 1, iban, content, hash, signing, tariff, processingId, null, callbackUrl, callbackSecretSet, createdAt, now);
    }
    public Merchant reject(String code, Instant now) { require(MerchantState.SUBMITTED); return next(MerchantState.REJECTED, code, now); }
    /** By the bank. A closed shop never opens again. */
    public Merchant change(MerchantState to, String code, Instant now) {
        boolean allowed = switch (to) {
            case SUSPENDED -> state == MerchantState.ACTIVE;
            case ACTIVE -> state == MerchantState.SUSPENDED;
            case CLOSED -> state == MerchantState.ACTIVE || state == MerchantState.SUSPENDED;
            default -> false;
        };
        if (!allowed) throw AcquiringProblem.conflict("INVALID_MERCHANT_STATE");
        return next(to, code, now);
    }
    public Merchant cancel(Instant now) {
        if (!Set.of(MerchantState.DRAFT, MerchantState.READY, MerchantState.SUBMITTED).contains(state)) throw AcquiringProblem.conflict("INVALID_MERCHANT_STATE");
        return next(MerchantState.CANCELLED, null, now);
    }
    public SignedDocument document() { return new SignedDocument(SignedDocument.MERCHANT, id, clientId, revision, content, hash, signing); }
    public boolean online() { return terms.channel() == Channel.ONLINE; }
    public void require(MerchantState expected) { if (state != expected) throw AcquiringProblem.conflict("INVALID_MERCHANT_STATE"); }
    public void requireRevision(long expected) { if (revision != expected) throw AcquiringProblem.conflict("REVISION_CONFLICT"); }
    private Merchant next(MerchantState to, String code, Instant now) {
        return new Merchant(id, clientId, createdBy, terms, to, revision + 1, iban, content, hash, signing, tariff, processingMerchantId, code, callbackUrl, callbackSecretSet, createdAt, now);
    }
}
