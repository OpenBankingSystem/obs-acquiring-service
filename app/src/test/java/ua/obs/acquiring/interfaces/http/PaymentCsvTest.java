package ua.obs.acquiring.interfaces.http;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PaymentCsvTest {
    @Test void textCannotBecomeAFormulaOrAnotherCell() {
        assertThat(PaymentCsv.cell("=1+1")).isEqualTo("'=1+1");
        assertThat(PaymentCsv.cell("a;\"b\"\n")).isEqualTo("\"a;\"\"b\"\"\n\"");
        assertThat(PaymentCsv.cell(null)).isEmpty();
    }
}
