package ua.obs.acquiring.infrastructure.clients;

import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLParameters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import ua.obs.acquiring.application.ShopNotifier;

/**
 * The address comes from a customer, so it may point into the bank's own network. Only public addresses are called and no
 * redirect is followed. The JVM keeps a resolved name for a while, so the checked address is the one that is called.
 */
@Component
class HttpShopNotifier implements ShopNotifier, DisposableBean {
    private static final Logger LOG = LoggerFactory.getLogger(HttpShopNotifier.class);
    private final HttpClient http;
    private final boolean allowPrivate;
    private final Clock clock;

    HttpShopNotifier(@Value("${acquiring.callbacks.allow-private-addresses:false}") boolean allowPrivate, Environment environment, Clock clock) {
        if (allowPrivate && !environment.acceptsProfiles(Profiles.of("dev", "test"))) throw new IllegalArgumentException("Private callback addresses require a dev or test environment");
        this.allowPrivate = allowPrivate; this.clock = clock;
        // Shops are outside the bank and few of them offer the hybrid key exchange that OBS services require of each other.
        var tls = new SSLParameters();
        tls.setProtocols(new String[] {"TLSv1.3"});
        tls.setNamedGroups(new String[] {"X25519MLKEM768", "x25519", "secp256r1"});
        http = HttpClient.newBuilder().sslParameters(tls).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override public boolean send(String url, byte[] secret, String body) {
        try {
            var uri = URI.create(url);
            if (!allowPrivate) for (var address : InetAddress.getAllByName(uri.getHost())) if (!isPublic(address)) { LOG.warn("Shop notification refused: the address is not public"); return false; }
            long time = clock.instant().getEpochSecond();
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json").header("OBS-Signature", "t=" + time + ",v1=" + signature(secret, time, body))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            return status >= 200 && status < 300;
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
        catch (Exception failure) { LOG.info("Shop notification failed: {}", failure.getClass().getSimpleName()); return false; }
    }
    /** HMAC-SHA256 over "time.body"; the time lets the shop refuse an old copy. */
    static String signature(byte[] secret, long time, String body) throws java.security.GeneralSecurityException {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((time + "." + body).getBytes(StandardCharsets.UTF_8)));
    }
    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        var bytes = address.getAddress(); int first = bytes[0] & 0xff, second = bytes[1] & 0xff;
        if (address instanceof Inet4Address) return !(first == 0 || first >= 240 || first == 100 && second >= 64 && second < 128 || first == 192 && second == 0 || first == 198 && (second == 18 || second == 19));
        // Unique local, and the ranges that only wrap an IPv4 address.
        return (first & 0xfe) != 0xfc && !(first == 0) && !(first == 0x20 && second == 0x02) && !(first == 0x00 && second == 0x64);
    }
    @Override public void destroy() { http.close(); }
}
