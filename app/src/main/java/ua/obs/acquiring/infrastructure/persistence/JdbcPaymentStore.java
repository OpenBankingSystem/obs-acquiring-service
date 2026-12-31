package ua.obs.acquiring.infrastructure.persistence;

import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import ua.obs.acquiring.application.PaymentStore;
import ua.obs.acquiring.domain.*;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
class JdbcPaymentStore implements PaymentStore {
    private static final ZoneId KYIV = ZoneId.of("Europe/Kyiv");
    private static final String PAYMENT = """
            SELECT payment_id, merchant_id, client_id, channel, order_id, fingerprint, amount_minor, currency, description, return_url, checkout_url, processing_payment_id, terminal_id, state, version, card,
                decline_code, refunded_minor, created_at, expires_at, paid_at, report_fingerprint FROM acquiring.payments\s""";
    private static final String REFUND = """
            SELECT refund_id, payment_id, client_id, created_by, amount_minor, currency, reason, state, revision, signed_content, content_hash, signing, processing_refund_id, failure_code, created_at, updated_at
                FROM acquiring.refunds\s""";
    private static final String FILTER = """
            WHERE client_id = :client AND created_at >= :from AND created_at < :to AND (CAST(:merchant AS uuid) IS NULL OR merchant_id = CAST(:merchant AS uuid)) AND (CAST(:state AS varchar) IS NULL OR state = :state)\s""";
    private final JdbcClient sql;
    private final JsonMapper json;
    JdbcPaymentStore(JdbcClient sql, JsonMapper json) { this.sql = sql; this.json = json; }

    @Override public Optional<Payment> insert(Payment p) {
        return sql.sql("""
                INSERT INTO acquiring.payments (merchant_id, client_id, channel, order_id, fingerprint, amount_minor, currency, description, return_url, processing_payment_id, terminal_id, state, version, card, decline_code,
                    created_at, expires_at, paid_at, report_fingerprint) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?) ON CONFLICT (merchant_id, order_id) DO NOTHING RETURNING payment_id""")
                .params(Arrays.asList(p.merchantId(), p.clientId(), p.channel().name(), p.orderId(), p.fingerprint(), p.amountMinor(), p.currency(), p.description(), p.returnUrl(), p.processingPaymentId(), p.terminalId(),
                        p.state().name(), p.version(), write(p.card()), p.declineCode(), Timestamp.from(p.createdAt()), timestamp(p.expiresAt()), timestamp(p.paidAt()), p.reportFingerprint()))
                .query(UUID.class).optional().flatMap(id -> one("WHERE payment_id = ?", id));
    }
    @Override public void update(Payment p) {
        sql.sql("UPDATE acquiring.payments SET checkout_url = ?, processing_payment_id = ?, terminal_id = ?, state = ?, version = ?, card = ?::jsonb, decline_code = ?, refunded_minor = ?, paid_at = ?, report_fingerprint = ? WHERE payment_id = ?")
                .params(Arrays.asList(p.checkoutUrl(), p.processingPaymentId(), p.terminalId(), p.state().name(), p.version(), write(p.card()), p.declineCode(), p.refundedMinor(), timestamp(p.paidAt()), p.reportFingerprint(), p.id())).update();
    }
    @Override public Optional<Payment> find(UUID clientId, UUID id) { return one("WHERE client_id = ? AND payment_id = ?", clientId, id); }
    @Override public Optional<Payment> lock(UUID id) { return one("WHERE payment_id = ? FOR UPDATE", id); }
    @Override public Optional<Payment> byOrder(UUID merchantId, String orderId) { return one("WHERE merchant_id = ? AND order_id = ?", merchantId, orderId); }
    @Override public Optional<Payment> lockByProcessingId(String id) {
        sql.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(?, 0))").param("acquiring:payment:" + id).query(Integer.class).single();
        return one("WHERE processing_payment_id = ? FOR UPDATE", id);
    }
    private Optional<Payment> one(String where, Object... params) { return sql.sql(PAYMENT + where).params(params).query(this::payment).optional(); }

    @Override public List<Payment> list(UUID clientId, Filter filter, UUID before, int limit) {
        return filtered(PAYMENT + FILTER + "AND (CAST(:before AS uuid) IS NULL OR payment_id < CAST(:before AS uuid)) ORDER BY payment_id DESC LIMIT :limit", clientId, filter)
                .param("before", before == null ? null : before.toString()).param("limit", limit).query(this::payment).list();
    }
    @Override public void each(UUID clientId, Filter filter, int limit, Consumer<Payment> row) {
        try (var rows = filtered(PAYMENT + FILTER + "ORDER BY payment_id LIMIT :limit", clientId, filter).param("limit", limit).withFetchSize(500).query(this::payment).stream()) { rows.forEach(row); }
    }
    @Override public List<Total> totals(UUID clientId, Filter filter) {
        return filtered("SELECT merchant_id, currency, count(*), coalesce(sum(amount_minor) FILTER (WHERE state = 'PAID'), 0)::text, coalesce(sum(refunded_minor), 0)::text FROM acquiring.payments " + FILTER
                + "GROUP BY 1, 2 ORDER BY 1, 2", clientId, filter).query((row, n) -> new Total(row.getObject(1, UUID.class), row.getString(2), row.getLong(3), new BigInteger(row.getString(4)), new BigInteger(row.getString(5)))).list();
    }
    private JdbcClient.StatementSpec filtered(String query, UUID clientId, Filter filter) {
        return sql.sql(query).param("client", clientId).param("from", start(filter.from())).param("to", start(filter.to().plusDays(1))).param("merchant", filter.merchantId() == null ? null : filter.merchantId().toString())
                .param("state", filter.state() == null ? null : filter.state().name());
    }
    private static Timestamp start(LocalDate day) { return Timestamp.from(day.atStartOfDay(KYIV).toInstant()); }
    @Override public List<Payment> lockExpired(Instant now, int limit) {
        return sql.sql(PAYMENT + "WHERE state IN ('CREATED','DECLINED') AND expires_at < ? ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED").params(Timestamp.from(now), limit).query(this::payment).list();
    }

    @Override public Refund insert(Refund r) {
        var id = sql.sql("""
                INSERT INTO acquiring.refunds (payment_id, client_id, created_by, amount_minor, currency, reason, state, revision, signed_content, content_hash, processing_refund_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING refund_id""").params(Arrays.asList(r.paymentId(), r.clientId(), r.createdBy(), r.amountMinor(), r.currency(), r.reason(), r.state().name(), r.revision(), r.content(),
                r.hash(), r.processingRefundId(), Timestamp.from(r.createdAt()), Timestamp.from(r.updatedAt()))).query(UUID.class).single();
        return refund("WHERE refund_id = ?", id).orElseThrow();
    }
    @Override public void update(Refund r) {
        sql.sql("UPDATE acquiring.refunds SET state = ?, revision = ?, signing = ?::jsonb, processing_refund_id = ?, failure_code = ?, updated_at = ? WHERE refund_id = ?")
                .params(Arrays.asList(r.state().name(), r.revision(), write(r.signing()), r.processingRefundId(), r.failureCode(), Timestamp.from(r.updatedAt()), r.id())).update();
    }
    @Override public Optional<Refund> findRefund(UUID clientId, UUID id) { return refund("WHERE client_id = ? AND refund_id = ?", clientId, id); }
    @Override public Optional<UUID> paymentOf(UUID refundId) { return sql.sql("SELECT payment_id FROM acquiring.refunds WHERE refund_id = ?").param(refundId).query(UUID.class).optional(); }
    @Override public Optional<Refund> lockRefund(UUID id) { return refund("WHERE refund_id = ? FOR UPDATE", id); }
    @Override public Optional<Refund> refundByProcessingId(String id) { return refund("WHERE processing_refund_id = ? FOR UPDATE", id); }
    @Override public List<Refund> refunds(UUID paymentId) { return sql.sql(REFUND + "WHERE payment_id = ? ORDER BY refund_id").param(paymentId).query(this::refundRow).list(); }
    @Override public List<Refund> listRefunds(UUID clientId, RefundState state, UUID before, int limit) {
        var name = state == null ? null : state.name(); var id = before == null ? null : before.toString();
        return sql.sql(REFUND + "WHERE client_id = ? AND (CAST(? AS varchar) IS NULL OR state = ?) AND (CAST(? AS uuid) IS NULL OR refund_id < CAST(? AS uuid)) ORDER BY refund_id DESC LIMIT ?")
                .params(Arrays.asList(clientId, name, name, id, id, limit)).query(this::refundRow).list();
    }
    private Optional<Refund> refund(String where, Object... params) { return sql.sql(REFUND + where).params(params).query(this::refundRow).optional(); }

    private Payment payment(ResultSet row, int n) throws SQLException {
        var card = row.getString(16);
        return new Payment(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getObject(3, UUID.class), Channel.valueOf(row.getString(4)), row.getString(5), row.getString(6), row.getLong(7), row.getString(8), row.getString(9),
                row.getString(10), row.getString(11), row.getString(12), row.getString(13), PaymentState.valueOf(row.getString(14)), row.getLong(15), card == null ? null : json.readValue(card, CardDetails.class), row.getString(17), row.getLong(18),
                row.getTimestamp(19).toInstant(), JdbcMerchantStore.instant(row, 20), JdbcMerchantStore.instant(row, 21), row.getString(22));
    }
    private Refund refundRow(ResultSet row, int n) throws SQLException {
        var signing = row.getString(12);
        return new Refund(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getObject(3, UUID.class), row.getObject(4, UUID.class), row.getLong(5), row.getString(6), row.getString(7), RefundState.valueOf(row.getString(8)), row.getLong(9),
                row.getBytes(10), row.getString(11), signing == null ? null : json.readValue(signing, SigningRequest.class), row.getString(13), row.getString(14), row.getTimestamp(15).toInstant(), row.getTimestamp(16).toInstant());
    }
    private String write(Object value) { return value == null ? null : json.writeValueAsString(value); }
    private static Timestamp timestamp(Instant value) { return value == null ? null : Timestamp.from(value); }
}
