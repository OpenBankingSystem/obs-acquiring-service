package ua.obs.acquiring.domain;

/** Only an explicit refusal is final; anything unclear is retried with the same ID. */
public record BankReply(Outcome outcome, String bankId, String code) {
    public enum Outcome { ACCEPTED, REFUSED, UNKNOWN }
    public static BankReply accepted(String bankId) { return new BankReply(Outcome.ACCEPTED, bankId, null); }
    public static BankReply refused(String code) { return new BankReply(Outcome.REFUSED, null, code); }
    public static BankReply unknown(String code) { return new BankReply(Outcome.UNKNOWN, null, code); }
}
