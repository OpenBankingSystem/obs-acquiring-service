package ua.obs.acquiring.interfaces.grpc;

import io.grpc.stub.StreamObserver;
import org.springframework.grpc.server.service.GrpcService;
import ua.obs.acquiring.api.v1.*;
import ua.obs.acquiring.application.MerchantReviews;
import ua.obs.acquiring.domain.AcquiringProblem;
import ua.obs.acquiring.domain.Merchant;

@GrpcService
public class ReviewEndpoint extends AcquiringReviewServiceGrpc.AcquiringReviewServiceImplBase {
    private final MerchantReviews reviews;
    public ReviewEndpoint(MerchantReviews reviews) { this.reviews = reviews; }

    @Override public void listMerchants(ListMerchantsRequest r, StreamObserver<ListMerchantsResponse> observer) {
        Calls.respond(observer, () -> {
            Wire.uuid(r.getEmployeeId());
            int size = r.getPageSize();
            if (size < 1 || size > 200) throw AcquiringProblem.invalid("INVALID_PAGE_SIZE");
            var found = reviews.list(state(r.getState()), r.getPageToken().isEmpty() ? null : Wire.uuid(r.getPageToken()), size + 1); boolean more = found.size() > size;
            return ListMerchantsResponse.newBuilder().addAllMerchants((more ? found.subList(0, size) : found).stream().map(ReviewEndpoint::view).toList()).setNextPageToken(more ? found.get(size - 1).id().toString() : "").build();
        });
    }
    @Override public void decideMerchant(DecideMerchantRequest r, StreamObserver<MerchantReview> observer) {
        Calls.respond(observer, () -> view(switch (r.getDecisionCase()) {
            case APPROVAL -> {
                if (!r.getApproval().hasTariff()) throw AcquiringProblem.invalid("TARIFF_REQUIRED");
                var tariff = r.getApproval().getTariff();
                yield reviews.approve(Wire.uuid(r.getEmployeeId()), Wire.uuid(r.getMerchantId()), r.getExpectedRevision(),
                        new ua.obs.acquiring.domain.Tariff(tariff.getRateBasisPoints(), tariff.getFixedFeeMinor()), r.getApproval().getProcessingMerchantId());
            }
            case REJECTION -> reviews.reject(Wire.uuid(r.getEmployeeId()), Wire.uuid(r.getMerchantId()), r.getExpectedRevision(), r.getRejection().getCode());
            case DECISION_NOT_SET -> throw AcquiringProblem.invalid("DECISION_REQUIRED");
        }));
    }
    @Override public void changeMerchantState(ChangeMerchantStateRequest r, StreamObserver<MerchantReview> observer) {
        Calls.respond(observer, () -> view(reviews.changeState(Wire.uuid(r.getEmployeeId()), Wire.uuid(r.getMerchantId()), r.getExpectedRevision(), state(r.getState()), r.getReasonCode())));
    }

    private static ua.obs.acquiring.domain.MerchantState state(MerchantState value) { return Wire.named(ua.obs.acquiring.domain.MerchantState.class, value, "MERCHANT_STATE_"); }
    private static MerchantReview view(Merchant merchant) {
        var terms = merchant.terms();
        var view = MerchantReview.newBuilder().setMerchantId(merchant.id().toString()).setClientId(merchant.clientId().toString()).setRevision(merchant.revision()).setState(MerchantState.valueOf("MERCHANT_STATE_" + merchant.state()))
                .setChannel(Channel.valueOf("CHANNEL_" + terms.channel())).setName(terms.name()).setMcc(terms.mcc()).setSiteUrl(text(terms.siteUrl())).setAddress(text(terms.address())).setSettlementIban(text(merchant.iban()))
                .setProcessingMerchantId(text(merchant.processingMerchantId())).setDecisionCode(text(merchant.decisionCode())).setUpdatedAt(Wire.timestamp(merchant.updatedAt()));
        if (merchant.tariff() != null) view.setTariff(Tariff.newBuilder().setRateBasisPoints(merchant.tariff().rateBasisPoints()).setFixedFeeMinor(merchant.tariff().fixedFeeMinor()));
        return view.build();
    }
    private static String text(String value) { return value == null ? "" : value; }
}
