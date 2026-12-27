package ua.obs.acquiring.interfaces.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import ua.obs.acquiring.application.MerchantStore;
import ua.obs.acquiring.application.Merchants;
import ua.obs.acquiring.domain.*;
import ua.obs.acquiring.interfaces.http.Views.MerchantView;

@RestController
@RequestMapping("/api/v1/acquiring")
class MerchantController {
    private static final String KEY = "Idempotency-Key";
    record Revision(long expectedRevision) { }
    record Replacement(long expectedRevision, MerchantTerms terms) { }
    record Callback(String url) { }
    record Secret(String secret) { }
    record NewKey(String name) { }
    /** key is shown only here and only once. */
    @JsonInclude(JsonInclude.Include.NON_NULL) record IssuedKey(UUID id, String name, String ending, String key) { }
    record TerminalView(String terminalId, UUID merchantId, String state, String model, String address) { }
    private final Merchants merchants;
    MerchantController(Merchants merchants) { this.merchants = merchants; }

    @GetMapping("/merchants") List<MerchantView> list(@CurrentUser Actor actor) { return merchants.list(actor).stream().map(MerchantView::of).toList(); }
    @GetMapping("/merchants/{id}") MerchantView get(@CurrentUser Actor actor, @PathVariable UUID id) { return MerchantView.of(merchants.get(actor, id)); }
    @GetMapping("/merchants/{id}/history") List<HistoryEntry> history(@CurrentUser Actor actor, @PathVariable UUID id) { return merchants.history(actor, id); }
    @GetMapping("/terminals") List<TerminalView> terminals(@CurrentUser Actor actor) {
        return merchants.terminals(actor).stream().map(t -> new TerminalView(t.id(), t.merchantId(), t.state(), t.model(), t.address())).toList();
    }

    @PostMapping("/merchants") @ResponseStatus(HttpStatus.CREATED)
    MerchantView create(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @RequestBody MerchantTerms terms) { return MerchantView.of(merchants.create(actor, key, terms)); }
    @PutMapping("/merchants/{id}")
    MerchantView replace(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Replacement body) { return MerchantView.of(merchants.replace(actor, key, id, body.expectedRevision(), body.terms())); }
    @PostMapping("/merchants/{id}/ready")
    MerchantView ready(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Revision body) { return MerchantView.of(merchants.ready(actor, key, id, body.expectedRevision())); }
    @PostMapping("/merchants/{id}/signing")
    MerchantView signing(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Revision body) { return MerchantView.of(merchants.requestSigning(actor, key, id, body.expectedRevision())); }
    @PostMapping("/merchants/{id}/submit")
    MerchantView submit(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Revision body) { return MerchantView.of(merchants.submit(actor, key, id, body.expectedRevision())); }
    @PostMapping("/merchants/{id}/cancel")
    MerchantView cancel(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Revision body) { return MerchantView.of(merchants.cancel(actor, key, id, body.expectedRevision())); }

    @PutMapping("/merchants/{id}/callback")
    MerchantView callback(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Callback body) { return MerchantView.of(merchants.callback(actor, key, id, body.url())); }
    @PostMapping("/merchants/{id}/callback-secret")
    Secret rotate(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id) { return new Secret(merchants.rotateSecret(actor, key, id)); }
    @GetMapping("/merchants/{id}/keys") List<MerchantStore.Key> keys(@CurrentUser Actor actor, @PathVariable UUID id) { return merchants.keys(actor, id); }
    @PostMapping("/merchants/{id}/keys") @ResponseStatus(HttpStatus.CREATED)
    IssuedKey issue(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody NewKey body) {
        var issued = merchants.issueKey(actor, key, id, body.name());
        return new IssuedKey(issued.key().id(), issued.key().name(), issued.key().ending(), issued.secret());
    }
    @DeleteMapping("/merchants/{id}/keys/{keyId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @PathVariable UUID keyId) { merchants.revokeKey(actor, key, id, keyId); }
}
