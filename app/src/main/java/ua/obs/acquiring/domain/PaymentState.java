package ua.obs.acquiring.domain;

/** After a decline the buyer may try again until the payment expires. */
public enum PaymentState {
    CREATED, PAID, DECLINED, REVERSED, EXPIRED;
    /** Money that was taken wins over our own clock: a report may come after the expiry. */
    public boolean canBecome(PaymentState next) {
        return switch (this) {
            case CREATED, DECLINED, EXPIRED -> next == PAID || next == DECLINED || next == REVERSED;
            case PAID -> next == PAID || next == REVERSED;
            case REVERSED -> next == REVERSED;
        };
    }
}
