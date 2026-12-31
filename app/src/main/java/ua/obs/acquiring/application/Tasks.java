package ua.obs.acquiring.application;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Work for background jobs. A lease lets another replica take over after a crash. */
public interface Tasks {
    enum Kind { REFUND, NOTIFY }
    /** submitted: this or an earlier task may have delivered the subject, so the receiver must be asked before another attempt. */
    record Lease(UUID taskId, UUID subjectId, String payload, UUID token, int attempt, boolean submitted) { }
    /** Inherits the submitted mark of earlier tasks of the same subject. */
    void add(Kind kind, UUID subjectId, String payload, Instant now);
    Optional<Lease> claim(Kind kind, Instant now, Instant leaseUntil);
    /** False when the lease expired or was taken over; the caller must then change nothing. */
    boolean holds(Lease lease, Instant now);
    /** Marks the attempt before the call and renews the lease. False when the lease is lost; nothing may be sent then. */
    boolean startSubmission(Lease lease, Instant now, Instant leaseUntil);
    /** Locks all tasks of the subject and tells whether it may have been delivered. Call before locking the subject, as the jobs do. */
    boolean lockSubmitted(Kind kind, UUID subjectId);
    /** Ends the tasks of the subject whoever holds their leases. */
    void finish(Kind kind, UUID subjectId);
    void retryAt(Lease lease, Instant when);
    void done(Lease lease);
    /** Given up; kept for the company to see. */
    void dead(Lease lease);
}
