package ua.obs.acquiring.domain;

import java.util.UUID;

/** What the signature matrix signs: exact JSON bytes of one revision of an application or a refund. */
public record SignedDocument(String type, UUID id, UUID clientId, long revision, byte[] content, String hash, SigningRequest signing) {
    public static final String MERCHANT = "ACQUIRING_MERCHANT", REFUND = "ACQUIRING_REFUND";
}
