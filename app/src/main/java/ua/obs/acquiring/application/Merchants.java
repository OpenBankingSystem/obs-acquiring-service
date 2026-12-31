package ua.obs.acquiring.application;

import java.security.SecureRandom;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import ua.obs.acquiring.application.AcquiringAudit.Action;
import ua.obs.acquiring.domain.*;

/** How a company connects a shop: application, signature matrix, decision of the bank, then keys for the site. */
@Service
public class Merchants {
    static final String KEY_PREFIX = "obsm_";
    private static final int MAX_MERCHANTS = 200, MAX_KEYS = 10;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** secret is null when a repeated request finds a key that was already shown. */
    public record IssuedKey(MerchantStore.Key key, String secret) { }
    private final MerchantStore store;
    private final CompanyAccounts accounts;
    private final CustomerAccess access;
    private final SigningGateway signing;
    private final UserRequests requests;
    private final AcquiringAudit audit;
    private final SecretBox box;
    private final Json json;
    private final AcquiringProperties settings;
    private final TransactionOperations tx;

    public Merchants(MerchantStore store, CompanyAccounts accounts, CustomerAccess access, SigningGateway signing, UserRequests requests, AcquiringAudit audit, SecretBox box, Json json,
            AcquiringProperties settings, TransactionOperations tx) {
        this.store = store; this.accounts = accounts; this.access = access; this.signing = signing; this.requests = requests; this.audit = audit; this.box = box; this.json = json;
        this.settings = settings; this.tx = tx;
    }

    public List<Merchant> list(Actor actor) { read(actor, null); return tx.execute(status -> store.list(actor.clientId())); }
    public Merchant get(Actor actor, UUID id) { read(actor, id); return find(actor, id); }
    public List<HistoryEntry> history(Actor actor, UUID id) { get(actor, id); return tx.execute(status -> store.history(id)); }
    public List<MerchantStore.Key> keys(Actor actor, UUID id) { get(actor, id); return tx.execute(status -> store.keys(id)); }
    public List<MerchantStore.Terminal> terminals(Actor actor) { read(actor, null); return tx.execute(status -> store.terminals(actor.clientId())); }

    public Merchant create(Actor actor, String key, MerchantTerms terms) {
        return find(actor, requests.run(actor, key, Action.MERCHANT_CREATED, null, terms, () -> checked(terms), valid -> {
            if (store.list(actor.clientId()).size() >= MAX_MERCHANTS) throw AcquiringProblem.unprocessable("TOO_MANY_MERCHANTS");
            var created = store.insert(Merchant.draft(actor, valid, requests.now()));
            return saved(actor, Action.MERCHANT_CREATED, created);
        }));
    }
    public Merchant replace(Actor actor, String key, UUID id, long revision, MerchantTerms terms) {
        return find(actor, requests.run(actor, key, Action.MERCHANT_REPLACED, id, Arrays.asList(revision, terms), () -> checked(terms),
                valid -> changed(actor, Action.MERCHANT_REPLACED, locked(actor, id, revision).replace(valid, requests.now()))));
    }
    /** Fixes the exact content to be signed. */
    public Merchant ready(Actor actor, String key, UUID id, long revision) {
        return find(actor, requests.run(actor, key, Action.MERCHANT_READY, id, revision, () -> account(actor, find(actor, id).terms()), account -> {
            var merchant = locked(actor, id, revision);
            var bytes = applicationContent(merchant, account);
            return changed(actor, Action.MERCHANT_READY, merchant.ready(account.iban(), bytes, Hashes.sha256(bytes), requests.now()));
        }));
    }
    /** Opens an eSign request, or returns the one that is still open; the signature matrix decides who signs. */
    public Merchant requestSigning(Actor actor, String key, UUID id, long revision) {
        return find(actor, requests.run(actor, key, Action.MERCHANT_SIGNING_REQUESTED, id, revision, () -> {
            var merchant = current(actor, id, revision);
            merchant.require(MerchantState.READY);
            return openSigning(signing, settings, requests, merchant.document());
        }, request -> {
            var merchant = locked(actor, id, revision);
            return request.equals(merchant.signing()) ? id : changed(actor, Action.MERCHANT_SIGNING_REQUESTED, merchant.signing(request, requests.now()));
        }));
    }
    /** Accepts the finished signatures and gives the application to the bank. */
    public Merchant submit(Actor actor, String key, UUID id, long revision) {
        return find(actor, requests.run(actor, key, Action.MERCHANT_SUBMITTED, id, revision, () -> {
            var merchant = current(actor, id, revision);
            merchant.require(MerchantState.READY);
            if (merchant.signing() == null) throw AcquiringProblem.conflict("SIGNATURE_REQUIRED");
            var account = account(actor, merchant.terms());
            if (!account.iban().equals(merchant.iban()) || !Arrays.equals(applicationContent(merchant, account), merchant.content()))
                throw AcquiringProblem.conflict("SIGNED_CONDITIONS_CHANGED");
            return signing.evidence(merchant.document());
        }, evidence -> {
            var merchant = locked(actor, id, revision);
            if (!evidence.requestId().equals(merchant.signing().requestId())) throw AcquiringProblem.conflict("SIGNING_REQUEST_CHANGED");
            store.saveEvidence(id, evidence);
            return changed(actor, Action.MERCHANT_SUBMITTED, merchant.submit(requests.now()));
        }));
    }
    public Merchant cancel(Actor actor, String key, UUID id, long revision) {
        return find(actor, requests.run(actor, key, Action.MERCHANT_CANCELLED, id, revision, () -> null, nothing -> changed(actor, Action.MERCHANT_CANCELLED, locked(actor, id, revision).cancel(requests.now()))));
    }

    /** Where the shop gets notifications. The address is not part of the signed application: it moves no money. Null turns them off. */
    public Merchant callback(Actor actor, String key, UUID id, String url) {
        return find(actor, requests.run(actor, key, Action.MERCHANT_CALLBACK_CHANGED, id, url, () -> {
            if (url != null && !Texts.https(url, 500)) throw AcquiringProblem.invalid("INVALID_CALLBACK_URL");
            return url;
        }, valid -> { var merchant = online(actor, id); store.callback(id, valid); audit.byUser(actor, Action.MERCHANT_CALLBACK_CHANGED, subject(merchant)); return id; }));
    }
    /** A new secret replaces the old one at once and is shown only in this answer. */
    public String rotateSecret(Actor actor, String key, UUID id) {
        var shown = new String[1];
        requests.run(actor, key, Action.MERCHANT_SECRET_ROTATED, id, null, () -> secret(32), secret -> {
            var merchant = online(actor, id);
            store.callbackSecret(id, box.seal(id, secret.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
            audit.byUser(actor, Action.MERCHANT_SECRET_ROTATED, subject(merchant));
            shown[0] = secret;
            return id;
        });
        if (shown[0] == null) throw AcquiringProblem.conflict("SECRET_ALREADY_SHOWN");
        return shown[0];
    }
    public IssuedKey issueKey(Actor actor, String key, UUID id, String name) {
        var shown = new String[1];
        var keyId = requests.run(actor, key, Action.MERCHANT_KEY_ISSUED, id, name, () -> {
            if (!Texts.line(name, 100)) throw AcquiringProblem.invalid("INVALID_NAME");
            return KEY_PREFIX + secret(32);
        }, secret -> {
            var merchant = online(actor, id);
            merchant.require(MerchantState.ACTIVE);
            if (store.keys(id).stream().filter(existing -> existing.revokedAt() == null).count() >= MAX_KEYS) throw AcquiringProblem.unprocessable("TOO_MANY_KEYS");
            var issued = store.addKey(id, name, Hashes.sha256(secret.getBytes(java.nio.charset.StandardCharsets.US_ASCII)), secret.substring(secret.length() - 4), actor.userId(), requests.now());
            audit.byUser(actor, Action.MERCHANT_KEY_ISSUED, subject(merchant));
            shown[0] = secret;
            return issued.id();
        });
        return new IssuedKey(tx.execute(status -> store.keys(id)).stream().filter(found -> found.id().equals(keyId)).findFirst().orElseThrow(), shown[0]);
    }
    public void revokeKey(Actor actor, String key, UUID id, UUID keyId) {
        requests.run(actor, key, Action.MERCHANT_KEY_REVOKED, id, keyId, () -> null, nothing -> {
            var merchant = online(actor, id);
            if (!store.revokeKey(id, keyId, requests.now())) throw AcquiringProblem.notFound("KEY_NOT_FOUND");
            audit.byUser(actor, Action.MERCHANT_KEY_REVOKED, subject(merchant));
            return id;
        });
    }

    /** Shared with refunds. An answer lost earlier can leave an expired request under this attempt. */
    static SigningRequest openSigning(SigningGateway signing, AcquiringProperties settings, UserRequests requests, SignedDocument document) {
        var open = document.signing();
        if (open != null && open.active(requests.now())) return open;
        int attempt = open == null ? 1 : open.attempt() + 1;
        var opened = signing.register(document, attempt, requests.now().plus(settings.signingTime()));
        return opened.active(requests.now()) ? opened : signing.register(document, attempt + 1, requests.now().plus(settings.signingTime()));
    }
    static AcquiringAudit.Subject subject(Merchant merchant) { return new AcquiringAudit.Subject(SignedDocument.MERCHANT, merchant.id(), merchant.clientId(), merchant.revision()); }

    private static MerchantTerms checked(MerchantTerms terms) { if (terms == null) throw AcquiringProblem.invalid("INVALID_MERCHANT"); return terms.checked(); }
    private byte[] applicationContent(Merchant merchant, SettlementAccount account) {
        var content = new LinkedHashMap<String, Object>();
        content.put("schema", "obs-acquiring-merchant-v1"); content.put("merchantId", merchant.id()); content.put("companyName", account.companyName());
        content.put("settlementIban", account.iban()); content.put("terms", merchant.terms());
        return json.bytes(content);
    }
    private SettlementAccount account(Actor actor, MerchantTerms terms) {
        var account = accounts.read(actor, terms.settlementAccountId());
        if (!account.active()) throw AcquiringProblem.unprocessable("ACCOUNT_NOT_ACTIVE");
        if (!account.currency().equals(Currencies.UAH)) throw AcquiringProblem.unprocessable("ACCOUNT_CURRENCY_MISMATCH");
        return account;
    }
    private static String secret(int bytes) { var random = new byte[bytes]; RANDOM.nextBytes(random); return Base64.getUrlEncoder().withoutPadding().encodeToString(random); }
    private UUID changed(Actor actor, Action action, Merchant merchant) { store.update(merchant); return saved(actor, action, merchant); }
    private UUID saved(Actor actor, Action action, Merchant merchant) {
        store.record(merchant.id(), new HistoryEntry(merchant.revision(), merchant.state().name(), action.name(), actor.userId().toString(), null, requests.now()));
        audit.byUser(actor, action, subject(merchant));
        return merchant.id();
    }
    private Merchant online(Actor actor, UUID id) {
        var merchant = store.lock(actor.clientId(), id).orElseThrow(Merchants::notFound);
        if (!merchant.online()) throw AcquiringProblem.conflict("ONLINE_MERCHANT_REQUIRED");
        return merchant;
    }
    private Merchant current(Actor actor, UUID id, long revision) { var merchant = find(actor, id); merchant.requireRevision(revision); return merchant; }
    private Merchant locked(Actor actor, UUID id, long revision) { var merchant = store.lock(actor.clientId(), id).orElseThrow(Merchants::notFound); merchant.requireRevision(revision); return merchant; }
    private Merchant find(Actor actor, UUID id) { return tx.execute(status -> store.find(actor.clientId(), id)).orElseThrow(Merchants::notFound); }
    private void read(Actor actor, UUID id) { access.require(actor, "ACQUIRING_READ", "READ", id); }
    static AcquiringProblem notFound() { return AcquiringProblem.notFound("MERCHANT_NOT_FOUND"); }
}
