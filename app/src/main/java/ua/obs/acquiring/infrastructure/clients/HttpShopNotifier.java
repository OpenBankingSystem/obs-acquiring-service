package ua.obs.acquiring.infrastructure.clients;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HexFormat;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import ua.obs.acquiring.application.ShopNotifier;

/**
 * The address comes from a customer, so it may point into the bank's own network. The name is resolved once, inside the client: the
 * addresses that were checked are the only ones it can connect to, whatever the name resolves to later. No redirect is followed.
 */
@Component
class HttpShopNotifier implements ShopNotifier, DisposableBean {
    /** Looks a host name up. */
    interface Lookup { InetAddress[] resolve(String host) throws UnknownHostException; }
    private static final Logger LOG = LoggerFactory.getLogger(HttpShopNotifier.class);
    /** Whole call, so a shop that answers byte by byte cannot hold a worker. */
    private static final long LIMIT_SECONDS = 15;
    private final CloseableHttpClient http;
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("shop-notifier").factory());
    private final Clock clock;

    @Autowired
    HttpShopNotifier(@Value("${acquiring.callbacks.allow-private-addresses:false}") boolean allowPrivate, Environment environment, Clock clock) {
        this(allowPrivate, environment, clock, InetAddress::getAllByName);
    }
    HttpShopNotifier(boolean allowPrivate, Environment environment, Clock clock, Lookup lookup) {
        if (allowPrivate && !environment.acceptsProfiles(Profiles.of("dev", "test"))) throw new IllegalArgumentException("Private callback addresses require a dev or test environment");
        this.clock = clock;
        var connections = PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(checked(allowPrivate, lookup))
                .setTlsSocketStrategy((socket, host, port, attachment, context) -> secured(socket, host, port))
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(5, TimeUnit.SECONDS).setSocketTimeout(10, TimeUnit.SECONDS).build())
                .setMaxConnTotal(64).setMaxConnPerRoute(8).build();
        // A connection is never kept, so every notification checks the address again.
        http = HttpClients.custom().setConnectionManager(connections).setConnectionReuseStrategy((request, response, context) -> false).disableRedirectHandling().disableAutomaticRetries()
                .disableCookieManagement().disableContentCompression().disableAuthCaching()
                .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(10, TimeUnit.SECONDS).setConnectionRequestTimeout(5, TimeUnit.SECONDS).build()).build();
    }

    static DnsResolver checked(boolean allowPrivate, Lookup lookup) {
        return new DnsResolver() {
            @Override public InetAddress[] resolve(String host) throws UnknownHostException {
                var addresses = lookup.resolve(host);
                // One private address is enough to refuse: the client may try any of them.
                if (!allowPrivate) for (var address : addresses) if (!isPublic(address)) throw new UnknownHostException("The address is not public");
                return addresses;
            }
            @Override public String resolveCanonicalHostname(String host) { return host; }
        };
    }
    /** Shops are outside the bank and few of them offer the hybrid key exchange that OBS services require of each other. */
    private static SSLSocket secured(Socket socket, String host, int port) throws IOException {
        SSLContext context;
        try { context = SSLContext.getDefault(); } catch (java.security.NoSuchAlgorithmException missing) { throw new IOException(missing); }
        var secure = (SSLSocket) context.getSocketFactory().createSocket(socket, host, port, true);
        var tls = secure.getSSLParameters();
        tls.setProtocols(new String[] {"TLSv1.3"});
        tls.setNamedGroups(new String[] {"X25519MLKEM768", "x25519", "secp256r1"});
        tls.setEndpointIdentificationAlgorithm("HTTPS");
        secure.setSSLParameters(tls);
        secure.setSoTimeout(10_000);
        secure.startHandshake();
        return secure;
    }

    @Override public boolean send(String url, byte[] secret, String body) {
        try {
            long time = clock.instant().getEpochSecond();
            var request = new HttpPost(URI.create(url));
            request.setHeader("OBS-Signature", "t=" + time + ",v1=" + signature(secret, time, body));
            // The same bytes that are signed.
            request.setEntity(new ByteArrayEntity(body.getBytes(StandardCharsets.UTF_8), ContentType.create("application/json")));
            var limit = watchdog.schedule(request::abort, LIMIT_SECONDS, TimeUnit.SECONDS);
            // Only the status matters; closing without reading ends the connection.
            try (var response = http.executeOpen(null, request, null)) { return response.getCode() >= 200 && response.getCode() < 300; }
            finally { limit.cancel(false); }
        } catch (Exception failure) { LOG.info("Shop notification failed: {}", failure.getClass().getSimpleName()); return false; }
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
        // Unique local, and the ranges that only wrap an IPv4 address (6to4, Teredo, NAT64).
        return !(first == 0x20 && second == 0x01 && bytes[2] == 0 && bytes[3] == 0) && (first & 0xfe) != 0xfc && !(first == 0) && !(first == 0x20 && second == 0x02) && !(first == 0x00 && second == 0x64);
    }
    @Override public void destroy() throws IOException { watchdog.shutdownNow(); http.close(); }
}
