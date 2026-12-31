package ua.obs.acquiring.domain;

/** Only an explicit refusal is final. NOT_ACCEPTED is the bank's proof that it never took the refund; anything unclear is looked up. The key is always the same refund ID. */
public record BankReply(Outcome outcome, String bankId, String code) {
    public enum Outcome { ACCEPTED, REFUSED, NOT_ACCEPTED, UNKNOWN }
    public static BankReply accepted(String bankId) { return new BankReply(Outcome.ACCEPTED, bankId, null); }
    public static BankReply refused(String code) { return new BankReply(Outcome.REFUSED, null, code); }
    public static BankReply notAccepted() { return new BankReply(Outcome.NOT_ACCEPTED, null, null); }
    public static BankReply unknown(String code) { return new BankReply(Outcome.UNKNOWN, null, code); }
}
