package ua.obs.acquiring.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import ua.obs.acquiring.application.MerchantStore;
import ua.obs.acquiring.domain.*;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
class JdbcMerchantStore implements MerchantStore {
    private static final String SELECT = """
            SELECT m.merchant_id, m.client_id, m.created_by, m.terms, m.state, m.revision, m.iban, m.signed_content, m.content_hash, m.signing, m.tariff, m.processing_merchant_id, m.decision_code,
                m.callback_url, m.callback_secret IS NOT NULL, m.created_at, m.updated_at FROM acquiring.merchants m\s""";
    private final JdbcClient sql;
    private final JsonMapper json;
    JdbcMerchantStore(JdbcClient sql, JsonMapper json) { this.sql = sql; this.json = json; }

    @Override public Merchant insert(Merchant merchant) {
        var id = sql.sql("INSERT INTO acquiring.merchants (client_id, created_by, terms, state, revision, created_at, updated_at) VALUES (?, ?, ?::jsonb, ?, ?, ?, ?) RETURNING merchant_id")
                .params(merchant.clientId(), merchant.createdBy(), json.writeValueAsString(merchant.terms()), merchant.state().name(), merchant.revision(), Timestamp.from(merchant.createdAt()), Timestamp.from(merchant.updatedAt()))
                .query(UUID.class).single();
        return one("WHERE m.merchant_id = ?", id).orElseThrow();
    }
    @Override public void update(Merchant merchant) {
        try {
            sql.sql("""
                    UPDATE acquiring.merchants SET terms = ?::jsonb, state = ?, revision = ?, iban = ?, signed_content = ?, content_hash = ?, signing = ?::jsonb, tariff = ?::jsonb, processing_merchant_id = ?,
                        decision_code = ?, updated_at = ? WHERE merchant_id = ?""")
                    .params(Arrays.asList(json.writeValueAsString(merchant.terms()), merchant.state().name(), merchant.revision(), merchant.iban(), merchant.content(), merchant.hash(), write(merchant.signing()),
                            write(merchant.tariff()), merchant.processingMerchantId(), merchant.decisionCode(), Timestamp.from(merchant.updatedAt()), merchant.id())).update();
        } catch (DuplicateKeyException used) { throw AcquiringProblem.conflict("PROCESSING_MERCHANT_ID_USED"); }
    }
    @Override public Optional<Merchant> find(UUID clientId, UUID id) { return one("WHERE m.client_id = ? AND m.merchant_id = ?", clientId, id); }
    @Override public Optional<Merchant> lock(UUID clientId, UUID id) { return one("WHERE m.client_id = ? AND m.merchant_id = ? FOR UPDATE", clientId, id); }
    @Override public Optional<Merchant> lock(UUID id) { return one("WHERE m.merchant_id = ? FOR UPDATE", id); }
    @Override public Optional<Merchant> byProcessingId(String id) { return one("WHERE m.processing_merchant_id = ?", id); }
    @Override public Optional<Merchant> byKey(String hash) { return one("JOIN acquiring.merchant_keys k ON k.merchant_id = m.merchant_id WHERE k.hash = ? AND k.revoked_at IS NULL", hash); }
    @Override public List<Merchant> list(UUID clientId) { return sql.sql(SELECT + "WHERE m.client_id = ? ORDER BY m.merchant_id DESC").param(clientId).query(this::map).list(); }
    @Override public List<Merchant> byState(MerchantState state, UUID after, int limit) {
        return sql.sql(SELECT + "WHERE m.state = ? AND (CAST(? AS uuid) IS NULL OR m.merchant_id > CAST(? AS uuid)) ORDER BY m.merchant_id LIMIT ?").params(Arrays.asList(state.name(), text(after), text(after), limit)).query(this::map).list();
    }
    private Optional<Merchant> one(String where, Object... params) { return sql.sql(SELECT + where).params(params).query(this::map).optional(); }

    @Override public void callback(UUID id, String url) { sql.sql("UPDATE acquiring.merchants SET callback_url = ? WHERE merchant_id = ?").params(Arrays.asList(url, id)).update(); }
    @Override public void callbackSecret(UUID id, byte[] sealed) { sql.sql("UPDATE acquiring.merchants SET callback_secret = ? WHERE merchant_id = ?").params(sealed, id).update(); }
    @Override public Optional<byte[]> callbackSecret(UUID id) {
        return sql.sql("SELECT callback_secret FROM acquiring.merchants WHERE merchant_id = ? AND callback_secret IS NOT NULL").param(id).query((row, n) -> row.getBytes(1)).optional();
    }

    @Override public Key addKey(UUID merchantId, String name, String hash, String ending, UUID user, Instant now) {
        return sql.sql("INSERT INTO acquiring.merchant_keys (merchant_id, name, hash, ending, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?) RETURNING key_id, name, ending, created_by, created_at, revoked_at")
                .params(merchantId, name, hash, ending, user, Timestamp.from(now)).query(JdbcMerchantStore::key).single();
    }
    @Override public List<Key> keys(UUID merchantId) {
        return sql.sql("SELECT key_id, name, ending, created_by, created_at, revoked_at FROM acquiring.merchant_keys WHERE merchant_id = ? ORDER BY key_id DESC").param(merchantId).query(JdbcMerchantStore::key).list();
    }
    @Override public boolean revokeKey(UUID merchantId, UUID keyId, Instant now) {
        return sql.sql("UPDATE acquiring.merchant_keys SET revoked_at = coalesce(revoked_at, ?) WHERE merchant_id = ? AND key_id = ?").params(Timestamp.from(now), merchantId, keyId).update() == 1;
    }
    private static Key key(ResultSet row, int n) throws SQLException {
        return new Key(row.getObject(1, UUID.class), row.getString(2), row.getString(3), row.getObject(4, UUID.class), row.getTimestamp(5).toInstant(), instant(row, 6));
    }

    @Override public long terminal(Terminal terminal) {
        // The version decides which report is newer; the terminal may move to another shop.
        sql.sql("""
                INSERT INTO acquiring.terminals (terminal_id, merchant_id, version, state, model, address) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (terminal_id) DO UPDATE SET merchant_id = excluded.merchant_id, version = excluded.version, state = excluded.state, model = excluded.model, address = excluded.address
                WHERE acquiring.terminals.version < excluded.version""").params(terminal.id(), terminal.merchantId(), terminal.version(), terminal.state(), terminal.model(), terminal.address()).update();
        return sql.sql("SELECT version FROM acquiring.terminals WHERE terminal_id = ?").param(terminal.id()).query(Long.class).single();
    }
    @Override public List<Terminal> terminals(UUID clientId) {
        return sql.sql("SELECT t.terminal_id, t.merchant_id, t.version, t.state, t.model, t.address FROM acquiring.terminals t JOIN acquiring.merchants m ON m.merchant_id = t.merchant_id WHERE m.client_id = ? ORDER BY t.terminal_id")
                .param(clientId).query((row, n) -> new Terminal(row.getString(1), row.getObject(2, UUID.class), row.getLong(3), row.getString(4), row.getString(5), row.getString(6))).list();
    }

    @Override public void saveEvidence(UUID subjectId, SigningEvidence evidence) { sql.sql("INSERT INTO acquiring.signing_evidence (subject_id, evidence) VALUES (?, ?::jsonb)").params(subjectId, json.writeValueAsString(evidence)).update(); }
    @Override public SigningEvidence evidence(UUID subjectId) {
        return json.readValue(sql.sql("SELECT evidence FROM acquiring.signing_evidence WHERE subject_id = ?").param(subjectId).query(String.class).single(), SigningEvidence.class);
    }
    @Override public void record(UUID subjectId, HistoryEntry entry) {
        sql.sql("INSERT INTO acquiring.history (subject_id, revision, state, action, actor, code, occurred_at) VALUES (?, ?, ?, ?, ?, ?, ?)")
                .params(Arrays.asList(subjectId, entry.revision(), entry.state(), entry.action(), entry.actor(), entry.code(), Timestamp.from(entry.at()))).update();
    }
    @Override public List<HistoryEntry> history(UUID subjectId) {
        return sql.sql("SELECT revision, state, action, actor, code, occurred_at FROM acquiring.history WHERE subject_id = ? ORDER BY history_id").param(subjectId)
                .query((row, n) -> new HistoryEntry(row.getLong(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5), row.getTimestamp(6).toInstant())).list();
    }

    private Merchant map(ResultSet row, int n) throws SQLException {
        return new Merchant(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getObject(3, UUID.class), json.readValue(row.getString(4), MerchantTerms.class), MerchantState.valueOf(row.getString(5)), row.getLong(6),
                row.getString(7), row.getBytes(8), row.getString(9), read(row.getString(10), SigningRequest.class), read(row.getString(11), Tariff.class), row.getString(12), row.getString(13), row.getString(14), row.getBoolean(15),
                row.getTimestamp(16).toInstant(), row.getTimestamp(17).toInstant());
    }
    private String write(Object value) { return value == null ? null : json.writeValueAsString(value); }
    private <T> T read(String value, Class<T> type) { return value == null ? null : json.readValue(value, type); }
    private static String text(UUID value) { return value == null ? null : value.toString(); }
    static Instant instant(ResultSet row, int column) throws SQLException { var value = row.getTimestamp(column); return value == null ? null : value.toInstant(); }
}
