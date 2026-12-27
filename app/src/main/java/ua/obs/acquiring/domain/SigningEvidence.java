package ua.obs.acquiring.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Verified evidence copied from eSign, so that sending to the bank does not depend on eSign. Every person signed
 * their own bytes for a group of the signature matrix; signedContent is the envelope common to all of them.
 */
public record SigningEvidence(UUID requestId, byte[] signedContent, String signingHash, UUID matrixSessionId, long matrixRevision,
        List<Signature> signatures, List<TestApproval> testApprovals, boolean testSigning) {
    public record Signature(UUID userId, UUID groupId, UUID keyId, String certificateBase64, String signatureBase64, byte[] signedContent, Instant verifiedAt) { }
    public record TestApproval(UUID userId, UUID groupId, byte[] signedContent, Instant approvedAt) { }
}
