package ua.obs.acquiring.domain;

import java.time.Instant;
import java.util.UUID;

public record Payment(UUID id, UUID merchantId, UUID clientId, Channel channel, String orderId, String fingerprint, long amountMinor, String currency, String description, String returnUrl,
        String checkoutUrl, String processingPaymentId, String terminalId, PaymentState state, long version, CardDetails card, String declineCode, long refundedMinor,
        Instant createdAt, Instant expiresAt, Instant paidAt, String reportFingerprint) { }
