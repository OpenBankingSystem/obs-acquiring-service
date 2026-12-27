package ua.obs.acquiring.application;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Work for background jobs. A lease lets another replica take over after a crash. */
public interface Tasks {
    enum Kind { REFUND, NOTIFY }
    record Lease(UUID taskId, UUID subjectId, String payload, UUID token, int attempt) { }
    void add(Kind kind, UUID subjectId, String payload, Instant now);
    Optional<Lease> claim(Kind kind, Instant now, Instant leaseUntil);
    /** False when the lease expired or was taken over; the caller must then change nothing. */
    boolean holds(Lease lease, Instant now);
    void retryAt(Lease lease, Instant when);
    void done(Lease lease);
    /** Given up; kept for the company to see. */
    void dead(Lease lease);
}
