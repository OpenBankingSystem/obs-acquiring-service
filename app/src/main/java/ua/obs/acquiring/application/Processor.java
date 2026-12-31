package ua.obs.acquiring.application;

import java.util.List;
import java.util.UUID;
import ua.obs.acquiring.domain.*;

/** The bank's processing. */
public interface Processor {
    record Checkout(String processingPaymentId, String url) { }
    /** Without a connector online payments cannot be opened and refunds wait. */
    boolean configured();
    /** Safe to repeat for the same payment. Throws UNAVAILABLE. url is null for a charge of a saved card. */
    Checkout open(Merchant merchant, Payment payment, PaymentOrder order);
    List<SavedCard> cards(Merchant merchant, String customerId);
    void deleteCard(Merchant merchant, String customerId, UUID cardId);
    BankReply refund(Refund refund, Payment payment, Merchant merchant, SigningEvidence evidence);
    /** What became of an earlier refund() call. Never sends anything. */
    BankReply lookup(Refund refund, Payment payment, Merchant merchant);
}
