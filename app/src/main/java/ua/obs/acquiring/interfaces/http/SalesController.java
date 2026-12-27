package ua.obs.acquiring.interfaces.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import ua.obs.acquiring.application.*;
import ua.obs.acquiring.domain.*;
import ua.obs.acquiring.interfaces.http.Views.PaymentView;
import ua.obs.acquiring.interfaces.http.Views.RefundView;

/** Dates are inclusive days in Kyiv. */
@RestController
@RequestMapping("/api/v1/acquiring")
class SalesController {
    private static final String KEY = "Idempotency-Key";
    record Revision(long expectedRevision) { }
    record NewRefund(long amountMinor, String reason) { }
    @JsonInclude(JsonInclude.Include.NON_NULL) record PaymentPage(List<PaymentView> payments, UUID nextPageToken) { }
    @JsonInclude(JsonInclude.Include.NON_NULL) record RefundPage(List<RefundView> refunds, UUID nextPageToken) { }
    private final Sales sales;
    private final Refunds refunds;
    SalesController(Sales sales, Refunds refunds) { this.sales = sales; this.refunds = refunds; }

    @GetMapping("/payments")
    PaymentPage payments(@CurrentUser Actor actor, @RequestParam LocalDate from, @RequestParam LocalDate to, @RequestParam(required = false) UUID merchantId, @RequestParam(required = false) PaymentState state,
            @RequestParam(required = false) UUID pageToken, @RequestParam(defaultValue = "50") int size) {
        var page = sales.payments(actor, new PaymentStore.Filter(merchantId, state, from, to), pageToken, size);
        return new PaymentPage(page.payments().stream().map(PaymentView::of).toList(), page.next());
    }
    @GetMapping("/payments/summary")
    List<PaymentStore.Total> summary(@CurrentUser Actor actor, @RequestParam LocalDate from, @RequestParam LocalDate to, @RequestParam(required = false) UUID merchantId) {
        return sales.totals(actor, new PaymentStore.Filter(merchantId, null, from, to));
    }
    @GetMapping("/payments.csv")
    ResponseEntity<StreamingResponseBody> export(@CurrentUser Actor actor, @RequestParam LocalDate from, @RequestParam LocalDate to, @RequestParam(required = false) UUID merchantId, @RequestParam(required = false) PaymentState state) {
        var filter = new PaymentStore.Filter(merchantId, state, from, to);
        // Everything that can be refused is refused before the file starts.
        sales.requireExportable(actor, filter);
        return ResponseEntity.ok().contentType(new MediaType("text", "csv", StandardCharsets.UTF_8)).header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"card-payments-" + from + "-" + to + ".csv\"").body(output -> {
                    var writer = new OutputStreamWriter(output, StandardCharsets.UTF_8);
                    writer.write(PaymentCsv.HEADER);
                    sales.export(actor, filter, payment -> { try { writer.write(PaymentCsv.row(payment)); } catch (java.io.IOException closed) { throw new UncheckedIOException(closed); } });
                    writer.flush();
                });
    }
    @GetMapping("/payments/{id}") PaymentView payment(@CurrentUser Actor actor, @PathVariable UUID id) { return PaymentView.of(sales.payment(actor, id)); }
    @GetMapping("/payments/{id}/refunds") List<RefundView> refundsOf(@CurrentUser Actor actor, @PathVariable UUID id) { return sales.refunds(actor, id).stream().map(RefundView::of).toList(); }

    @PostMapping("/payments/{id}/refunds") @ResponseStatus(HttpStatus.CREATED)
    RefundView refund(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody NewRefund body) { return RefundView.of(refunds.create(actor, key, id, body.amountMinor(), body.reason())); }
    @GetMapping("/refunds")
    RefundPage refunds(@CurrentUser Actor actor, @RequestParam(required = false) RefundState state, @RequestParam(required = false) UUID pageToken, @RequestParam(defaultValue = "50") int size) {
        var page = refunds.list(actor, state, pageToken, size);
        return new RefundPage(page.refunds().stream().map(RefundView::of).toList(), page.next());
    }
    @GetMapping("/refunds/{id}") RefundView refund(@CurrentUser Actor actor, @PathVariable UUID id) { return RefundView.of(refunds.get(actor, id)); }
    @GetMapping("/refunds/{id}/history") List<HistoryEntry> history(@CurrentUser Actor actor, @PathVariable UUID id) { return refunds.history(actor, id); }
    @PostMapping("/refunds/{id}/signing")
    RefundView signing(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Revision body) { return RefundView.of(refunds.requestSigning(actor, key, id, body.expectedRevision())); }
    @PostMapping("/refunds/{id}/submit")
    RefundView submit(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Revision body) { return RefundView.of(refunds.submit(actor, key, id, body.expectedRevision())); }
    @PostMapping("/refunds/{id}/retry")
    RefundView retry(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Revision body) { return RefundView.of(refunds.retry(actor, key, id, body.expectedRevision())); }
    @PostMapping("/refunds/{id}/cancel")
    RefundView cancel(@CurrentUser Actor actor, @RequestHeader(KEY) String key, @PathVariable UUID id, @RequestBody Revision body) { return RefundView.of(refunds.cancel(actor, key, id, body.expectedRevision())); }

    @GetMapping("/settlements")
    List<Settlement> settlements(@CurrentUser Actor actor, @RequestParam LocalDate from, @RequestParam LocalDate to, @RequestParam(required = false) UUID merchantId, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) { return sales.settlements(actor, merchantId, from, to, page, size); }
    @GetMapping("/settlements/{id}")
    Sales.SettlementDetails settlement(@CurrentUser Actor actor, @PathVariable UUID id, @RequestParam(defaultValue = "0") int afterItem, @RequestParam(defaultValue = "100") int size) { return sales.settlement(actor, id, afterItem, size); }
}
