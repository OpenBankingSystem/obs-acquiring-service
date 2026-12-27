package ua.obs.acquiring.application;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import ua.obs.acquiring.domain.*;

/** Notifications to shops. They are written with the change itself and delivered later, at least once and in any order. */
@Service
public class ShopEvents {
    private final MerchantStore merchants;
    private final Tasks tasks;
    private final ShopNotifier notifier;
    private final SecretBox box;
    private final Json json;
    private final AcquiringProperties settings;
    private final TransactionOperations tx;
    private final Clock clock;
    private record Delivery(Tasks.Lease lease, String url, byte[] secret) { }

    public ShopEvents(MerchantStore merchants, Tasks tasks, ShopNotifier notifier, SecretBox box, Json json, AcquiringProperties settings, TransactionOperations tx, Clock clock) {
        this.merchants = merchants; this.tasks = tasks; this.notifier = notifier; this.box = box; this.json = json; this.settings = settings; this.tx = tx; this.clock = clock;
    }

    /** Only online payments: a terminal has already told the cashier. */
    void payment(String type, Payment payment, Refund refund, Instant now) {
        if (payment.channel() != Channel.ONLINE) return;
        var body = new LinkedHashMap<String, Object>();
        body.put("eventId", UUID.randomUUID()); body.put("type", type); body.put("occurredAt", now.toString()); body.put("paymentId", payment.id()); body.put("orderId", payment.orderId());
        body.put("state", payment.state()); body.put("amountMinor", payment.amountMinor()); body.put("currency", payment.currency()); body.put("refundedMinor", payment.refundedMinor());
        if (payment.declineCode() != null) body.put("declineCode", payment.declineCode());
        if (refund != null) { body.put("refundId", refund.id()); body.put("refundAmountMinor", refund.amountMinor()); }
        tasks.add(Tasks.Kind.NOTIFY, payment.merchantId(), new String(json.bytes(body), StandardCharsets.UTF_8), now);
    }

    /** False when nothing was due. */
    public boolean deliverNext() {
        var claimed = tx.execute(status -> {
            var lease = tasks.claim(Tasks.Kind.NOTIFY, clock.instant(), clock.instant().plus(settings.dispatchLease())).orElse(null);
            if (lease == null) return null;
            var merchant = merchants.lock(lease.subjectId()).orElseThrow();
            var secret = merchants.callbackSecret(merchant.id());
            return new Delivery(lease, merchant.callbackUrl(), secret.map(sealed -> box.open(merchant.id(), sealed)).orElse(null));
        });
        if (claimed == null) return false;
        // A shop that asked for no notifications reads the state itself.
        boolean unwanted = claimed.url() == null || claimed.secret() == null;
        boolean delivered = unwanted || notifier.send(claimed.url(), claimed.secret(), claimed.lease().payload());
        tx.executeWithoutResult(status -> {
            var lease = claimed.lease();
            if (!tasks.holds(lease, clock.instant())) return;
            if (delivered) tasks.done(lease);
            else if (lease.attempt() >= settings.notifyAttempts()) tasks.dead(lease);
            else tasks.retryAt(lease, clock.instant().plus(settings.delay(lease.attempt())));
        });
        return true;
    }
}
