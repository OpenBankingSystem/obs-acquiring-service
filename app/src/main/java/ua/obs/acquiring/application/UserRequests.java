package ua.obs.acquiring.application;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;
import ua.obs.acquiring.domain.AcquiringProblem;
import ua.obs.acquiring.domain.Actor;

/**
 * One change by a person: permission, idempotency, checks in other services, then a short transaction. The transaction must
 * lock and require the same revision again, because the checks run before it.
 */
@Component
class UserRequests {
    private final CustomerAccess access;
    private final Receipts receipts;
    private final AcquiringAudit audit;
    private final Json json;
    private final TransactionOperations tx;
    private final Clock clock;
    UserRequests(CustomerAccess access, Receipts receipts, AcquiringAudit audit, Json json, TransactionOperations tx, Clock clock) {
        this.access = access; this.receipts = receipts; this.audit = audit; this.json = json; this.tx = tx; this.clock = clock;
    }

    /** change returns the ID of what it touched. A repeated request gets that object as it is now, not a copy of the first answer. */
    <P> UUID run(Actor actor, String key, AcquiringAudit.Action action, UUID id, Object body, Supplier<P> prepare, Function<P, UUID> change) {
        try {
            access.require(actor, action.feature(), action.permission(), id);
            requireKey(key);
            var principal = "user:" + actor.userId();
            var fingerprint = Hashes.sha256(json.bytes(Arrays.asList(action.name(), id, body)));
            var repeated = tx.execute(status -> repeated(actor.clientId(), principal, key, fingerprint));
            if (repeated != null) return repeated;
            var prepared = prepare.get();
            return tx.execute(status -> {
                receipts.lock(actor.clientId(), principal, key);
                var concurrent = repeated(actor.clientId(), principal, key, fingerprint);
                if (concurrent != null) return concurrent;
                var subject = change.apply(prepared);
                receipts.save(actor.clientId(), principal, key, new Receipts.Receipt(fingerprint, subject), now());
                return subject;
            });
        } catch (AcquiringProblem problem) {
            audit.refused(actor, action, id, problem.kind() == AcquiringProblem.Kind.FORBIDDEN, problem.code());
            throw problem;
        }
    }
    private UUID repeated(UUID clientId, String principal, String key, String fingerprint) {
        var receipt = receipts.find(clientId, principal, key);
        if (receipt.isEmpty()) return null;
        if (!receipt.get().fingerprint().equals(fingerprint)) throw AcquiringProblem.conflict("IDEMPOTENCY_CONFLICT");
        return receipt.get().subjectId();
    }
    static void requireKey(String key) { if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}")) throw AcquiringProblem.invalid("INVALID_IDEMPOTENCY_KEY"); }
    /** PostgreSQL keeps microseconds. */
    Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }
}
