package ua.obs.acquiring.domain;

import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** What the bank says it paid for a day. Its figures are kept as they are; discrepancies name what does not add up. */
public record Settlement(UUID id, String bankSettlementId, UUID merchantId, UUID clientId, UUID accountId, long version, LocalDate date, String currency, long grossMinor, long returnedMinor,
        long feeMinor, long withheldMinor, long netMinor, String postingReference, List<String> discrepancies, Credit credit, Long creditedMinor) {
    public enum ItemType { SALE, REFUND, CHARGEBACK }
    public record Item(ItemType type, String reference, long amountMinor, long feeMinor) {
        public Item { if (type == null || !Texts.token(reference, 128) || amountMinor < 1) throw AcquiringProblem.invalid("INVALID_SETTLEMENT_ITEM"); }
    }
    /** NOTHING_DUE when the net is not positive; MISMATCH when the account got another amount. */
    public enum Credit { EXPECTED, OVERDUE, CREDITED, MISMATCH, NOTHING_DUE }

    public static List<String> discrepancies(long gross, long returned, long fee, long withheld, long net, List<Item> items) {
        var found = new ArrayList<String>();
        if (!sum(gross, -returned, -fee, -withheld).equals(BigInteger.valueOf(net))) found.add("NET_AMOUNT");
        if (!of(items, true).equals(BigInteger.valueOf(gross))) found.add("GROSS_AMOUNT");
        if (!of(items, false).equals(BigInteger.valueOf(returned))) found.add("RETURNED_AMOUNT");
        if (!items.stream().map(item -> BigInteger.valueOf(item.feeMinor())).reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.valueOf(fee))) found.add("FEE_AMOUNT");
        return List.copyOf(found);
    }
    private static BigInteger of(List<Item> items, boolean sales) {
        return items.stream().filter(item -> (item.type() == ItemType.SALE) == sales).map(item -> BigInteger.valueOf(item.amountMinor())).reduce(BigInteger.ZERO, BigInteger::add);
    }
    private static BigInteger sum(long... values) { var total = BigInteger.ZERO; for (long value : values) total = total.add(BigInteger.valueOf(value)); return total; }
}
