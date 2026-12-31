package ua.obs.acquiring.application;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import ua.obs.acquiring.domain.*;

/** What a company sees about its sales and settlements. */
@Service
public class Sales {
    static final ZoneId KYIV = ZoneId.of("Europe/Kyiv");
    private static final int EXPORT_ROWS = 50_000;
    public record PaymentPage(List<Payment> payments, UUID next) { }
    /** nextItem continues the list of items; unknownItems were never reported here as payments or refunds. */
    public record SettlementDetails(Settlement settlement, long unknownItems, List<SettlementStore.ItemView> items, Integer nextItem) { }
    private final PaymentStore payments;
    private final SettlementStore settlements;
    private final CustomerAccess access;
    private final TransactionOperations tx;
    private final Clock clock;
    public Sales(PaymentStore payments, SettlementStore settlements, CustomerAccess access, TransactionOperations tx, Clock clock) {
        this.payments = payments; this.settlements = settlements; this.access = access; this.tx = tx; this.clock = clock;
    }

    public Payment payment(Actor actor, UUID id) {
        read(actor, id);
        return tx.execute(status -> payments.find(actor.clientId(), id)).orElseThrow(() -> AcquiringProblem.notFound("PAYMENT_NOT_FOUND"));
    }
    public List<Refund> refunds(Actor actor, UUID paymentId) { payment(actor, paymentId); return tx.execute(status -> payments.refunds(paymentId)); }
    public PaymentPage payments(Actor actor, PaymentStore.Filter filter, UUID before, int size) {
        read(actor, null); period(filter.from(), filter.to(), 366); page(size);
        var found = tx.execute(status -> payments.list(actor.clientId(), filter, before, size + 1));
        return found.size() <= size ? new PaymentPage(found, null) : new PaymentPage(found.subList(0, size), found.get(size - 1).id());
    }
    public List<PaymentStore.Total> totals(Actor actor, PaymentStore.Filter filter) {
        read(actor, null); period(filter.from(), filter.to(), 366);
        return tx.execute(status -> payments.totals(actor.clientId(), filter));
    }
    /** A longer list must be split by dates: a file that is silently cut would look complete. */
    public void requireExportable(Actor actor, PaymentStore.Filter filter) {
        read(actor, null); period(filter.from(), filter.to(), 92);
        if (tx.execute(status -> payments.totals(actor.clientId(), filter)).stream().mapToLong(PaymentStore.Total::payments).sum() > EXPORT_ROWS) throw AcquiringProblem.unprocessable("EXPORT_TOO_LARGE");
    }
    public void export(Actor actor, PaymentStore.Filter filter, Consumer<Payment> row) { tx.executeWithoutResult(status -> payments.each(actor.clientId(), filter, EXPORT_ROWS, row)); }

    public List<Settlement> settlements(Actor actor, UUID merchantId, LocalDate from, LocalDate to, int page, int size) {
        read(actor, null); period(from, to, 366); page(size);
        if (page < 0 || page > 10_000) throw AcquiringProblem.invalid("INVALID_PAGE");
        return tx.execute(status -> settlements.list(actor.clientId(), merchantId, from, to, page, size, today()));
    }
    public SettlementDetails settlement(Actor actor, UUID id, int after, int size) {
        read(actor, id); page(size);
        if (after < 0) throw AcquiringProblem.invalid("INVALID_PAGE");
        return tx.execute(status -> {
            var settlement = settlements.find(actor.clientId(), id, today()).orElseThrow(() -> AcquiringProblem.notFound("SETTLEMENT_NOT_FOUND"));
            var items = settlements.items(id, after, size + 1);
            return new SettlementDetails(settlement, settlements.unknownItems(id), items.size() > size ? items.subList(0, size) : items, items.size() > size ? after + size : null);
        });
    }
    /** Credits from the bank's account operations. */
    public void record(List<SettlementStore.Posting> credits) { if (!credits.isEmpty()) tx.executeWithoutResult(status -> settlements.postings(credits)); }

    private LocalDate today() { return LocalDate.now(clock.withZone(KYIV)); }
    private void read(Actor actor, UUID id) { access.require(actor, "ACQUIRING_READ", "READ", id); }
    private static void page(int size) { if (size < 1 || size > 200) throw AcquiringProblem.invalid("INVALID_PAGE_SIZE"); }
    private static void period(LocalDate from, LocalDate to, int days) {
        if (from == null || to == null || to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= days) throw AcquiringProblem.invalid("INVALID_PERIOD");
    }
}
