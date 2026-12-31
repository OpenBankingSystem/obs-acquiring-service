package ua.obs.acquiring.interfaces.grpc;

import io.grpc.stub.StreamObserver;
import org.springframework.grpc.server.service.GrpcService;
import ua.obs.acquiring.api.v1.*;
import ua.obs.acquiring.application.MerchantStore;
import ua.obs.acquiring.application.ProcessingReports;
import ua.obs.acquiring.domain.CardDetails;
import ua.obs.acquiring.domain.Settlement;

@GrpcService
public class ProcessingEventsEndpoint extends AcquiringEventServiceGrpc.AcquiringEventServiceImplBase {
    private final ProcessingReports reports;
    public ProcessingEventsEndpoint(ProcessingReports reports) { this.reports = reports; }

    @Override public void reportPayment(ReportPaymentRequest r, StreamObserver<ReportPaymentResponse> observer) {
        Calls.respond(observer, () -> {
            var payment = reports.payment(new ProcessingReports.PaymentReport(r.getProcessingPaymentId(), r.hasPaymentId() ? Wire.uuid(r.getPaymentId()) : null, r.getProcessingMerchantId(),
                    Wire.named(ua.obs.acquiring.domain.Channel.class, r.getChannel(), "CHANNEL_"), r.getVersion(), Wire.named(ua.obs.acquiring.domain.PaymentState.class, r.getState(), "PAYMENT_STATE_"), r.getAmountMinor(), r.getCurrency(),
                    r.hasCard() ? card(r) : null, r.hasDeclineCode() ? r.getDeclineCode() : null, r.hasTerminalId() ? r.getTerminalId() : null, Wire.instant(r.hasOccurredAt(), r.getOccurredAt())));
            return ReportPaymentResponse.newBuilder().setPaymentId(payment.id().toString()).setVersion(payment.version()).build();
        });
    }
    private static CardDetails card(ReportPaymentRequest r) {
        var card = r.getCard(); var secure = r.getThreeDSecure();
        return new CardDetails(card.getMaskedNumber(), card.getScheme(), card.hasAuthorizationCode() ? card.getAuthorizationCode() : null, card.hasRrn() ? card.getRrn() : null,
                r.hasThreeDSecure() ? new CardDetails.ThreeDSecure(secure.getVersion(), secure.getStatus(), secure.hasEci() ? secure.getEci() : null) : null);
    }
    @Override public void reportRefund(ReportRefundRequest r, StreamObserver<ReportRefundResponse> observer) {
        Calls.respond(observer, () -> ReportRefundResponse.newBuilder().setRefundId(reports.refund(WorkloadAuthorizationInterceptor.CALLER.get(), new ProcessingReports.RefundReport(r.getProcessingRefundId(),
                r.hasRefundId() ? Wire.uuid(r.getRefundId()) : null, r.getProcessingPaymentId(), r.getAmountMinor(), r.getCurrency(), r.getRejectionCode().isEmpty() ? null : r.getRejectionCode(),
                Wire.instant(r.hasOccurredAt(), r.getOccurredAt()), r.hasContentHash() ? r.getContentHash() : null)).id().toString()).build());
    }
    private enum State { ACTIVE, BLOCKED, REMOVED }
    @Override public void reportTerminal(ReportTerminalRequest r, StreamObserver<ReportTerminalResponse> observer) {
        Calls.respond(observer, () -> ReportTerminalResponse.newBuilder().setVersion(reports.terminal(new MerchantStore.Terminal(r.getTerminalId(), null, r.getVersion(),
                Wire.named(State.class, r.getState(), "TERMINAL_STATE_").name(), r.getModel(), r.getAddress()), r.getProcessingMerchantId())).build());
    }
    @Override public void reportSettlement(ReportSettlementRequest r, StreamObserver<ReportSettlementResponse> observer) {
        Calls.respond(observer, () -> ReportSettlementResponse.newBuilder().setVersion(reports.settlement(new ProcessingReports.SettlementReport(r.getSettlementId(), r.getProcessingMerchantId(), r.getVersion(),
                Wire.date(r.getSettlementDate()), r.getCurrency(), r.getGrossMinor(), r.getReturnedMinor(), r.getFeeMinor(), r.getWithheldMinor(), r.getNetMinor(), r.getPostingReference().isEmpty() ? null : r.getPostingReference(),
                r.getItemsList().stream().map(item -> new Settlement.Item(Wire.named(Settlement.ItemType.class, item.getType(), "SETTLEMENT_ITEM_TYPE_"), item.getReference(), item.getAmountMinor(), item.getFeeMinor())).toList()))).build());
    }
}
