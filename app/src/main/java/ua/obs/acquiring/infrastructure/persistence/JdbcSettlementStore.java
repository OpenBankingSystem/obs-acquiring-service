package ua.obs.acquiring.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import ua.obs.acquiring.application.SettlementStore;
import ua.obs.acquiring.domain.Settlement;
import ua.obs.acquiring.domain.Settlement.Credit;
import ua.obs.acquiring.domain.Settlement.ItemType;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
class JdbcSettlementStore implements SettlementStore {
    /** The credit is compared on every read, so it does not matter which came first: the settlement or the posting. */
    private static final String SELECT = """
            SELECT s.settlement_id, s.bank_settlement_id, s.merchant_id, s.client_id, s.account_id, s.version, s.settlement_date, s.currency, s.gross_minor, s.returned_minor, s.fee_minor, s.withheld_minor, s.net_minor,
                s.posting_reference, s.discrepancies, p.amount_minor, p.currency
            FROM acquiring.settlements s LEFT JOIN acquiring.postings p ON p.account_id = s.account_id AND p.client_id = s.client_id AND p.bank_operation_id = s.posting_reference\s""";
    private final JdbcClient sql;
    private final JdbcTemplate batch;
    private final JsonMapper json;
    JdbcSettlementStore(JdbcClient sql, JdbcTemplate batch, JsonMapper json) { this.sql = sql; this.batch = batch; this.json = json; }

    @Override public Optional<Stored> lock(String bankSettlementId) {
        sql.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(?, 0))").param("acquiring:settlement:" + bankSettlementId).query(Integer.class).single();
        return sql.sql("SELECT merchant_id, version, fingerprint FROM acquiring.settlements WHERE bank_settlement_id = ?").param(bankSettlementId)
                .query((row, n) -> new Stored(row.getObject(1, UUID.class), row.getLong(2), row.getString(3))).optional();
    }
    @Override public void save(Settlement s, String fingerprint, List<Settlement.Item> items) {
        // The shop and its account stay those of the first report.
        var id = sql.sql("""
                INSERT INTO acquiring.settlements (bank_settlement_id, merchant_id, client_id, account_id, version, settlement_date, currency, gross_minor, returned_minor, fee_minor, withheld_minor, net_minor, posting_reference,
                    discrepancies, fingerprint) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (bank_settlement_id) DO UPDATE SET version = excluded.version, settlement_date = excluded.settlement_date, currency = excluded.currency, gross_minor = excluded.gross_minor,
                    returned_minor = excluded.returned_minor, fee_minor = excluded.fee_minor, withheld_minor = excluded.withheld_minor, net_minor = excluded.net_minor, posting_reference = excluded.posting_reference,
                    discrepancies = excluded.discrepancies, fingerprint = excluded.fingerprint
                RETURNING settlement_id""").params(Arrays.asList(s.bankSettlementId(), s.merchantId(), s.clientId(), s.accountId(), s.version(), s.date(), s.currency(), s.grossMinor(), s.returnedMinor(), s.feeMinor(),
                s.withheldMinor(), s.netMinor(), s.postingReference(), json.writeValueAsString(s.discrepancies()), fingerprint)).query(UUID.class).single();
        sql.sql("DELETE FROM acquiring.settlement_items WHERE settlement_id = ?").param(id).update();
        var rows = new ArrayList<Object[]>();
        for (var item : items) rows.add(new Object[] {id, rows.size() + 1, item.type().name(), item.reference(), item.amountMinor(), item.feeMinor()});
        batch.batchUpdate("INSERT INTO acquiring.settlement_items (settlement_id, position, type, reference, amount_minor, fee_minor) VALUES (?, ?, ?, ?, ?, ?)", rows);
    }
    @Override public List<Settlement> list(UUID clientId, UUID merchantId, LocalDate from, LocalDate to, int page, int size, LocalDate today) {
        var merchant = merchantId == null ? null : merchantId.toString();
        return sql.sql(SELECT + "WHERE s.client_id = ? AND (CAST(? AS uuid) IS NULL OR s.merchant_id = CAST(? AS uuid)) AND s.settlement_date BETWEEN ? AND ? ORDER BY s.settlement_date DESC, s.settlement_id DESC LIMIT ? OFFSET ?")
                .params(Arrays.asList(clientId, merchant, merchant, from, to, size, (long) page * size)).query((row, n) -> map(row, today)).list();
    }
    @Override public Optional<Settlement> find(UUID clientId, UUID id, LocalDate today) {
        return sql.sql(SELECT + "WHERE s.client_id = ? AND s.settlement_id = ?").params(clientId, id).query((row, n) -> map(row, today)).optional();
    }
    @Override public List<ItemView> items(UUID id, int after, int limit) {
        return sql.sql("""
                SELECT i.type, i.reference, coalesce(p.payment_id, r.refund_id), i.amount_minor, i.fee_minor FROM acquiring.settlement_items i JOIN acquiring.settlements s ON s.settlement_id = i.settlement_id
                LEFT JOIN acquiring.payments p ON i.type <> 'REFUND' AND p.processing_payment_id = i.reference AND p.merchant_id = s.merchant_id
                LEFT JOIN acquiring.refunds r ON i.type = 'REFUND' AND r.processing_refund_id = i.reference AND r.client_id = s.client_id
                    AND EXISTS (SELECT 1 FROM acquiring.payments sale WHERE sale.payment_id = r.payment_id AND sale.merchant_id = s.merchant_id)
                WHERE i.settlement_id = ? AND i.position > ? ORDER BY i.position LIMIT ?""").params(id, after, limit)
                .query((row, n) -> new ItemView(ItemType.valueOf(row.getString(1)), row.getString(2), row.getObject(3, UUID.class), row.getLong(4), row.getLong(5), row.getObject(3) == null)).list();
    }
    @Override public long unknownItems(UUID id) {
        return sql.sql("""
                SELECT count(*) FROM acquiring.settlement_items i JOIN acquiring.settlements s ON s.settlement_id = i.settlement_id WHERE i.settlement_id = ?
                    AND NOT EXISTS (SELECT 1 FROM acquiring.payments p WHERE i.type <> 'REFUND' AND p.processing_payment_id = i.reference AND p.merchant_id = s.merchant_id)
                    AND NOT EXISTS (SELECT 1 FROM acquiring.refunds r JOIN acquiring.payments sale ON sale.payment_id = r.payment_id
                        WHERE i.type = 'REFUND' AND r.processing_refund_id = i.reference AND r.client_id = s.client_id AND sale.merchant_id = s.merchant_id)""").param(id).query(Long.class).single();
    }
    @Override public void postings(List<Posting> postings) {
        batch.batchUpdate("""
                INSERT INTO acquiring.postings (account_id, bank_operation_id, client_id, amount_minor, currency, booking_date) SELECT ?, ?, ?, ?, ?, ?
                WHERE EXISTS (SELECT 1 FROM acquiring.merchants m WHERE m.client_id = ? AND m.terms ->> 'settlementAccountId' = ? AND m.state NOT IN ('DRAFT','READY','CANCELLED','REJECTED')) ON CONFLICT DO NOTHING""",
                postings.stream().map(p -> new Object[] {p.accountId(), p.bankOperationId(), p.clientId(), p.amountMinor(), p.currency(), p.bookingDate(), p.clientId(), p.accountId().toString()}).toList());
    }

    private Settlement map(ResultSet row, LocalDate today) throws SQLException {
        long net = row.getLong(13); var date = row.getObject(7, LocalDate.class); var currency = row.getString(8);
        long amount = row.getLong(16); Long credited = row.wasNull() ? null : amount;
        // A bank has until the end of the next day.
        var credit = credited != null ? credited == net && currency.equals(row.getString(17)) ? Credit.CREDITED : Credit.MISMATCH : net <= 0 ? Credit.NOTHING_DUE : date.isBefore(today.minusDays(1)) ? Credit.OVERDUE : Credit.EXPECTED;
        return new Settlement(row.getObject(1, UUID.class), row.getString(2), row.getObject(3, UUID.class), row.getObject(4, UUID.class), row.getObject(5, UUID.class), row.getLong(6), date, currency, row.getLong(9), row.getLong(10),
                row.getLong(11), row.getLong(12), net, row.getString(14), List.of(json.readValue(row.getString(15), String[].class)), credit, credited);
    }
}
