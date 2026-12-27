package ua.obs.acquiring.domain;

import java.time.Instant;
import java.util.UUID;

/** Request opened in eSign for the company's signature matrix. The attempt grows when an expired request is replaced. */
public record SigningRequest(UUID requestId, Instant expiresAt, String signingHash, int attempt, boolean testSigning) {
    public boolean active(Instant now) { return now.isBefore(expiresAt); }
}
