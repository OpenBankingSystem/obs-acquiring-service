package ua.obs.acquiring.interfaces.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.UUID;
import ua.obs.acquiring.domain.*;

/** What leaves the service; signed bytes are available from eSign. */
final class Views {
    private Views() { }
    record Signing(UUID requestId, Instant expiresAt, boolean testSigning) {
        static Signing of(SigningRequest value) { return value == null ? null : new Signing(value.requestId(), value.expiresAt(), value.testSigning()); }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record MerchantView(UUID id, MerchantState state, long revision, MerchantTerms terms, String settlementIban, String contentHash, Signing signing, Tariff tariff, String decisionCode, String callbackUrl, boolean callbackSecretSet,
            UUID createdBy, Instant createdAt, Instant updatedAt) {
        static MerchantView of(Merchant m) {
            return new MerchantView(m.id(), m.state(), m.revision(), m.terms(), m.iban(), m.hash(), Signing.of(m.signing()), m.tariff(), m.decisionCode(), m.callbackUrl(), m.callbackSecretSet(), m.createdBy(), m.createdAt(), m.updatedAt());
        }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PaymentView(UUID id, UUID merchantId, Channel channel, String orderId, String terminalId, PaymentState state, long amountMinor, String currency, long refundedMinor, String description, CardDetails card, String declineCode,
            Instant createdAt, Instant expiresAt, Instant paidAt) {
        static PaymentView of(Payment p) {
            return new PaymentView(p.id(), p.merchantId(), p.channel(), p.orderId(), p.terminalId(), p.state(), p.amountMinor(), p.currency(), p.refundedMinor(), p.description(), p.card(), p.declineCode(), p.createdAt(), p.expiresAt(), p.paidAt());
        }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record RefundView(UUID id, UUID paymentId, long amountMinor, String currency, String reason, RefundState state, long revision, String contentHash, Signing signing, String failureCode, boolean retryable, UUID createdBy,
            Instant createdAt, Instant updatedAt) {
        static RefundView of(Refund r) {
            return new RefundView(r.id(), r.paymentId(), r.amountMinor(), r.currency(), r.reason(), r.state(), r.revision(), r.hash(), Signing.of(r.signing()), r.failureCode(), r.retryable(), r.createdBy(), r.createdAt(), r.updatedAt());
        }
    }
    /** For the shop's server: the page to send the buyer to and the result. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ShopPayment(UUID paymentId, String orderId, PaymentState state, long amountMinor, String currency, long refundedMinor, String checkoutUrl, String declineCode, Instant expiresAt, Instant paidAt) {
        static ShopPayment of(Payment p) {
            boolean payable = p.state() == PaymentState.CREATED || p.state() == PaymentState.DECLINED;
            return new ShopPayment(p.id(), p.orderId(), p.state(), p.amountMinor(), p.currency(), p.refundedMinor(), payable ? p.checkoutUrl() : null, p.declineCode(), p.expiresAt(), p.paidAt());
        }
    }
}
