package ua.obs.acquiring.domain;

/**
 * Request of a shop's server. orderId is unique in the shop and makes a repeated request safe. customerId: the shop's own ID
 * of the buyer, needed to keep cards. recurring: ask the buyer to allow later charges. savedCardId: such a charge, without a page.
 */
public record PaymentOrder(String orderId, Long amountMinor, String currency, String description, String returnUrl, Integer expiresInMinutes, String customerId, Boolean recurring, java.util.UUID savedCardId) {
    private static final long MAXIMUM = 100_000_000_000L;
    public PaymentOrder checked() {
        if (!Texts.token(orderId, 64)) throw AcquiringProblem.invalid("INVALID_ORDER_ID");
        if (amountMinor == null || amountMinor < 1 || amountMinor > MAXIMUM) throw AcquiringProblem.invalid("INVALID_AMOUNT");
        if (!Currencies.UAH.equals(currency)) throw AcquiringProblem.invalid("UNSUPPORTED_CURRENCY");
        if (!Texts.line(description, 255)) throw AcquiringProblem.invalid("INVALID_DESCRIPTION");
        if (Texts.cardNumber(orderId) || Texts.cardNumber(description) || Texts.cardNumber(returnUrl)) throw AcquiringProblem.invalid("CARD_NUMBER_NOT_ALLOWED");
        if (!Texts.https(returnUrl, 500)) throw AcquiringProblem.invalid("INVALID_RETURN_URL");
        int minutes = expiresInMinutes == null ? 60 : expiresInMinutes;
        if (minutes < 5 || minutes > 7 * 24 * 60) throw AcquiringProblem.invalid("INVALID_EXPIRY");
        boolean asks = Boolean.TRUE.equals(recurring);
        if (customerId == null ? asks || savedCardId != null : !Texts.token(customerId, 64)) throw AcquiringProblem.invalid("INVALID_CUSTOMER_ID");
        if (Texts.cardNumber(customerId)) throw AcquiringProblem.invalid("CARD_NUMBER_NOT_ALLOWED");
        if (asks && savedCardId != null) throw AcquiringProblem.invalid("INVALID_RECURRING");
        return new PaymentOrder(orderId, amountMinor, currency, description, returnUrl, minutes, customerId, asks, savedCardId);
    }
}
