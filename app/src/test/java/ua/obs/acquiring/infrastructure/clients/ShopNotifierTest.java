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
        for (var address : new String[] {"127.0.0.1", "10.0.0.5", "172.16.3.4", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "198.18.0.1", "224.0.0.1", "255.255.255.255", "::1", "fd00::1", "fe80::1", "::ffff:10.0.0.1", "64:ff9b::a00:1", "2002:a00:1::", "2001:0:a00:1::1"})
            assertThat(HttpShopNotifier.isPublic(InetAddress.getByName(address))).as(address).isFalse();
        for (var address : new String[] {"8.8.8.8", "172.32.0.1", "100.128.0.1", "2a00:1450:4001:80b::200e"}) assertThat(HttpShopNotifier.isPublic(InetAddress.getByName(address))).as(address).isTrue();
        var notifier = new HttpShopNotifier(false, new MockEnvironment(), Clock.systemUTC());
        try { assertThat(notifier.send("https://localhost/hook", new byte[32], "{}")).isFalse(); } finally { notifier.destroy(); }
        assertThatThrownBy(() -> new HttpShopNotifier(true, new MockEnvironment(), Clock.systemUTC())).hasMessageContaining("dev or test");
    }
    @Test void connectsOnlyToTheAddressThatWasChecked() throws Exception {
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        try (var internal = new java.net.ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            internal.setSoTimeout(300);
            // The answer for the name turns private: there is no second lookup in which it could be used.
            var notifier = new HttpShopNotifier(false, new MockEnvironment(), Clock.systemUTC(), host -> {
                asked.incrementAndGet();
                return new InetAddress[] {InetAddress.getByName("8.8.8.8"), InetAddress.getLoopbackAddress()};
            });
            try { assertThat(notifier.send("https://shop.example:" + internal.getLocalPort() + "/hook", new byte[32], "{}")).isFalse(); } finally { notifier.destroy(); }
            assertThat(asked).hasValue(1);
            assertThatThrownBy(internal::accept).isInstanceOf(java.net.SocketTimeoutException.class);
        }
        var resolver = HttpShopNotifier.checked(false, host -> new InetAddress[] {InetAddress.getByName("8.8.8.8")});
        assertThat(resolver.resolve("shop.example", 443)).extracting(address -> address.getAddress().getHostAddress()).containsExactly("8.8.8.8");
    }
    @Test void deliversOverVerifiedTlsAndFollowsNoRedirect(@org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        var store = folder.resolve("shop.p12"); var password = "changeit".toCharArray();
        assertThat(new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "shop", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=shop",
                "-ext", "SAN=dns:shop.example", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", "changeit").redirectErrorStream(true).start().waitFor()).isZero();
        var keys = java.security.KeyStore.getInstance(store.toFile(), password);
        var identity = javax.net.ssl.KeyManagerFactory.getInstance("PKIX"); identity.init(keys, password);
        var trust = java.security.KeyStore.getInstance("PKCS12"); trust.load(null); trust.setCertificateEntry("shop", keys.getCertificate("shop"));
        var trusted = javax.net.ssl.TrustManagerFactory.getInstance("PKIX"); trusted.init(trust);
        var context = javax.net.ssl.SSLContext.getInstance("TLS"); context.init(identity.getKeyManagers(), trusted.getTrustManagers(), null);
        var received = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var server = com.sun.net.httpserver.HttpsServer.create(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(context));
        server.createContext("/", call -> {
            received.add(call.getRequestURI().getPath() + " " + call.getRequestHeaders().getFirst("Content-Type") + " " + call.getRequestHeaders().getFirst("OBS-Signature").startsWith("t=") + " "
                    + new String(call.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (call.getRequestURI().getPath().equals("/moved")) call.getResponseHeaders().add("Location", "/hook");
            call.sendResponseHeaders(call.getRequestURI().getPath().equals("/moved") ? 307 : 204, -1); call.close();
        });
        server.start();
        var environment = new MockEnvironment(); environment.setActiveProfiles("test");
        var before = javax.net.ssl.SSLContext.getDefault();
        var notifier = new HttpShopNotifier(true, environment, Clock.systemUTC(), host -> new InetAddress[] {InetAddress.getLoopbackAddress()});
        try {
            var port = server.getAddress().getPort();
            assertThat(notifier.send("https://shop.example:" + port + "/hook", new byte[32], "{\"назва\":1}")).as("unknown certificate").isFalse();
            javax.net.ssl.SSLContext.setDefault(context);
            assertThat(notifier.send("https://another.example:" + port + "/hook", new byte[32], "{}")).as("certificate of another host").isFalse();
            assertThat(received).isEmpty();
            assertThat(notifier.send("https://shop.example:" + port + "/hook", new byte[32], "{\"назва\":1}")).isTrue();
            assertThat(notifier.send("https://shop.example:" + port + "/moved", new byte[32], "{}")).isFalse();
            assertThat(received).containsExactly("/hook application/json true {\"назва\":1}", "/moved application/json true {}");
        } finally { javax.net.ssl.SSLContext.setDefault(before); notifier.destroy(); server.stop(0); }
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
