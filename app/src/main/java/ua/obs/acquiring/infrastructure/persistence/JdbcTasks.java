package ua.obs.acquiring.infrastructure.persistence;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ua.obs.acquiring.application.Tasks;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
class JdbcTasks implements Tasks {
    private final JdbcClient sql;
    JdbcTasks(JdbcClient sql) { this.sql = sql; }

    @Override public void add(Kind kind, UUID subjectId, String payload, Instant now) {
        sql.sql("INSERT INTO acquiring.tasks (kind, subject_id, payload, state, available_at) VALUES (?, ?, ?, 'PENDING', ?)").params(Arrays.asList(kind.name(), subjectId, payload, Timestamp.from(now))).update();
    }
    @Override public Optional<Lease> claim(Kind kind, Instant now, Instant leaseUntil) {
        return sql.sql("""
                UPDATE acquiring.tasks SET state = 'LEASED', attempts = attempts + 1, lease_token = :token, lease_until = :until
                WHERE task_id = (SELECT task_id FROM acquiring.tasks WHERE kind = :kind AND ((state = 'PENDING' AND available_at <= :now) OR (state = 'LEASED' AND lease_until <= :now))
                    ORDER BY available_at, task_id LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING task_id, subject_id, payload, lease_token, attempts""")
                .param("kind", kind.name()).param("token", UUID.randomUUID()).param("until", Timestamp.from(leaseUntil)).param("now", Timestamp.from(now))
                .query((row, n) -> new Lease(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getString(3), row.getObject(4, UUID.class), row.getInt(5))).optional();
    }
    @Override public boolean holds(Lease lease, Instant now) {
        return sql.sql("SELECT 1 FROM acquiring.tasks WHERE task_id = ? AND lease_token = ? AND lease_until > ? FOR UPDATE").params(lease.taskId(), lease.token(), Timestamp.from(now)).query(Integer.class).optional().isPresent();
    }
    @Override public void retryAt(Lease lease, Instant when) {
        sql.sql("UPDATE acquiring.tasks SET state = 'PENDING', available_at = ?, lease_token = NULL, lease_until = NULL WHERE task_id = ? AND lease_token = ?").params(Timestamp.from(when), lease.taskId(), lease.token()).update();
    }
    @Override public void done(Lease lease) { finish(lease, "DONE"); }
    @Override public void dead(Lease lease) { finish(lease, "DEAD"); }
    private void finish(Lease lease, String state) {
        sql.sql("UPDATE acquiring.tasks SET state = ?, lease_token = NULL, lease_until = NULL WHERE task_id = ? AND lease_token = ?").params(state, lease.taskId(), lease.token()).update();
    }
}
