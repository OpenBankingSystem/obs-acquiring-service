package ua.obs.acquiring.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TextsTest {
    @Test void bankCodesAndCardSchemesCannotCarryUnmaskedNumbers() {
        for (var code : new String[] {"REFUSED_4444333322221111", "BANK_4444_3333_2222_1112", "X123456789012"}) {
            assertThat(Texts.code(code)).isFalse();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> new CardDetails("444433******1111", code, null, null, null))
                    .isInstanceOf(AcquiringProblem.class);
        }
        assertThat(Texts.code("DECLINED_51")).isTrue();
        assertThat(new CardDetails("444433******1111", "VISA", "A12", "123456789012", null).rrn()).isEqualTo("123456789012");
    }

    @Test void findsCardNumbersButNotOtherLongNumbers() {
        for (var text : new String[] {"4444333322221111", "Картка 4444 3333 2222 1111 Іваненко", "№5168-7551-2345-6788", "x378282246310005y"}) assertThat(Texts.cardNumber(text)).as(text).isTrue();
        for (var text : new String[] {null, "", "Замовлення 20261223000187", "4444333322221112", "+380441234567", "444433******1111", "00000000000000"}) assertThat(Texts.cardNumber(text)).as(text).isFalse();
    }
    @Test void acceptsOnlyPlainHttpsAddresses() {
        assertThat(Texts.https("https://shop.example/a?b=1", 100)).isTrue();
        for (var url : new String[] {"http://shop.example", "https://user@shop.example", "https://shop.example/#a", "//shop.example", "https:shop", "javascript:alert(1)"}) assertThat(Texts.https(url, 100)).as(url).isFalse();
    }
}
