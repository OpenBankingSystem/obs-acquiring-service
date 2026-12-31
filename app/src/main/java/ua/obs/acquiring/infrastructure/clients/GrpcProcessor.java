package ua.obs.acquiring.infrastructure.clients;

import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import ua.obs.acquiring.api.v1.*;
import ua.obs.acquiring.application.AcquiringProperties;
import ua.obs.acquiring.application.Processor;
import ua.obs.acquiring.domain.*;

@Component
class GrpcProcessor implements Processor, DisposableBean {
    private final ManagedChannel channel;
    private final long deadlineMs;
    private final TestSigningPolicy testSigning;

    GrpcProcessor(BankProperties config, AcquiringProperties settings, TestSigningPolicy testSigning) {
        if (settings.dispatchLease().toMillis() < config.deadlineMs() + 1000) throw new IllegalArgumentException("The dispatch lease must outlive the bank deadline");
        channel = config.configured() ? Channels.open(config.address(), config.certificate(), config.privateKey(), config.ca(), 16384) : null;
        deadlineMs = config.deadlineMs();
        this.testSigning = testSigning;
    }
    @Override public boolean configured() { return channel != null; }

    @Override public Checkout open(Merchant merchant, Payment payment, PaymentOrder order) {
        var terms = merchant.terms();
        var request = OpenCheckoutRequest.newBuilder().setPaymentId(payment.id().toString()).setProcessingMerchantId(merchant.processingMerchantId()).setOrderId(payment.orderId())
                .setAmountMinor(payment.amountMinor()).setCurrency(payment.currency()).setDescription(payment.description()).setReturnUrl(payment.returnUrl()).setExpiresAt(timestamp(payment.expiresAt()))
                .setMerchantName(terms.name()).setMerchantCategoryCode(terms.mcc()).setMerchantUrl(terms.siteUrl()).setCustomerId(order.customerId() == null ? "" : order.customerId()).setRecurring(order.recurring());
        if (order.savedCardId() != null) {
            var id = cards(stub -> stub.chargeSavedCard(ChargeSavedCardRequest.newBuilder().setPayment(request).setCardId(order.savedCardId().toString()).build())).getProcessingPaymentId();
            if (!token(id)) throw AcquiringProblem.unavailable("INVALID_PROCESSING_RESPONSE");
            return new Checkout(id, null);
        }
        try {
            var response = client().openCheckout(request.build());
            if (!token(response.getProcessingPaymentId()) || !Texts.https(response.getCheckoutUrl(), 1000)) throw AcquiringProblem.unavailable("INVALID_PROCESSING_RESPONSE");
            return new Checkout(response.getProcessingPaymentId(), response.getCheckoutUrl());
        } catch (StatusRuntimeException error) { throw AcquiringProblem.unavailable("PROCESSING_UNAVAILABLE"); }
    }
    private static boolean token(String id) { return Texts.token(id, 128) && !Texts.cardNumber(id); }
    @Override public List<ua.obs.acquiring.domain.SavedCard> cards(Merchant merchant, String customerId) {
        return cards(stub -> stub.listSavedCards(ListSavedCardsRequest.newBuilder().setProcessingMerchantId(merchant.processingMerchantId()).setCustomerId(customerId).build())).getCardsList().stream()
                .map(card -> new ua.obs.acquiring.domain.SavedCard(Channels.anyIdentifier(card.getCardId()), card.getMaskedNumber(), card.getScheme(), card.getExpiry(), card.getChargeable())).toList();
    }
    @Override public void deleteCard(Merchant merchant, String customerId, UUID cardId) {
        cards(stub -> stub.deleteSavedCard(DeleteSavedCardRequest.newBuilder().setProcessingMerchantId(merchant.processingMerchantId()).setCustomerId(customerId).setCardId(cardId.toString()).build()));
    }
    private <T> T cards(Function<SavedCardProcessorGrpc.SavedCardProcessorBlockingStub, T> call) {
        try { return call.apply(SavedCardProcessorGrpc.newBlockingStub(channel).withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS)); }
        catch (StatusRuntimeException error) {
            throw switch (error.getStatus().getCode()) {
                case UNIMPLEMENTED -> AcquiringProblem.unprocessable("SAVED_CARDS_NOT_SUPPORTED");
                case NOT_FOUND -> AcquiringProblem.notFound("CARD_NOT_FOUND");
                case FAILED_PRECONDITION -> AcquiringProblem.unprocessable("CARD_NOT_CHARGEABLE");
                default -> AcquiringProblem.unavailable("PROCESSING_UNAVAILABLE");
            };
        }
    }

    @Override public BankReply refund(Refund refund, Payment payment, Merchant merchant, SigningEvidence evidence) {
        if (evidence.testSigning() && !testSigning.enabled()) return BankReply.refused("TEST_SIGNING_DISABLED");
        var request = SubmitRefundRequest.newBuilder().setRefundId(refund.id().toString()).setProcessingMerchantId(merchant.processingMerchantId()).setProcessingPaymentId(payment.processingPaymentId())
                .setAmountMinor(refund.amountMinor()).setCurrency(refund.currency()).setReason(refund.reason()).setContentHash(refund.hash()).setSignedBody(ByteString.copyFrom(evidence.signedContent()))
                .setSigningHash(evidence.signingHash()).setMatrixSessionId(evidence.matrixSessionId().toString()).setMatrixRevision(evidence.matrixRevision()).setTestSigning(evidence.testSigning());
        for (var signature : evidence.signatures()) request.addSignatures(RefundSignature.newBuilder().setUserId(signature.userId().toString()).setGroupId(signature.groupId().toString()).setKeyId(signature.keyId().toString())
                .setCertificateBase64(signature.certificateBase64()).setSignatureBase64(signature.signatureBase64()).setSignedBody(ByteString.copyFrom(signature.signedContent())).setVerifiedAt(timestamp(signature.verifiedAt())));
        for (var approval : evidence.testApprovals()) request.addTestApprovals(RefundTestApproval.newBuilder().setUserId(approval.userId().toString()).setGroupId(approval.groupId().toString())
                .setSignedBody(ByteString.copyFrom(approval.signedContent())).setApprovedAt(timestamp(approval.approvedAt())));
        try {
            var response = client().submitRefund(request.build()); var id = response.getProcessingRefundId();
            if (response.getAccepted()) return response.getRetryable() || !response.getCode().isEmpty() || !token(id) ? BankReply.unknown("INVALID_PROCESSING_RESPONSE") : BankReply.accepted(id);
            // An empty answer must never end a refund.
            if (!id.isEmpty() || !response.getRetryable() && response.getCode().isBlank()) return BankReply.unknown("INVALID_PROCESSING_RESPONSE");
            if (response.getRetryable()) return BankReply.unknown("PROCESSING_NOT_READY");
            if (!Texts.code(response.getCode()) || Refund.ATTEMPTS_EXHAUSTED.equals(response.getCode()))
                return BankReply.unknown("INVALID_PROCESSING_RESPONSE");
            return BankReply.refused(response.getCode());
        } catch (StatusRuntimeException error) {
            return switch (error.getStatus().getCode()) {
                case INVALID_ARGUMENT, FAILED_PRECONDITION, OUT_OF_RANGE -> BankReply.refused("PROCESSING_REJECTED");
                // A lost connection or a deadline never proves that the money was not returned.
                default -> BankReply.unknown("PROCESSING_UNAVAILABLE");
            };
        }
    }
    @Override public BankReply lookup(Refund refund, Payment payment, Merchant merchant) {
        var request = LookupRefundRequest.newBuilder().setRefundId(refund.id().toString()).setProcessingMerchantId(merchant.processingMerchantId()).setProcessingPaymentId(payment.processingPaymentId())
                .setContentHash(refund.hash()).build();
        try {
            var response = client().lookupRefund(request); var id = response.getProcessingRefundId();
            if (!response.getRefundId().equals(request.getRefundId()) || !response.getContentHash().equals(request.getContentHash())) return BankReply.unknown("INVALID_PROCESSING_RESPONSE");
            if (response.getStatus() == RefundLookupStatus.REFUND_LOOKUP_STATUS_ACCEPTED) return token(id) ? BankReply.accepted(id) : BankReply.unknown("INVALID_PROCESSING_RESPONSE");
            if (!id.isEmpty()) return BankReply.unknown("INVALID_PROCESSING_RESPONSE");
            return switch (response.getStatus()) {
                case REFUND_LOOKUP_STATUS_NOT_ACCEPTED -> BankReply.notAccepted();
                case REFUND_LOOKUP_STATUS_REJECTED -> BankReply.refused(Texts.code(response.getCode()) && !Refund.ATTEMPTS_EXHAUSTED.equals(response.getCode()) ? response.getCode() : "PROCESSING_REJECTED");
                default -> BankReply.unknown("PROCESSING_OUTCOME_UNKNOWN");
            };
        } catch (StatusRuntimeException error) {
            // Even NOT_FOUND proves nothing: a delayed submission may still arrive.
            return BankReply.unknown("PROCESSING_UNAVAILABLE");
        }
    }
    private AcquiringProcessorGrpc.AcquiringProcessorBlockingStub client() { return AcquiringProcessorGrpc.newBlockingStub(channel).withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS); }
    private static Timestamp timestamp(Instant value) { return Timestamp.newBuilder().setSeconds(value.getEpochSecond()).setNanos(value.getNano()).build(); }
    @Override public void destroy() { if (channel != null) channel.shutdownNow(); }
}
