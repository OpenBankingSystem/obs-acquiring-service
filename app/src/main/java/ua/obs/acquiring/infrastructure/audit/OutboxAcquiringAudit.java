package ua.obs.acquiring.infrastructure.audit;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.JsonFormat;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.stereotype.Component;
import ua.obs.acquiring.application.AcquiringAudit;
import ua.obs.acquiring.domain.Actor;
import ua.obs.audit.api.v1.*;
import ua.obs.messaging.AuditOutboxStore;

@Component
class OutboxAcquiringAudit implements AcquiringAudit {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AuditOutboxStore outbox;
    private final Clock clock;
    OutboxAcquiringAudit(AuditOutboxStore outbox, Clock clock) { this.outbox = outbox; this.clock = clock; }

    @Override public void byUser(Actor actor, Action action, Subject subject) {
        append(user(event(action.name(), action.operation()), actor).setOutcome(AuditOutcome.AUDIT_OUTCOME_SUCCESS).setResource(resource(subject)));
    }
    @Override public void byOther(Kind kind, String actor, String action, String operation, Subject subject, String code) {
        var event = event(action, operation).setClientId(subject.clientId().toString()).setResource(resource(subject)).setOutcome(code == null ? AuditOutcome.AUDIT_OUTCOME_SUCCESS : AuditOutcome.AUDIT_OUTCOME_FAILED)
                .setActor(AuditActor.newBuilder().setType(AuditActorType.valueOf("AUDIT_ACTOR_TYPE_" + kind)).setId(actor))
                .setAccess(AuditAccess.newBuilder().setChannel(kind == Kind.SYSTEM ? AuditChannel.AUDIT_CHANNEL_SYSTEM : AuditChannel.AUDIT_CHANNEL_API));
        if (code != null) event.setReasonCode(code);
        append(event);
    }
    @Override public void refused(Actor actor, Action action, UUID id, boolean denied, String code) {
        var event = user(event(action.name(), action.operation()), actor).setOutcome(denied ? AuditOutcome.AUDIT_OUTCOME_DENIED : AuditOutcome.AUDIT_OUTCOME_FAILED).setReasonCode(code);
        if (id != null) event.setResource(AuditResource.newBuilder().setType(action == Action.REFUND_CREATED ? "ACQUIRING_PAYMENT" : action.subject()).setId(id.toString()));
        outbox.independently(() -> append(event));
    }

    private AuditEvent.Builder event(String action, String operation) {
        var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var id = new UUID((now.toEpochMilli() << 16) | 0x7000L | RANDOM.nextInt(4096), (RANDOM.nextLong() & 0x3fffffffffffffffL) | 0x8000000000000000L);
        return AuditEvent.newBuilder().setSchemaVersion(1).setEventId(id.toString()).setOccurredAt(Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
                .setSource("obs-acquiring-service").setAction("ACQUIRING_" + action).setOperation(AuditOperation.valueOf("AUDIT_OPERATION_" + operation));
    }
    private static AuditEvent.Builder user(AuditEvent.Builder event, Actor actor) {
        return event.setActor(AuditActor.newBuilder().setType(AuditActorType.AUDIT_ACTOR_TYPE_CUSTOMER_USER).setId(actor.userId().toString()).setProfileId(actor.profileId().toString()))
                .setAccess(AuditAccess.newBuilder().setChannel(AuditChannel.AUDIT_CHANNEL_WEB).setSessionId(actor.sessionId().toString())).setClientId(actor.clientId().toString());
    }
    private static AuditResource resource(Subject subject) { return AuditResource.newBuilder().setType(subject.type()).setId(subject.id().toString()).setRevision(subject.revision()).build(); }
    private void append(AuditEvent.Builder event) {
        try { outbox.append(UUID.fromString(event.getEventId()), event.getClientId(), JsonFormat.printer().omittingInsignificantWhitespace().print(event)); }
        catch (InvalidProtocolBufferException failure) { throw new IllegalStateException("AUDIT_SERIALIZATION_FAILED", failure); }
    }
}
