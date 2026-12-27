package ua.obs.acquiring.domain;

import java.util.UUID;

/** A card kept by the processing for one customer of a shop. expiry is YYMM. chargeable: the buyer has allowed charges without them. */
public record SavedCard(UUID id, String maskedNumber, String scheme, String expiry, boolean chargeable) {
    public SavedCard {
        if (id == null || maskedNumber == null || !maskedNumber.matches("[0-9]{6}\\*{2,9}[0-9]{4}") || !Texts.code(scheme) || expiry == null || !expiry.matches("[0-9]{4}")) throw AcquiringProblem.unavailable("INVALID_PROCESSING_RESPONSE");
    }
}
