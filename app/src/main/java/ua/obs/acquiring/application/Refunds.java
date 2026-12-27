package ua.obs.acquiring.application;

import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import ua.obs.acquiring.application.AcquiringAudit.Action;
import ua.obs.acquiring.domain.*;

/** Money back to buyers, signed by the company's signature matrix. The payment is always locked before its refund. */
@Service
public class Refunds {
    private static final Logger LOG = LoggerFactory.getLogger(Refunds.class);
    private static final String JOB = "acquiring-refunds";
    private record Claimed(Tasks.Lease lease, Refund refund, Payment payment, Merchant merchant, SigningEvidence evidence) { }
    public record Page(List<Refund> refunds, UUID next) { }
    private final PaymentStore store;
    private final MerchantStore merchants;
    private final CustomerAccess access;
    private final SigningGateway signing;
    private final Processor processor;
    private final Tasks tasks;
    private final UserRequests requests;
    private final AcquiringAudit audit;
    private final Json json;
    private final AcquiringProperties settings;
    private final TransactionOperations tx;

    public Refunds(PaymentStore store, MerchantStore merchants, CustomerAccess access, SigningGateway signing, Processor processor, Tasks tasks, UserRequests requests, AcquiringAudit audit, Json json,
            AcquiringProperties settings, TransactionOperations tx) {
        this.store = store; this.merchants = merchants; this.access = access; this.signing = signing; this.processor = processor; this.tasks = tasks; this.requests = requests; this.audit = audit; this.json = json;
        this.settings = settings; this.tx = tx;
    }

    public Refund get(Actor actor, UUID id) { access.require(actor, "ACQUIRING_READ", "READ", id); return find(actor, id); }
    public List<HistoryEntry> history(Actor actor, UUID id) { get(actor, id); return tx.execute(status -> merchants.history(id)); }
    public Page list(Actor actor, RefundState state, UUID before, int size) {
        access.require(actor, "ACQUIRING_READ", "READ", null);
        if (size < 1 || size > 200) throw AcquiringProblem.invalid("INVALID_PAGE_SIZE");
        var found = tx.execute(status -> store.listRefunds(actor.clientId(), state, before, size + 1));
        return found.size() <= size ? new Page(found, null) : new Page(found.subList(0, size), found.get(size - 1).id());
    }

    /** Reserves the amount at once, so refunds prepared at the same time never exceed the payment together. */
    public Refund create(Actor actor, String key, UUID paymentId, long amountMinor, String reason) {
        return find(actor, requests.run(actor, key, Action.REFUND_CREATED, paymentId, Arrays.asList(amountMinor, reason), () -> {
            if (amountMinor < 1) throw AcquiringProblem.invalid("INVALID_AMOUNT");
            if (!Texts.line(reason, 255) || Texts.cardNumber(reason)) throw AcquiringProblem.invalid("INVALID_REASON");
            return null;
        }, nothing -> {
            var payment = store.lock(paymentId).filter(found -> found.clientId().equals(actor.clientId())).orElseThrow(() -> AcquiringProblem.notFound("PAYMENT_NOT_FOUND"));
            if (payment.state() != PaymentState.PAID) throw AcquiringProblem.conflict("PAYMENT_NOT_REFUNDABLE");
            long reserved = store.refunds(paymentId).stream().filter(Refund::reserves).mapToLong(Refund::amountMinor).sum();
            if (amountMinor > payment.amountMinor() - reserved) throw AcquiringProblem.unprocessable("REFUND_EXCEEDS_PAYMENT");
            var merchant = merchants.find(actor.clientId(), payment.merchantId()).orElseThrow(); var now = requests.now(); var nonce = UUID.randomUUID();
            var content = new LinkedHashMap<String, Object>();
            // The database gives the ID, so the reference makes equal refunds different documents.
            content.put("schema", "obs-acquiring-refund-v1"); content.put("reference", nonce); content.put("paymentId", paymentId); content.put("merchantName", merchant.terms().name()); content.put("orderId", payment.orderId());
            content.put("processingPaymentId", payment.processingPaymentId()); content.put("paidMinor", payment.amountMinor()); content.put("refundMinor", amountMinor); content.put("currency", payment.currency()); content.put("reason", reason);
            var bytes = json.bytes(content);
            var created = store.insert(new Refund(null, paymentId, actor.clientId(), actor.userId(), amountMinor, payment.currency(), reason, RefundState.READY, 1, bytes, Hashes.sha256(bytes), null, null, null, now, now));
            return recorded(actor, Action.REFUND_CREATED, created);
        }));
    }
    public Refund requestSigning(Actor actor, String key, UUID id, long revision) {
        return find(actor, requests.run(actor, key, Action.REFUND_SIGNING_REQUESTED, id, revision, () -> {
            var refund = find(actor, id); refund.requireRevision(revision); refund.require(RefundState.READY);
            return Merchants.openSigning(signing, settings, requests, refund.document());
        }, request -> {
            var refund = locked(actor, id, revision);
            return request.equals(refund.signing()) ? id : changed(actor, Action.REFUND_SIGNING_REQUESTED, refund.signing(request, requests.now()));
        }));
    }
    /** Accepts the finished signatures and sends the refund. */
    public Refund submit(Actor actor, String key, UUID id, long revision) {
        return find(actor, requests.run(actor, key, Action.REFUND_SUBMITTED, id, revision, () -> {
            var refund = find(actor, id); refund.requireRevision(revision); refund.require(RefundState.READY);
            if (refund.signing() == null) throw AcquiringProblem.conflict("SIGNATURE_REQUIRED");
            return signing.evidence(refund.document());
        }, evidence -> {
            var refund = locked(actor, id, revision);
            // A payment reversed meanwhile must not be returned a second time.
            if (store.lock(refund.paymentId()).orElseThrow().state() != PaymentState.PAID) throw AcquiringProblem.conflict("PAYMENT_NOT_REFUNDABLE");
            merchants.saveEvidence(id, evidence);
            var queued = refund.authorize(evidence.requestId(), requests.now()).queue(requests.now());
            tasks.add(Tasks.Kind.REFUND, id, null, requests.now());
            return changed(actor, Action.REFUND_SUBMITTED, queued);
        }));
    }
    /** Repeats a refund whose fate is unknown; the same refund ID protects the shop from paying twice. */
    public Refund retry(Actor actor, String key, UUID id, long revision) {
        return find(actor, requests.run(actor, key, Action.REFUND_RETRIED, id, revision, () -> null, nothing -> {
            var refund = locked(actor, id, revision);
            if (!refund.retryable()) throw AcquiringProblem.conflict("REFUND_NOT_RETRYABLE");
            tasks.add(Tasks.Kind.REFUND, id, null, requests.now());
            return changed(actor, Action.REFUND_RETRIED, refund.queue(requests.now()));
        }));
    }
    public Refund cancel(Actor actor, String key, UUID id, long revision) {
        return find(actor, requests.run(actor, key, Action.REFUND_CANCELLED, id, revision, () -> null, nothing -> changed(actor, Action.REFUND_CANCELLED, locked(actor, id, revision).cancel(requests.now()))));
    }

    /** Sends one refund: a short transaction before and after the call, none during it. False when nothing was due. */
    public boolean dispatchNext() {
        if (!processor.configured()) return false;
        var worked = new boolean[1];
        var claimed = tx.execute(status -> {
            var lease = tasks.claim(Tasks.Kind.REFUND, requests.now(), requests.now().plus(settings.dispatchLease())).orElse(null);
            if (lease == null) return null;
            worked[0] = true;
            var refund = lockBoth(lease.subjectId());
            if (refund.state() != RefundState.QUEUED && refund.state() != RefundState.SENDING) { tasks.done(lease); return null; }
            var sending = refund.sending(requests.now());
            if (lease.attempt() > settings.dispatchAttempts()) {
                // Every earlier attempt ended with a crash or a lost lease.
                system(sending.fail(Refund.ATTEMPTS_EXHAUSTED, requests.now()), "REFUND_DISPATCH_FAILED", Refund.ATTEMPTS_EXHAUSTED);
                tasks.done(lease);
                return null;
            }
            system(sending, "REFUND_DISPATCH_STARTED", null);
            var payment = store.find(sending.clientId(), sending.paymentId()).orElseThrow();
            return new Claimed(lease, sending, payment, merchants.find(sending.clientId(), payment.merchantId()).orElseThrow(), merchants.evidence(sending.id()));
        });
        if (claimed == null) return worked[0];
        BankReply reply;
        try { reply = processor.refund(claimed.refund(), claimed.payment(), claimed.merchant(), claimed.evidence()); }
        catch (RuntimeException failure) {
            LOG.warn("Refund {} could not be sent: {}", claimed.refund().id(), failure.getClass().getName());
            reply = BankReply.unknown("PROCESSING_UNAVAILABLE");
        }
        var answer = reply;
        tx.executeWithoutResult(status -> complete(claimed, answer));
        return true;
    }
    private void complete(Claimed claimed, BankReply reply) {
        var lease = claimed.lease(); var now = requests.now();
        if (!tasks.holds(lease, now)) return;
        var refund = lockBoth(claimed.refund().id());
        if (refund.state() != RefundState.SENDING) return;
        switch (reply.outcome()) {
            case ACCEPTED -> { system(refund.accepted(reply.bankId(), now), "REFUND_ACCEPTED", null); tasks.done(lease); }
            case REFUSED -> { system(refund.fail(reply.code(), now), "REFUND_DISPATCH_FAILED", reply.code()); tasks.done(lease); }
            case UNKNOWN -> {
                if (lease.attempt() >= settings.dispatchAttempts()) { system(refund.fail(Refund.ATTEMPTS_EXHAUSTED, now), "REFUND_DISPATCH_FAILED", reply.code()); tasks.done(lease); }
                else { system(refund.requeue(now), "REFUND_DISPATCH_POSTPONED", reply.code()); tasks.retryAt(lease, now.plus(settings.delay(lease.attempt()))); }
            }
        }
    }
    private void system(Refund refund, String action, String code) {
        store.update(refund);
        merchants.record(refund.id(), new HistoryEntry(refund.revision(), refund.state().name(), action, JOB, code, requests.now()));
        audit.byOther(AcquiringAudit.Kind.SYSTEM, JOB, action, "SUBMIT", subject(refund), code);
    }

    static AcquiringAudit.Subject subject(Refund refund) { return new AcquiringAudit.Subject(SignedDocument.REFUND, refund.id(), refund.clientId(), refund.revision()); }
    private UUID changed(Actor actor, Action action, Refund refund) { store.update(refund); return recorded(actor, action, refund); }
    private UUID recorded(Actor actor, Action action, Refund refund) {
        merchants.record(refund.id(), new HistoryEntry(refund.revision(), refund.state().name(), action.name(), actor.userId().toString(), null, requests.now()));
        audit.byUser(actor, action, subject(refund));
        return refund.id();
    }
    private Refund find(Actor actor, UUID id) { return tx.execute(status -> store.findRefund(actor.clientId(), id)).orElseThrow(Refunds::notFound); }
    private Refund locked(Actor actor, UUID id, long revision) {
        store.findRefund(actor.clientId(), id).orElseThrow(Refunds::notFound);
        var refund = lockBoth(id); refund.requireRevision(revision);
        return refund;
    }
    /** The payment of a refund never changes, so it can be read before the locks. */
    private Refund lockBoth(UUID id) { store.lock(store.paymentOf(id).orElseThrow(Refunds::notFound)).orElseThrow(); return store.lockRefund(id).orElseThrow(); }
    private static AcquiringProblem notFound() { return AcquiringProblem.notFound("REFUND_NOT_FOUND"); }
}
