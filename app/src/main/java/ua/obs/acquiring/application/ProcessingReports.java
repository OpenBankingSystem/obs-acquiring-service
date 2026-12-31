package ua.obs.acquiring.application;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ua.obs.acquiring.domain.*;

/** What the processing says happened. Growing versions and permanent IDs make repeated and late reports harmless. */
@Service
@Transactional
public class ProcessingReports {
    public record PaymentReport(String processingPaymentId, UUID paymentId, String processingMerchantId, Channel channel, long version, PaymentState state, long amountMinor, String currency,
            CardDetails card, String declineCode, String terminalId, Instant occurredAt) { }
    public record RefundReport(String processingRefundId, UUID refundId, String processingPaymentId, long amountMinor, String currency, String rejectionCode, Instant occurredAt, String contentHash) { }
    public record SettlementReport(String bankSettlementId, String processingMerchantId, long version, LocalDate date, String currency, long grossMinor, long returnedMinor, long feeMinor, long withheldMinor,
            long netMinor, String postingReference, List<Settlement.Item> items) { }
    private static final int MAX_ITEMS = 20_000;
    private final MerchantStore merchants;
    private final PaymentStore payments;
    private final SettlementStore settlements;
    private final Tasks tasks;
    private final ShopEvents events;
    private final AcquiringAudit audit;
    private final Json json;
    private final Clock clock;

    public ProcessingReports(MerchantStore merchants, PaymentStore payments, SettlementStore settlements, Tasks tasks, ShopEvents events, AcquiringAudit audit, Json json, Clock clock) {
        this.merchants = merchants; this.payments = payments; this.settlements = settlements; this.tasks = tasks; this.events = events; this.audit = audit; this.json = json; this.clock = clock;
    }

    public Payment payment(PaymentReport report) {
        boolean paid = report.state() == PaymentState.PAID;
        if (!Texts.token(report.processingPaymentId(), 128) || Texts.cardNumber(report.processingPaymentId()) || report.version() < 1 || report.amountMinor() < 1 || !Currencies.known(report.currency())
                || (report.channel() == Channel.ONLINE) != (report.paymentId() != null) || report.channel() == Channel.POS && !Texts.token(report.terminalId(), 64)
                || (report.state() == PaymentState.DECLINED) != (report.declineCode() != null) || report.declineCode() != null && !Texts.code(report.declineCode()) || paid && report.card() == null)
            throw AcquiringProblem.invalid("INVALID_PAYMENT_REPORT");
        var merchant = merchant(report.processingMerchantId());
        if (merchant.terms().channel() != report.channel()) throw AcquiringProblem.conflict("PAYMENT_CHANNEL_MISMATCH");
        var fingerprint = Hashes.sha256(json.bytes(report));
        var known = payments.lockByProcessingId(report.processingPaymentId()).orElse(null);
        if (known == null && report.channel() == Channel.ONLINE) {
            // The answer with the processing's ID may still be on its way to us.
            known = payments.lock(report.paymentId()).orElseThrow(() -> AcquiringProblem.notFound("PAYMENT_NOT_FOUND"));
            if (known.processingPaymentId() != null && !known.processingPaymentId().equals(report.processingPaymentId())) throw AcquiringProblem.conflict("PROCESSING_PAYMENT_ID_MISMATCH");
        }
        if (known == null) {
            var created = new Payment(null, merchant.id(), merchant.clientId(), Channel.POS, null, null, report.amountMinor(), report.currency(), null, null, null, report.processingPaymentId(), report.terminalId(),
                    report.state(), report.version(), report.card(), report.declineCode(), 0, report.occurredAt(), null, paid ? report.occurredAt() : null, fingerprint);
            return payments.insert(created).orElseThrow();
        }
        if (!known.merchantId().equals(merchant.id()) || known.channel() != report.channel() || report.paymentId() != null && !report.paymentId().equals(known.id())) throw AcquiringProblem.conflict("PAYMENT_IDENTITY_CHANGED");
        if (known.amountMinor() != report.amountMinor() || !known.currency().equals(report.currency())) throw AcquiringProblem.conflict("PAYMENT_AMOUNT_MISMATCH");
        if (report.version() < known.version()) return known;
        if (known.channel() == Channel.POS && !report.terminalId().equals(known.terminalId())) throw AcquiringProblem.conflict("PAYMENT_IDENTITY_CHANGED");
        if (report.version() == known.version() && known.reportFingerprint() != null) {
            if (!fingerprint.equals(known.reportFingerprint())) throw AcquiringProblem.conflict("PAYMENT_VERSION_REUSED");
            return known;
        }
        var next = new Payment(known.id(), known.merchantId(), known.clientId(), known.channel(), known.orderId(), known.fingerprint(), known.amountMinor(), known.currency(), known.description(), known.returnUrl(),
                known.checkoutUrl(), report.processingPaymentId(), report.terminalId(), report.state(), report.version(), report.card() == null ? known.card() : report.card(), report.declineCode(), known.refundedMinor(),
                known.createdAt(), known.expiresAt(), known.paidAt() != null ? known.paidAt() : paid ? report.occurredAt() : null, fingerprint);
        if (report.version() == known.version()) {
            // Legacy rows predate the report hash. Do not infer a processor change from local expiry.
            boolean sameState = known.state() == report.state() || known.state() == PaymentState.EXPIRED && report.state() == PaymentState.DECLINED;
            if (!sameState || !java.util.Objects.equals(known.declineCode(), next.declineCode())
                    || !java.util.Objects.equals(known.terminalId(), next.terminalId()) || !java.util.Objects.equals(known.card(), next.card()))
                throw AcquiringProblem.conflict("PAYMENT_VERSION_REUSED");
            return known;
        }
        if (!known.state().canBecome(report.state())) throw AcquiringProblem.conflict("INVALID_PAYMENT_STATE");
        payments.update(next);
        if (next.state() != known.state()) events.payment("PAYMENT_" + next.state(), next, null, now());
        return next;
    }

    public Refund refund(String workload, RefundReport report) {
        if (!Texts.token(report.processingRefundId(), 128) || Texts.cardNumber(report.processingRefundId()) || report.amountMinor() < 1 || report.rejectionCode() != null && !Texts.code(report.rejectionCode())) throw AcquiringProblem.invalid("INVALID_REFUND_REPORT");
        // The jobs lock in the same order: the task, then the payment, which orders every change of its refunds.
        boolean submitted = report.refundId() != null && tasks.lockSubmitted(Tasks.Kind.REFUND, report.refundId());
        var payment = payments.lockByProcessingId(report.processingPaymentId()).orElseThrow(() -> AcquiringProblem.conflict("PAYMENT_NOT_KNOWN_YET"));
        var known = report.refundId() == null ? payments.refundByProcessingId(report.processingRefundId()).orElse(null)
                : payments.lockRefund(report.refundId()).orElseThrow(() -> AcquiringProblem.notFound("REFUND_NOT_FOUND"));
        if (known == null) {
            if (report.rejectionCode() != null) throw AcquiringProblem.invalid("INVALID_REFUND_REPORT");
            if (!payment.currency().equals(report.currency())) throw AcquiringProblem.conflict("REFUND_AMOUNT_MISMATCH");
            // Made at the terminal or by the bank. It has happened, so it is recorded even if it exceeds the payment.
            var made = payments.insert(new Refund(null, payment.id(), payment.clientId(), null, report.amountMinor(), report.currency(), null, RefundState.EXECUTED, 1, null, null, null,
                    report.processingRefundId(), null, report.occurredAt(), now()));
            return executed(workload, payment, made);
        }
        if (!known.paymentId().equals(payment.id()) || known.amountMinor() != report.amountMinor() || !known.currency().equals(report.currency())) throw AcquiringProblem.conflict("REFUND_AMOUNT_MISMATCH");
        if (known.state() == RefundState.QUEUED || known.state() == RefundState.SENDING || known.retryable()) {
            // Without the hash the processing repeats the report until the acceptance is stored.
            if (!submitted || report.contentHash() == null) throw AcquiringProblem.conflict("ACCEPTANCE_NOT_RECORDED");
            if (!report.contentHash().equals(known.hash())) throw AcquiringProblem.conflict("CONTENT_HASH_MISMATCH");
            known = known.acceptedLate(report.processingRefundId(), now());
            payments.update(known);
            recorded(workload, "REFUND_ACCEPTED", known, null);
            tasks.finish(Tasks.Kind.REFUND, known.id());
        }
        if (!report.processingRefundId().equals(known.processingRefundId())) throw AcquiringProblem.conflict("PROCESSING_REFUND_ID_MISMATCH");
        if (known.state() == RefundState.EXECUTED && report.rejectionCode() == null || known.state() == RefundState.REJECTED && report.rejectionCode() != null && report.rejectionCode().equals(known.failureCode())) return known;
        var next = report.rejectionCode() == null ? known.executed(now()) : known.rejected(report.rejectionCode(), now());
        payments.update(next);
        if (next.state() == RefundState.EXECUTED) return executed(workload, payment, next);
        recorded(workload, "REFUND_REJECTED", next, next.failureCode());
        return next;
    }
    private Refund executed(String workload, Payment payment, Refund refund) {
        var after = new Payment(payment.id(), payment.merchantId(), payment.clientId(), payment.channel(), payment.orderId(), payment.fingerprint(), payment.amountMinor(), payment.currency(), payment.description(),
                payment.returnUrl(), payment.checkoutUrl(), payment.processingPaymentId(), payment.terminalId(), payment.state(), payment.version(), payment.card(), payment.declineCode(),
                Math.addExact(payment.refundedMinor(), refund.amountMinor()), payment.createdAt(), payment.expiresAt(), payment.paidAt(), payment.reportFingerprint());
        payments.update(after);
        recorded(workload, "REFUND_EXECUTED", refund, null);
        events.payment("REFUND_EXECUTED", after, refund, now());
        return refund;
    }
    private void recorded(String workload, String action, Refund refund, String code) {
        merchants.record(refund.id(), new HistoryEntry(refund.revision(), refund.state().name(), action, workload, code, now()));
        audit.byOther(AcquiringAudit.Kind.WORKLOAD, workload, action, "UPDATE", Refunds.subject(refund), code);
    }

    public long terminal(MerchantStore.Terminal terminal, String processingMerchantId) {
        if (!Texts.token(terminal.id(), 64) || terminal.version() < 1 || !Texts.line(terminal.model(), 100) || !Texts.line(terminal.address(), 255)) throw AcquiringProblem.invalid("INVALID_TERMINAL");
        var merchant = merchant(processingMerchantId);
        if (merchant.terms().channel() != Channel.POS) throw AcquiringProblem.conflict("POS_MERCHANT_REQUIRED");
        return merchants.terminal(new MerchantStore.Terminal(terminal.id(), merchant.id(), terminal.version(), terminal.state(), terminal.model(), terminal.address()));
    }

    public long settlement(SettlementReport report) {
        if (!Texts.token(report.bankSettlementId(), 128) || report.version() < 1 || report.date() == null || !Currencies.known(report.currency()) || report.items().size() > MAX_ITEMS
                || report.grossMinor() < 0 || report.returnedMinor() < 0 || report.postingReference() != null && !Texts.line(report.postingReference(), 255)) throw AcquiringProblem.invalid("INVALID_SETTLEMENT");
        var merchant = merchant(report.processingMerchantId());
        var known = settlements.lock(report.bankSettlementId()).orElse(null);
        if (known != null && !known.merchantId().equals(merchant.id())) throw AcquiringProblem.conflict("SETTLEMENT_MERCHANT_MISMATCH");
        var fingerprint = Hashes.sha256(json.bytes(report));
        if (known != null && report.version() < known.version()) return known.version();
        if (known != null && report.version() == known.version()) {
            if (!known.fingerprint().equals(fingerprint)) throw AcquiringProblem.conflict("SETTLEMENT_VERSION_REUSED");
            return known.version();
        }
        settlements.save(new Settlement(null, report.bankSettlementId(), merchant.id(), merchant.clientId(), merchant.terms().settlementAccountId(), report.version(), report.date(), report.currency(), report.grossMinor(),
                report.returnedMinor(), report.feeMinor(), report.withheldMinor(), report.netMinor(), report.postingReference(),
                Settlement.discrepancies(report.grossMinor(), report.returnedMinor(), report.feeMinor(), report.withheldMinor(), report.netMinor(), report.items()), null, null), fingerprint, report.items());
        return report.version();
    }

    private Merchant merchant(String processingId) { return merchants.byProcessingId(processingId).orElseThrow(Merchants::notFound); }
    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }
}
