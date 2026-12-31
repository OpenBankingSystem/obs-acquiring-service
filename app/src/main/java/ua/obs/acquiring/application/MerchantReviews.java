package ua.obs.acquiring.application;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ua.obs.acquiring.domain.*;

/** Decisions of the bank's employees, whom the backoffice has authorised. */
@Service
@Transactional
public class MerchantReviews {
    private final MerchantStore store;
    private final AcquiringAudit audit;
    private final Clock clock;
    public MerchantReviews(MerchantStore store, AcquiringAudit audit, Clock clock) { this.store = store; this.audit = audit; this.clock = clock; }

    public List<Merchant> list(MerchantState state, UUID after, int limit) {
        if (state == MerchantState.DRAFT || state == MerchantState.READY || state == MerchantState.CANCELLED) throw AcquiringProblem.invalid("INVALID_MERCHANT_STATE");
        if (limit < 1 || limit > 201) throw AcquiringProblem.invalid("INVALID_PAGE_SIZE");
        return store.byState(state, after, limit);
    }
    public Merchant approve(UUID employee, UUID id, long revision, Tariff tariff, String processingMerchantId) {
        if (!Texts.token(processingMerchantId, 64) || Texts.cardNumber(processingMerchantId)) throw AcquiringProblem.invalid("INVALID_PROCESSING_MERCHANT_ID");
        return change(employee, id, revision, "MERCHANT_APPROVED", null, merchant -> merchant.approve(tariff, processingMerchantId, clock.instant().truncatedTo(ChronoUnit.MICROS)));
    }
    public Merchant reject(UUID employee, UUID id, long revision, String code) {
        requireCode(code);
        return change(employee, id, revision, "MERCHANT_REJECTED", code, merchant -> merchant.reject(code, clock.instant().truncatedTo(ChronoUnit.MICROS)));
    }
    /** A suspended or closed shop takes no new payments; what is already paid is refunded and settled as before. */
    public Merchant changeState(UUID employee, UUID id, long revision, MerchantState state, String code) {
        requireCode(code);
        return change(employee, id, revision, "MERCHANT_" + state, code, merchant -> merchant.change(state, state == MerchantState.ACTIVE ? null : code, clock.instant().truncatedTo(ChronoUnit.MICROS)));
    }
    private Merchant change(UUID employee, UUID id, long revision, String action, String code, UnaryOperator<Merchant> step) {
        var merchant = store.lock(id).orElseThrow(Merchants::notFound);
        merchant.requireRevision(revision);
        var next = step.apply(merchant);
        store.update(next);
        store.record(id, new HistoryEntry(next.revision(), next.state().name(), action, employee.toString(), code, next.updatedAt()));
        audit.byOther(AcquiringAudit.Kind.EMPLOYEE, employee.toString(), action, "UPDATE", Merchants.subject(next), null);
        return next;
    }
    private static void requireCode(String code) { if (!Texts.code(code)) throw AcquiringProblem.invalid("INVALID_REASON_CODE"); }
}
