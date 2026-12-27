package ua.obs.acquiring.infrastructure.persistence;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ua.obs.acquiring.application.Receipts;

/** Advisory locks serialize the same key across replicas; the lock ends with the transaction. */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
class JdbcReceipts implements Receipts {
    private final JdbcClient sql;
    JdbcReceipts(JdbcClient sql) { this.sql = sql; }

    @Override public void lock(UUID clientId, String principal, String key) {
        sql.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(?, 0))").param("acquiring:" + clientId + ":" + principal + ":" + key).query(Integer.class).single();
    }
    @Override public Optional<Receipt> find(UUID clientId, String principal, String key) {
        return sql.sql("SELECT fingerprint, subject_id FROM acquiring.request_receipts WHERE client_id = ? AND principal = ? AND request_key = ?")
                .params(clientId, principal, key).query((row, n) -> new Receipt(row.getString(1), row.getObject(2, UUID.class))).optional();
    }
    @Override public void save(UUID clientId, String principal, String key, Receipt receipt, Instant now) {
        sql.sql("INSERT INTO acquiring.request_receipts (client_id, principal, request_key, fingerprint, subject_id, created_at) VALUES (?, ?, ?, ?, ?, ?)")
                .params(clientId, principal, key, receipt.fingerprint(), receipt.subjectId(), Timestamp.from(now)).update();
    }
}
