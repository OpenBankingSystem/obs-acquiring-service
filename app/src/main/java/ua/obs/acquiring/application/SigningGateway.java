package ua.obs.acquiring.application;

import java.time.Instant;
import ua.obs.acquiring.domain.SignedDocument;
import ua.obs.acquiring.domain.SigningEvidence;
import ua.obs.acquiring.domain.SigningRequest;

/** eSign service. Implementations check that every answer belongs to exactly this document and these bytes. */
public interface SigningGateway {
    SigningRequest register(SignedDocument document, int attempt, Instant expiresAt);
    /** Throws CONFLICT until the signature matrix is complete. */
    SigningEvidence evidence(SignedDocument document);
}
