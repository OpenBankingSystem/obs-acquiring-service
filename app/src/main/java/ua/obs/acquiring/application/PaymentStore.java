package ua.obs.acquiring.application;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import ua.obs.acquiring.domain.*;

/** Must be called inside a transaction. */
public interface PaymentStore {
    record Filter(UUID merchantId, PaymentState state, LocalDate from, LocalDate to) { }
    record Total(UUID merchantId, String currency, long payments, BigInteger paidMinor, BigInteger refundedMinor) { }

    /** Empty when the shop already has this order. */
    Optional<Payment> insert(Payment payment);
    void update(Payment payment);
    Optional<Payment> find(UUID clientId, UUID id);
    Optional<Payment> lock(UUID id);
    Optional<Payment> byOrder(UUID merchantId, String orderId);
    /** Serializes reports about one payment of the processing, also before the first one. */
    Optional<Payment> lockByProcessingId(String processingPaymentId);
    List<Payment> list(UUID clientId, Filter filter, UUID before, int limit);
    void each(UUID clientId, Filter filter, int limit, Consumer<Payment> row);
    List<Total> totals(UUID clientId, Filter filter);
    List<Payment> lockExpired(Instant now, int limit);

    Refund insert(Refund refund);
    void update(Refund refund);
    Optional<Refund> findRefund(UUID clientId, UUID id);
    Optional<UUID> paymentOf(UUID refundId);
    Optional<Refund> lockRefund(UUID id);
    Optional<Refund> refundByProcessingId(String processingRefundId);
    List<Refund> refunds(UUID paymentId);
    List<Refund> listRefunds(UUID clientId, RefundState state, UUID before, int limit);
}
