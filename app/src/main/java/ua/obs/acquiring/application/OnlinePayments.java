package ua.obs.acquiring.application;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import ua.obs.acquiring.domain.*;

/** Called by the shop's server with its key. Buyers never come here: they pay on the processing's page. */
@Service
public class OnlinePayments {
    /** A buyer may finish 3-D Secure in the last second. */
    private static final Duration GRACE = Duration.ofMinutes(10);
    private final MerchantStore merchants;
    private final PaymentStore payments;
    private final Processor processor;
    private final ShopEvents events;
    private final Json json;
    private final TransactionOperations tx;
    private final Clock clock;

    public OnlinePayments(MerchantStore merchants, PaymentStore payments, Processor processor, ShopEvents events, Json json, TransactionOperations tx, Clock clock) {
        this.merchants = merchants; this.payments = payments; this.processor = processor; this.events = events; this.json = json; this.tx = tx; this.clock = clock;
    }

    /** The shop the key belongs to. */
    public Merchant authenticate(String key) {
        if (key == null || !key.matches(Merchants.KEY_PREFIX + "[A-Za-z0-9_-]{43}")) throw unauthenticated();
        return tx.execute(status -> merchants.byKey(Hashes.sha256(key.getBytes(StandardCharsets.US_ASCII)))).orElseThrow(OnlinePayments::unauthenticated);
    }
    public Payment create(Merchant merchant, PaymentOrder requested) {
        var order = requested.checked();
        if (merchant.state() != MerchantState.ACTIVE) throw AcquiringProblem.forbidden("MERCHANT_NOT_ACTIVE");
        if (!processor.configured()) throw AcquiringProblem.unavailable("PROCESSING_NOT_CONFIGURED");
        var fingerprint = Hashes.sha256(json.bytes(order)); var now = now();
        var payment = tx.execute(status -> {
            // Authentication can precede a concurrent suspension. Order creation and suspension share this lock.
            var current = merchants.lock(merchant.clientId(), merchant.id()).orElseThrow(OnlinePayments::unauthenticated);
            if (!current.online() || current.state() != MerchantState.ACTIVE) throw AcquiringProblem.forbidden("MERCHANT_NOT_ACTIVE");
            return payments.insert(new Payment(null, current.id(), current.clientId(), Channel.ONLINE, order.orderId(), fingerprint, order.amountMinor(), order.currency(), order.description(),
                    order.returnUrl(), null, null, null, PaymentState.CREATED, 0, null, null, 0, now, now.plus(Duration.ofMinutes(order.expiresInMinutes())), null, null))
                    .orElseGet(() -> payments.byOrder(current.id(), order.orderId()).orElseThrow());
        });
        if (!payment.fingerprint().equals(fingerprint)) throw AcquiringProblem.conflict("ORDER_ID_USED");
        // A decline can reach us before a lost OpenCheckout reply. Recover the same page until expiry.
        boolean recoverPage = order.savedCardId() == null && payment.state() == PaymentState.DECLINED;
        if (payment.checkoutUrl() != null || order.savedCardId() != null && payment.processingPaymentId() != null
                || payment.state() != PaymentState.CREATED && !recoverPage || !now.isBefore(payment.expiresAt())) return payment;
        // If this answer is lost, the shop repeats the order and the processing returns the same page.
        var checkout = processor.open(merchant, payment, order);
        return tx.execute(status -> {
            var current = payments.lock(payment.id()).orElseThrow();
            if (current.checkoutUrl() != null) return current;
            if (current.processingPaymentId() != null && !current.processingPaymentId().equals(checkout.processingPaymentId())) throw AcquiringProblem.unavailable("INVALID_PROCESSING_RESPONSE");
            var opened = new Payment(current.id(), current.merchantId(), current.clientId(), current.channel(), current.orderId(), current.fingerprint(), current.amountMinor(), current.currency(), current.description(),
                    current.returnUrl(), checkout.url(), checkout.processingPaymentId(), current.terminalId(), current.state(), current.version(), current.card(), current.declineCode(), current.refundedMinor(), current.createdAt(), current.expiresAt(), current.paidAt(), current.reportFingerprint());
            payments.update(opened);
            return opened;
        });
    }
    public List<SavedCard> cards(Merchant merchant, String customerId) { return processor.cards(known(merchant), customer(customerId)); }
    public void deleteCard(Merchant merchant, String customerId, UUID cardId) { processor.deleteCard(known(merchant), customer(customerId), cardId); }
    /** Also a suspended shop must be able to delete cards. */
    private Merchant known(Merchant merchant) {
        if (merchant.processingMerchantId() == null) throw AcquiringProblem.forbidden("MERCHANT_NOT_ACTIVE");
        if (!processor.configured()) throw AcquiringProblem.unavailable("PROCESSING_NOT_CONFIGURED");
        return merchant;
    }
    private static String customer(String id) { if (!Texts.token(id, 64)) throw AcquiringProblem.invalid("INVALID_CUSTOMER_ID"); return id; }
    public Payment get(Merchant merchant, UUID id) {
        return tx.execute(status -> payments.find(merchant.clientId(), id)).filter(payment -> payment.merchantId().equals(merchant.id())).orElseThrow(() -> AcquiringProblem.notFound("PAYMENT_NOT_FOUND"));
    }
    /** A payment that is reported as paid later still becomes PAID. */
    public int expire() {
        return tx.execute(status -> {
            var now = now(); var due = payments.lockExpired(now.minus(GRACE), 100);
            for (var payment : due) {
                var expired = new Payment(payment.id(), payment.merchantId(), payment.clientId(), payment.channel(), payment.orderId(), payment.fingerprint(), payment.amountMinor(), payment.currency(), payment.description(),
                        payment.returnUrl(), payment.checkoutUrl(), payment.processingPaymentId(), payment.terminalId(), PaymentState.EXPIRED, payment.version(), payment.card(), payment.declineCode(),
                        payment.refundedMinor(), payment.createdAt(), payment.expiresAt(), null, payment.reportFingerprint());
                payments.update(expired);
                events.payment("PAYMENT_EXPIRED", expired, null, now);
            }
            return due.size();
        });
    }
    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }
    private static AcquiringProblem unauthenticated() { return new AcquiringProblem(AcquiringProblem.Kind.UNAUTHENTICATED, "INVALID_MERCHANT_KEY"); }
}
