package ua.obs.acquiring.application;

import java.util.UUID;
import ua.obs.acquiring.domain.Actor;

/** Port to the central audit. Amounts, accounts, cards and texts are never passed. */
public interface AcquiringAudit {
    enum Kind { EMPLOYEE, WORKLOAD, SYSTEM }
    record Subject(String type, UUID id, UUID clientId, long revision) { }
    /** These join the caller's transaction. A null code means success. */
    void byUser(Actor actor, Action action, Subject subject);
    void byOther(Kind kind, String actor, String action, String operation, Subject subject, String code);
    /** A refused attempt, kept in its own transaction. */
    void refused(Actor actor, Action action, UUID id, boolean denied, String code);

    /** What a person of the company does and the right it needs. Signing itself is authorised in eSign as well. */
    enum Action {
        MERCHANT_CREATED("CREATE", true), MERCHANT_REPLACED("UPDATE", true), MERCHANT_READY("UPDATE", true), MERCHANT_SIGNING_REQUESTED("SIGN", true), MERCHANT_SUBMITTED("SUBMIT", true),
        MERCHANT_CANCELLED("CANCEL", true), MERCHANT_CALLBACK_CHANGED("UPDATE", true), MERCHANT_SECRET_ROTATED("UPDATE", true), MERCHANT_KEY_ISSUED("CREATE", true), MERCHANT_KEY_REVOKED("DELETE", true),
        REFUND_CREATED("CREATE", false), REFUND_SIGNING_REQUESTED("SIGN", false), REFUND_SUBMITTED("SUBMIT", false), REFUND_RETRIED("SUBMIT", false), REFUND_CANCELLED("CANCEL", false);
        private final String operation;
        private final boolean managing;
        Action(String operation, boolean managing) { this.operation = operation; this.managing = managing; }
        public String operation() { return operation; }
        public String subject() { return managing ? "ACQUIRING_MERCHANT" : "ACQUIRING_REFUND"; }
        String feature() { return managing ? "ACQUIRING_MANAGE" : "ACQUIRING_REFUND"; }
        String permission() { return managing ? "MANAGE" : "CREATE"; }
    }
}
