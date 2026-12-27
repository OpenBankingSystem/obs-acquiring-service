package ua.obs.acquiring.infrastructure.clients;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class ShopNotifierTest {
    @Test void neverCallsTheBanksOwnNetwork() throws Exception {
        for (var address : new String[] {"127.0.0.1", "10.0.0.5", "172.16.3.4", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "198.18.0.1", "224.0.0.1", "255.255.255.255", "::1", "fd00::1", "fe80::1", "::ffff:10.0.0.1", "64:ff9b::a00:1", "2002:a00:1::"})
            assertThat(HttpShopNotifier.isPublic(InetAddress.getByName(address))).as(address).isFalse();
        for (var address : new String[] {"8.8.8.8", "172.32.0.1", "100.128.0.1", "2a00:1450:4001:80b::200e"}) assertThat(HttpShopNotifier.isPublic(InetAddress.getByName(address))).as(address).isTrue();
        var notifier = new HttpShopNotifier(false, new MockEnvironment(), Clock.systemUTC());
        try { assertThat(notifier.send("https://localhost/hook", new byte[32], "{}")).isFalse(); } finally { notifier.destroy(); }
        assertThatThrownBy(() -> new HttpShopNotifier(true, new MockEnvironment(), Clock.systemUTC())).hasMessageContaining("dev or test");
    }
    @Test void signsTimeAndBody() throws Exception {
        // Computed independently: printf '1700000000.{}' | openssl dgst -sha256 -hmac secret
        assertThat(HttpShopNotifier.signature("secret".getBytes(StandardCharsets.US_ASCII), 1_700_000_000L, "{}")).isEqualTo("b8569b78799ff9e3cbff0fc2d63a33a2b57f3282abd07c37ae5e8e7d79a5f163");
    }
    @Test void aSecretOpensOnlyForItsShop() {
        var box = new AesSecretBox(java.util.Base64.getEncoder().encodeToString(new byte[32])); var shop = UUID.randomUUID(); var secret = "s".getBytes(StandardCharsets.US_ASCII);
        assertThat(box.open(shop, box.seal(shop, secret))).isEqualTo(secret);
        assertThatThrownBy(() -> box.open(UUID.randomUUID(), box.seal(shop, secret))).hasMessage("CALLBACK_SECRET_UNREADABLE");
        assertThatThrownBy(() -> new AesSecretBox("short")).isInstanceOf(IllegalArgumentException.class);
    }
}
