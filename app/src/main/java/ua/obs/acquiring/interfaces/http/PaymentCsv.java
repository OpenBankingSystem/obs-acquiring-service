package ua.obs.acquiring.interfaces.http;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import ua.obs.acquiring.domain.Currencies;
import ua.obs.acquiring.domain.Payment;

/** Semicolons, CRLF and UTF-8 with a byte order mark, as spreadsheets expect. */
final class PaymentCsv {
    static final String HEADER = "\uFEFFpaymentId;createdAt;paidAt;channel;orderId;terminalId;state;amount;refunded;currency;card;scheme;rrn;description\r\n";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Europe/Kyiv"));
    private PaymentCsv() { }

    static String row(Payment p) {
        var card = p.card();
        return Stream.of(p.id().toString(), TIME.format(p.createdAt()), p.paidAt() == null ? "" : TIME.format(p.paidAt()), p.channel().name(), p.orderId(), p.terminalId(), p.state().name(), money(p.currency(), p.amountMinor()),
                money(p.currency(), p.refundedMinor()), p.currency(), card == null ? "" : card.maskedNumber(), card == null ? "" : card.scheme(), card == null ? "" : card.rrn(), p.description()).map(PaymentCsv::cell).collect(Collectors.joining(";")) + "\r\n";
    }
    private static String money(String currency, long minor) { BigDecimal value = Currencies.major(currency, minor); return value.toPlainString().replace('.', ','); }
    /** A text that starts like a formula would be calculated by the spreadsheet. */
    static String cell(String value) {
        if (value == null) return "";
        var text = !value.isEmpty() && "=+-@\t".indexOf(value.charAt(0)) >= 0 ? "'" + value : value;
        return text.matches("[^;\"\\r\\n]*") ? text : '"' + text.replace("\"", "\"\"") + '"';
    }
}
