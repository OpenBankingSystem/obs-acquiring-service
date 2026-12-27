package ua.obs.acquiring.infrastructure.clients;

import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Timestamps;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import ua.obs.acquiring.application.SigningGateway;
import ua.obs.acquiring.domain.AcquiringProblem;
import ua.obs.acquiring.domain.SignedDocument;
import ua.obs.acquiring.domain.SigningEvidence;
import ua.obs.acquiring.domain.SigningRequest;
import ua.obs.acquiring.infrastructure.esignwire.AuthorizationEvidence;
import ua.obs.acquiring.infrastructure.esignwire.EsignServiceGrpc;
import ua.obs.acquiring.infrastructure.esignwire.ReadAuthorizationRequest;
import ua.obs.acquiring.infrastructure.esignwire.RegisterDocumentRequest;

/** Two identities: the owner registers the content, a separate reader takes the evidence. */
@Component
class GrpcSigningGateway implements SigningGateway, DisposableBean {
    private static final int MAX_MESSAGE = 8 * 1024 * 1024;
    private static final int MAX_SIGNATURES = 50;
    private static final Set<String> MATRIX_PROBLEMS = Set.of("SIGNATURE_MATRIX_NOT_CONFIGURED", "SIGNATURE_OTP_UNAVAILABLE", "TOO_MANY_REQUIRED_SIGNATURES");
    private final ManagedChannel owner;
    private final ManagedChannel reader;
    private final SigningEnvelope envelope;
    private final TestSigningPolicy testSigning;
    private final Clock clock;
    private final long deadlineMs;

    GrpcSigningGateway(DependencyProperties config, SigningEnvelope envelope, TestSigningPolicy testSigning, Clock clock) {
        owner = Channels.open(config.esign(), config.certificate(), config.privateKey(), config.ca(), MAX_MESSAGE);
        reader = Channels.open(config.esign(), config.evidenceCertificate(), config.evidencePrivateKey(), config.ca(), MAX_MESSAGE);
        this.envelope = envelope; this.testSigning = testSigning; this.clock = clock; deadlineMs = config.deadlineMs();
    }

    @Override public SigningRequest register(SignedDocument document, int attempt, Instant expiresAt) {
        try {
            var result = EsignServiceGrpc.newBlockingStub(owner).withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS).registerDocument(RegisterDocumentRequest.newBuilder()
                    .setClientId(document.clientId().toString()).setResourceType(document.type()).setResourceId(document.id().toString())
                    .setResourceRevision(document.revision()).setContentHash(document.hash()).setContent(ByteString.copyFrom(document.content()))
                    .setDisplayJson(new String(document.content(), java.nio.charset.StandardCharsets.UTF_8)).setUseSignatureMatrix(true)
                    .setExpiresAt(Timestamp.newBuilder().setSeconds(expiresAt.getEpochSecond()).setNanos(expiresAt.getNano()))
                    .setIdempotencyKey(document.type() + ":" + document.id() + ":" + attempt).build());
            var id = Channels.identifier(result.getId());
            if (id == null || !document.clientId().toString().equals(result.getClientId()) || !document.type().equals(result.getResourceType())
                    || !document.id().toString().equals(result.getResourceId()) || result.getResourceRevision() != document.revision()
                    || !document.hash().equals(result.getContentHash()) || !result.hasExpiresAt() || result.getTestSigning() && !testSigning.enabled()
                    || !envelope.covers(document, Base64.getDecoder().decode(result.getContentBase64()), result.getSigningHash(), result.getTestSigning())) throw invalid();
            return new SigningRequest(id, instant(result.getExpiresAt()), result.getSigningHash(), attempt, result.getTestSigning());
        } catch (StatusRuntimeException error) {
            var code = String.valueOf(error.getStatus().getDescription());
            throw switch (error.getStatus().getCode()) {
                // The company can repair these itself, so it must see the reason.
                case ABORTED, FAILED_PRECONDITION -> AcquiringProblem.conflict(MATRIX_PROBLEMS.contains(code) ? code : "SIGNING_REQUEST_ALREADY_OPEN");
                default -> unavailable();
            };
        } catch (IllegalArgumentException malformed) { throw invalid(); }
    }

    @Override public SigningEvidence evidence(SignedDocument document) {
        try {
            return verified(document, EsignServiceGrpc.newBlockingStub(reader).withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS).readAuthorization(
                    ReadAuthorizationRequest.newBuilder().setClientId(document.clientId().toString()).setRequestId(document.signing().requestId().toString()).build()));
        } catch (StatusRuntimeException error) {
            throw switch (error.getStatus().getCode()) {
                case ABORTED, FAILED_PRECONDITION -> AcquiringProblem.conflict("SIGNATURE_REQUIRED");
                default -> unavailable();
            };
        }
    }

    private SigningEvidence verified(SignedDocument document, AuthorizationEvidence evidence) {
        var request = document.signing();
        boolean test = evidence.getTestSigning();
        if (test != request.testSigning() || test && !testSigning.enabled()) throw invalid();
        var session = uuid(evidence.getMatrixSessionId());
        var common = evidence.getSignedContent().toByteArray();
        if (!request.requestId().toString().equals(evidence.getRequestId()) || !document.clientId().toString().equals(evidence.getClientId())
                || !document.type().equals(evidence.getResourceType()) || !document.id().toString().equals(evidence.getResourceId())
                || evidence.getResourceRevision() != document.revision() || !document.hash().equals(evidence.getContentHash())
                || !request.signingHash().equals(evidence.getSigningHash()) || !(test ? "TEST_VERIFIED" : "VERIFIED").equals(evidence.getState())
                || session == null || evidence.getMatrixRevision() < 1 || !envelope.covers(document, common, evidence.getSigningHash(), test)) throw invalid();
        int count = test ? evidence.getTestApprovalsCount() : evidence.getSignaturesCount();
        if (count < 1 || count > MAX_SIGNATURES || (test ? evidence.getSignaturesCount() : evidence.getTestApprovalsCount()) != 0) throw invalid();
        var signers = new HashSet<List<UUID>>();
        var signatures = new ArrayList<SigningEvidence.Signature>();
        for (var signature : evidence.getSignaturesList()) {
            var user = Channels.identifier(signature.getUserId()); var key = Channels.identifier(signature.getKeyId()); var group = uuid(signature.getGroupId());
            if (key == null || !encoded(signature.getCertificateBase64()) || !encoded(signature.getSignatureBase64())) throw invalid();
            person(document, evidence, signers, user, group, signature.getSignedContent().toByteArray(), signature.hasVerifiedAt(), signature.getVerifiedAt());
            signatures.add(new SigningEvidence.Signature(user, group, key, signature.getCertificateBase64(), signature.getSignatureBase64(),
                    signature.getSignedContent().toByteArray(), instant(signature.getVerifiedAt())));
        }
        var approvals = new ArrayList<SigningEvidence.TestApproval>();
        for (var approval : evidence.getTestApprovalsList()) {
            var user = Channels.identifier(approval.getUserId()); var group = uuid(approval.getGroupId());
            person(document, evidence, signers, user, group, approval.getSignedContent().toByteArray(), approval.hasApprovedAt(), approval.getApprovedAt());
            approvals.add(new SigningEvidence.TestApproval(user, group, approval.getSignedContent().toByteArray(), instant(approval.getApprovedAt())));
        }
        return new SigningEvidence(request.requestId(), common, evidence.getSigningHash(), session, evidence.getMatrixRevision(), signatures, approvals, test);
    }
    /** One person signs once for each group. */
    private void person(SignedDocument document, AuthorizationEvidence evidence, Set<List<UUID>> signers, UUID user, UUID group, byte[] signed, boolean timed, Timestamp at) {
        if (user == null || group == null || !signers.add(List.of(user, group)) || !timed || !Timestamps.isValid(at) || instant(at).isAfter(clock.instant().plusSeconds(60))
                || !envelope.coversGroup(document, evidence.getSignedContent().toByteArray(), signed, evidence.getMatrixSessionId(), evidence.getMatrixRevision(),
                        group.toString(), user.toString())) throw invalid();
    }

    /** Matrix groups and sessions need not be version 7. */
    private static UUID uuid(String value) {
        try {
            var id = UUID.fromString(value);
            return id.toString().equals(value) ? id : null;
        } catch (IllegalArgumentException malformed) { return null; }
    }
    private static boolean encoded(String value) {
        try { return Base64.getDecoder().decode(value).length > 0; } catch (IllegalArgumentException malformed) { return false; }
    }
    private static Instant instant(Timestamp value) { return Instant.ofEpochSecond(value.getSeconds(), value.getNanos()); }
    private static AcquiringProblem invalid() { return AcquiringProblem.conflict("INVALID_SIGNING_EVIDENCE"); }
    private static AcquiringProblem unavailable() { return AcquiringProblem.unavailable("ESIGN_UNAVAILABLE"); }
    @Override public void destroy() { owner.shutdownNow(); reader.shutdownNow(); }
}
