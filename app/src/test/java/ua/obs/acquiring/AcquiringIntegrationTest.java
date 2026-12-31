package ua.obs.acquiring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.Timestamp;
import com.google.protobuf.util.JsonFormat;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.netty.handler.ssl.ClientAuth;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import ua.obs.acquiring.api.v1.*;
import ua.obs.acquiring.application.OnlinePayments;
import ua.obs.acquiring.application.Refunds;
import ua.obs.acquiring.application.ShopEvents;
import ua.obs.acquiring.application.ShopNotifier;
import ua.obs.acquiring.infrastructure.accountwire.AccountDetails;
import ua.obs.acquiring.infrastructure.accountwire.AccountStatus;
import ua.obs.acquiring.interfaces.kafka.wire.AccountOperationEvent;
import ua.obs.acquiring.interfaces.kafka.wire.PostedDirection;

/** Real PostgreSQL, Kafka, HTTP and mTLS; neighbouring services and the processing are controlled stand-ins. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AcquiringIntegrationTest {
    private static final Instant NOON = Instant.parse("2026-12-23T10:00:00Z");
    private static final String TOPIC = "obs.payment.account-operations.v1", IBAN = "UA213223130000026007233566001";
    private static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine");
    private static final KafkaContainer kafka = new KafkaContainer("apache/kafka-native:3.8.0");
    private static final TlsTestMaterial tls;
    private static final Server neighbours;
    private record Sent(String url, String secret, JsonNode body) { }
    private static final List<Sent> notified = new CopyOnWriteArrayList<>();
    private static volatile boolean shopDown;
    static {
        try {
            tls = new TlsTestMaterial(); postgres.start(); kafka.start();
            var server = NettyServerBuilder.forPort(0).intercept(new StandIns.Identity()).sslContext(GrpcSslContexts.forServer(tls.authorized.certificate().toFile(), tls.authorized.key().toFile())
                    .trustManager(tls.caCertificate.toFile()).clientAuth(ClientAuth.REQUIRE).build());
            StandIns.services().forEach(server::addService);
            neighbours = server.build().start();
        } catch (Exception failure) { throw new ExceptionInInitializerError(failure); }
    }
    @TestConfiguration static class Controlled {
        @Bean @Primary Clock testClock() {
            return new Clock() {
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) { return Clock.fixed(StandIns.now, zone); }
                @Override public Instant instant() { return StandIns.now; }
            };
        }
        @Bean @Primary ShopNotifier testNotifier() {
            return (url, secret, body) -> { if (shopDown) return false; notified.add(new Sent(url, new String(secret, StandardCharsets.US_ASCII), new JsonMapper().readTree(body))); return true; };
        }
    }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl); registry.add("spring.datasource.username", postgres::getUsername); registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("spring.grpc.server.port", () -> 0); registry.add("obs.audit.relay-enabled", () -> false);
        registry.add("acquiring.dispatch.enabled", () -> false); registry.add("acquiring.settings.dispatch-attempts", () -> 3); registry.add("acquiring.settings.notify-attempts", () -> 2);
        registry.add("acquiring.secret-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        registry.add("acquiring.grpc.bank-connectors", () -> "spiffe://obs.test/bank-connector"); registry.add("acquiring.grpc.backoffice", () -> "spiffe://obs.test/backoffice");
        var address = "localhost:" + neighbours.getPort();
        for (var name : List.of("dependencies.auth", "dependencies.access", "dependencies.account", "dependencies.esign", "bank.address")) registry.add("acquiring." + name, () -> address);
        registry.add("spring.ssl.bundle.pem.grpc-server.keystore.certificate", () -> tls.authorized.certificate().toString());
        registry.add("spring.ssl.bundle.pem.grpc-server.keystore.private-key", () -> tls.authorized.key().toString());
        registry.add("spring.ssl.bundle.pem.grpc-server.truststore.certificate", () -> tls.caCertificate.toString());
        for (var group : List.of("dependencies", "bank")) {
            registry.add("acquiring." + group + ".certificate", () -> tls.authorized.certificate().toString()); registry.add("acquiring." + group + ".private-key", () -> tls.authorized.key().toString());
            registry.add("acquiring." + group + ".ca", () -> tls.caCertificate.toString());
        }
        registry.add("acquiring.dependencies.evidence-certificate", () -> tls.reader.certificate().toString()); registry.add("acquiring.dependencies.evidence-private-key", () -> tls.reader.key().toString());
    }
    @Autowired JdbcTemplate sql;
    @Autowired Refunds refunds;
    @Autowired ShopEvents events;
    @Autowired OnlinePayments online;
    @Autowired GrpcServerLifecycle grpc;
    @Value("${local.server.port}") int port;
    private static final HttpClient http = HttpClient.newHttpClient();
    private static final JsonMapper json = new JsonMapper();
    private static final String EMPLOYEE = UUID.randomUUID().toString();
    private final List<ManagedChannel> channels = new ArrayList<>();
    private StandIns.User owner, colleague, stranger;
    private String account;

    @BeforeEach void reset() {
        sql.execute("TRUNCATE acquiring.merchants, acquiring.tasks, acquiring.history, acquiring.signing_evidence, acquiring.request_receipts, acquiring.postings, acquiring.audit_outbox CASCADE");
        StandIns.reset(); StandIns.now = NOON; notified.clear(); shopDown = false;
        var client = StandIns.id();
        owner = user("owner", client); colleague = user("colleague", client); stranger = user("stranger", StandIns.id());
        StandIns.MATRIX.addAll(List.of(owner.id(), colleague.id()));
        account = StandIns.id().toString();
        StandIns.ACCOUNTS.put(account, AccountDetails.newBuilder().setClientId(client.toString()).setCurrencyCode("UAH").setAccountNumber(IBAN).setCompanyName("ТОВ Приклад").setStatus(AccountStatus.ACCOUNT_STATUS_ACTIVE).setBalance(1).build());
    }
    @AfterEach void closeChannels() { channels.forEach(ManagedChannel::shutdownNow); channels.clear(); }
    @AfterAll static void close() { neighbours.shutdownNow(); kafka.stop(); postgres.stop(); http.close(); }

    @Test void connectsAShopWithSignaturesAndTheDecisionOfTheBank() throws Exception {
        var id = ok(send("owner", "POST", "/merchants", key(), site()), 201).path("id").stringValue();
        assertThat(error(post("owner", "/merchants/" + id + "/keys", Map.of("name", "Сайт")))).isEqualTo("409 INVALID_MERCHANT_STATE");
        ok(step("/merchants/" + id + "/ready", 1), 200);
        assertThat(error(step("/merchants/" + id + "/submit", 2))).isEqualTo("409 SIGNATURE_REQUIRED");
        var request = ok(step("/merchants/" + id + "/signing", 2), 200).path("signing").path("requestId").stringValue();
        assertThat(StandIns.SIGNING.get(request).getResourceType()).isEqualTo("ACQUIRING_MERCHANT");
        assertThat(ok(send("colleague", "POST", "/merchants/" + id + "/signing", key(), Map.of("expectedRevision", 2)), 200).path("signing").path("requestId").stringValue()).as("the second signer joins").isEqualTo(request);
        StandIns.SIGNING.get(request).setState("VERIFIED");
        StandIns.ACCOUNTS.computeIfPresent(account, (key, data) -> data.toBuilder().setAccountNumber("UA903052992990004149123456789").build());
        assertThat(error(step("/merchants/" + id + "/submit", 2))).isEqualTo("409 SIGNED_CONDITIONS_CHANGED");
        StandIns.ACCOUNTS.computeIfPresent(account, (key, data) -> data.toBuilder().setAccountNumber(IBAN).build());
        var saved = StandIns.ACCOUNTS.get(account);
        StandIns.ACCOUNTS.put(account, saved.toBuilder().setCompanyName("ТОВ Зміна").build());
        assertThat(error(step("/merchants/" + id + "/submit", 2))).isEqualTo("409 SIGNED_CONDITIONS_CHANGED");
        StandIns.ACCOUNTS.put(account, saved);
        assertThat(ok(step("/merchants/" + id + "/submit", 2), 200).path("state").stringValue()).isEqualTo("SUBMITTED");

        var waiting = review().listMerchants(ListMerchantsRequest.newBuilder().setEmployeeId(EMPLOYEE).setState(MerchantState.MERCHANT_STATE_SUBMITTED).setPageSize(10).build());
        assertThat(waiting.getMerchantsList()).singleElement().satisfies(merchant -> { assertThat(merchant.getSettlementIban()).isEqualTo(IBAN); assertThat(merchant.getSiteUrl()).isEqualTo("https://shop.example"); });
        var approval = DecideMerchantRequest.newBuilder().setEmployeeId(EMPLOYEE).setMerchantId(id).setExpectedRevision(3).setApproval(MerchantApproval.newBuilder().setTariff(Tariff.newBuilder().setRateBasisPoints(150)).setProcessingMerchantId("M-1")).build();
        assertStatus(Status.Code.PERMISSION_DENIED, () -> AcquiringReviewServiceGrpc.newBlockingStub(channel(tls.connector)).decideMerchant(approval));
        var noTariff = approval.toBuilder().setApproval(approval.getApproval().toBuilder().clearTariff()).build();
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> review().decideMerchant(noTariff));
        assertThat(review().decideMerchant(approval).getState()).isEqualTo(MerchantState.MERCHANT_STATE_ACTIVE);
        assertStatus(Status.Code.FAILED_PRECONDITION, () -> review().decideMerchant(approval));

        var same = key();
        var issued = ok(send("owner", "POST", "/merchants/" + id + "/keys", same, Map.of("name", "Сайт")), 201);
        assertThat(issued.path("key").stringValue()).startsWith("obsm_");
        assertThat(ok(send("owner", "POST", "/merchants/" + id + "/keys", same, Map.of("name", "Сайт")), 201).path("key").isMissingNode()).as("the key is shown once").isTrue();
        assertThat(sql.queryForList("SELECT hash || ending FROM acquiring.merchant_keys", String.class)).singleElement().asString().doesNotContain(issued.path("key").stringValue().substring(5, 40));
        assertThat(get("/merchants/" + id + "/history").valueStream().map(row -> row.path("action").stringValue())).containsExactly("MERCHANT_CREATED", "MERCHANT_READY", "MERCHANT_SIGNING_REQUESTED", "MERCHANT_SUBMITTED", "MERCHANT_APPROVED");
        var audit = sql.queryForList("SELECT payload FROM acquiring.audit_outbox", String.class);
        assertThat(audit).anyMatch(event -> event.contains("AUDIT_ACTOR_TYPE_EMPLOYEE") && event.contains(EMPLOYEE)).anyMatch(event -> event.contains("AUDIT_OUTCOME_FAILED")).noneMatch(event -> event.contains(IBAN) || event.contains("shop.example") || event.contains("obsm_"));
    }

    @Test void takesAPaymentAndTellsTheShop() throws Exception {
        var shop = shop("M-1");
        ok(send("owner", "PUT", "/merchants/" + shop.id() + "/callback", key(), Map.of("url", "https://shop.example/obs")), 200);
        var secret = ok(send("owner", "POST", "/merchants/" + shop.id() + "/callback-secret", key(), null), 200).path("secret").stringValue();
        StandIns.processingOutage = true;
        assertThat(error(shop.pay(order("A-1", 10_000)))).isEqualTo("503 PROCESSING_UNAVAILABLE");
        StandIns.processingOutage = false;
        var created = ok(shop.pay(order("A-1", 10_000)), 200); var id = created.path("paymentId").stringValue();
        assertThat(created.path("checkoutUrl").stringValue()).isEqualTo("https://pay.bank.test/" + id);
        assertThat(ok(shop.pay(order("A-1", 10_000)), 200)).isEqualTo(created);
        assertThat(StandIns.CHECKOUTS).as("one payment, the lost call is repeated once").hasSize(2).allMatch(call -> call.getPaymentId().equals(id) && call.getMerchantName().equals("Крамниця") && call.getMerchantCategoryCode().equals("5732") && call.getMerchantUrl().equals("https://shop.example"));
        assertThat(error(shop.pay(order("A-1", 10_001)))).isEqualTo("409 ORDER_ID_USED");

        assertStatus(Status.Code.INVALID_ARGUMENT, () -> processing().reportPayment(paid(id, 1, 10_000).setCard(Card.newBuilder().setMaskedNumber("4444333322221111").setScheme("VISA")).build()));
        assertStatus(Status.Code.FAILED_PRECONDITION, () -> processing().reportPayment(paid(id, 1, 9_999).build()));
        processing().reportPayment(paid(id, 1, 10_000).setState(PaymentState.PAYMENT_STATE_DECLINED).setDeclineCode("INSUFFICIENT_FUNDS").clearCard().build());
        var report = paid(id, 2, 10_000).setThreeDSecure(ThreeDSecure.newBuilder().setVersion("2.2.0").setStatus("Y").setEci("05")).build();
        assertThat(processing().reportPayment(report)).isEqualTo(processing().reportPayment(report));
        assertThat(processing().reportPayment(paid(id, 1, 10_000).setState(PaymentState.PAYMENT_STATE_REVERSED).build()).getVersion()).as("a late report changes nothing").isEqualTo(2);
        assertStatus(Status.Code.FAILED_PRECONDITION, () -> processing().reportPayment(report.toBuilder().setCard(report.getCard().toBuilder().setRrn("999")).build()));
        assertThat(ok(shop.get(id), 200).path("state").stringValue()).isEqualTo("PAID");
        assertThat(get("/payments/" + id).path("card").path("threeDSecure").path("status").stringValue()).isEqualTo("Y");

        while (events.deliverNext()) { }
        assertThat(notified).extracting(sent -> sent.body().path("type").stringValue()).containsExactly("PAYMENT_DECLINED", "PAYMENT_PAID");
        assertThat(notified).allSatisfy(sent -> { assertThat(sent.secret()).isEqualTo(secret); assertThat(sent.url()).isEqualTo("https://shop.example/obs"); assertThat(sent.body().toString()).doesNotContain("444433"); });
        assertThat(sql.queryForObject("SELECT encode(callback_secret, 'escape') FROM acquiring.merchants", String.class)).doesNotContain(secret);

        shopDown = true;
        processing().reportPayment(paid(id, 3, 10_000).setState(PaymentState.PAYMENT_STATE_REVERSED).build());
        assertThat(events.deliverNext()).isTrue(); assertThat(events.deliverNext()).as("waits before the next attempt").isFalse();
        StandIns.now = NOON.plusSeconds(60);
        assertThat(events.deliverNext()).isTrue();
        assertThat(sql.queryForObject("SELECT count(*) FROM acquiring.tasks WHERE state = 'DEAD'", Integer.class)).isEqualTo(1);
    }

    @Test void refusesForeignKeysCardNumbersAndClosedShops() throws Exception {
        var shop = shop("M-1"); var other = shop("M-2"); var payment = ok(shop.pay(order("A-1", 100)), 200).path("paymentId").stringValue();
        assertThat(error(other.get(payment))).isEqualTo("404 PAYMENT_NOT_FOUND");
        assertThat(error(new Shop("x", "obsm_" + "a".repeat(43)).pay(order("A-1", 100)))).isEqualTo("401 INVALID_MERCHANT_KEY");
        assertThat(error(new Shop("x", "owner").pay(order("A-1", 100)))).as("a user token is not a shop key").isEqualTo("401 INVALID_MERCHANT_KEY");
        assertThat(error(send(shop.secret(), "GET", "/merchants", null, null))).as("a shop key opens nothing else").isEqualTo("401 INVALID_ACCESS_TOKEN");
        var card = order("A-2", 100); card.put("description", "Картка 4444 3333 2222 1111");
        assertThat(error(shop.pay(card))).isEqualTo("400 CARD_NUMBER_NOT_ALLOWED");
        var insecure = order("A-2", 100); insecure.put("returnUrl", "http://shop.example");
        assertThat(error(shop.pay(insecure))).isEqualTo("400 INVALID_RETURN_URL");
        assertThat(error(send("stranger", "GET", "/payments/" + payment, null, null))).isEqualTo("404 PAYMENT_NOT_FOUND");
        StandIns.DENIED.add(colleague.id() + ":ACQUIRING_MANAGE");
        assertThat(error(send("colleague", "POST", "/merchants/" + shop.id() + "/keys", key(), Map.of("name", "X")))).isEqualTo("403 ACCESS_DENIED");

        var beforeSuspension = online.authenticate(shop.secret());
        long revision = get("/merchants/" + shop.id()).path("revision").longValue();
        review().changeMerchantState(ChangeMerchantStateRequest.newBuilder().setEmployeeId(EMPLOYEE).setMerchantId(shop.id()).setExpectedRevision(revision).setState(MerchantState.MERCHANT_STATE_SUSPENDED).setReasonCode("SUSPICIOUS_SALES").build());
        assertThat(error(shop.pay(order("A-3", 100)))).isEqualTo("403 MERCHANT_NOT_ACTIVE");
        assertThatThrownBy(() -> online.create(beforeSuspension,
                new ua.obs.acquiring.domain.PaymentOrder("A-4", 100L, "UAH", "Оплата", "https://shop.example/thanks", null, null, false, null)))
                .isInstanceOf(ua.obs.acquiring.domain.AcquiringProblem.class);
        assertThat(StandIns.CHECKOUTS).hasSize(1);
        processing().reportPayment(paid(payment, 1, 100).build());
        assertThat(ok(shop.get(payment), 200).path("state").stringValue()).as("money already taken is still reported").isEqualTo("PAID");
        var keyId = get("/merchants/" + shop.id() + "/keys").get(0).path("id").stringValue();
        assertThat(send("owner", "DELETE", "/merchants/" + shop.id() + "/keys/" + keyId, key(), null).statusCode()).isEqualTo(204);
        assertThat(error(shop.get(payment))).isEqualTo("401 INVALID_MERCHANT_KEY");
    }

    @Test void aShopKeepsCardsOfItsCustomersAndChargesThemLater() throws Exception {
        var shop = shop("M-1"); var first = order("A-1", 100); first.put("customerId", "client-7"); first.put("recurring", true);
        ok(shop.pay(first), 200);
        assertThat(StandIns.CHECKOUTS.getLast().getCustomerId()).isEqualTo("client-7"); assertThat(StandIns.CHECKOUTS.getLast().getRecurring()).isTrue();
        var cards = ok(shop.cards("GET", "/client-7/cards"), 200);
        assertThat(cards.get(0).path("chargeable").booleanValue()).isTrue(); var card = cards.get(0).path("id").stringValue();

        var later = order("A-2", 100); later.put("customerId", "client-7"); later.put("savedCardId", card);
        StandIns.cardsRefusal = Status.UNAVAILABLE; assertThat(error(shop.pay(later))).isEqualTo("503 PROCESSING_UNAVAILABLE"); StandIns.cardsRefusal = null;
        var charged = ok(shop.pay(later), 200); var id = charged.path("paymentId").stringValue();
        assertThat(charged.path("checkoutUrl").isMissingNode()).isTrue(); assertThat(ok(shop.pay(later), 200)).isEqualTo(charged);
        assertThat(StandIns.CHARGES).as("the lost call is repeated once with the same payment").hasSize(2).allMatch(call -> call.getPayment().getPaymentId().equals(id) && call.getCardId().equals(card));
        processing().reportPayment(paid(id, 1, 100).build());
        assertThat(ok(shop.get(id), 200).path("state").stringValue()).isEqualTo("PAID");

        StandIns.cardsRefusal = Status.FAILED_PRECONDITION; later.put("orderId", "A-3"); assertThat(error(shop.pay(later))).isEqualTo("422 CARD_NOT_CHARGEABLE");
        StandIns.cardsRefusal = Status.UNIMPLEMENTED; assertThat(error(shop.cards("GET", "/client-7/cards"))).isEqualTo("422 SAVED_CARDS_NOT_SUPPORTED"); StandIns.cardsRefusal = null;
        later.put("orderId", "A-4"); later.remove("customerId"); assertThat(error(shop.pay(later))).isEqualTo("400 INVALID_CUSTOMER_ID");
        later.put("customerId", "4444333322221111"); assertThat(error(shop.pay(later))).isEqualTo("400 CARD_NUMBER_NOT_ALLOWED");
        assertThat(shop.cards("DELETE", "/client-7/cards/" + card).statusCode()).isEqualTo(204);
        assertThat(error(new Shop("x", "owner").cards("GET", "/client-7/cards"))).isEqualTo("401 INVALID_MERCHANT_KEY");
    }

    @Test void aLostCheckoutReplyCanBeRecoveredAfterDeclineAndTheReportReplaysAfterLocalExpiry() throws Exception {
        var shop = shop("M-1");
        StandIns.processingOutage = true;
        assertThat(error(shop.pay(order("A-1", 100)))).isEqualTo("503 PROCESSING_UNAVAILABLE");
        var id = StandIns.CHECKOUTS.getFirst().getPaymentId();
        var decline = paid(id, 1, 100).setState(PaymentState.PAYMENT_STATE_DECLINED).setDeclineCode("DECLINED").clearCard().build();
        var result = processing().reportPayment(decline);
        StandIns.processingOutage = false;
        assertThat(ok(shop.pay(order("A-1", 100)), 200).path("checkoutUrl").stringValue()).isEqualTo("https://pay.bank.test/" + id);
        assertThat(StandIns.CHECKOUTS).hasSize(2).allMatch(call -> call.getPaymentId().equals(id));
        StandIns.now = NOON.plusSeconds(71 * 60);
        assertThat(online.expire()).isOne();
        assertThat(processing().reportPayment(decline)).isEqualTo(result);
        assertThat(ok(shop.get(id), 200).path("state").stringValue()).isEqualTo("EXPIRED");
        assertStatus(Status.Code.FAILED_PRECONDITION, () -> processing().reportPayment(decline.toBuilder().setOccurredAt(time(NOON.plusSeconds(1))).build()));
        processing().reportPayment(paid(id, 2, 100).build());
        assertThat(ok(shop.get(id), 200).path("state").stringValue()).isEqualTo("PAID");
    }

    @Test void aPaymentReportedAfterItsExpiryIsStillPaid() throws Exception {
        var shop = shop("M-1"); var id = ok(shop.pay(order("A-1", 100)), 200).path("paymentId").stringValue();
        StandIns.now = NOON.plusSeconds(65 * 60); assertThat(online.expire()).as("3-D Secure may still be running").isZero();
        StandIns.now = NOON.plusSeconds(71 * 60); assertThat(online.expire()).isEqualTo(1);
        assertThat(ok(shop.get(id), 200).path("checkoutUrl").isMissingNode()).isTrue();
        processing().reportPayment(paid(id, 1, 100).build());
        assertThat(ok(shop.get(id), 200).path("state").stringValue()).isEqualTo("PAID");
    }

    @Test void refundsNeverExceedThePaymentAndNeverRunTwice() throws Exception {
        var shop = shop("M-1"); var payment = sale(shop, "A-1", 10_000);
        var first = refund(payment, 6_000);
        assertThat(error(post("owner", "/payments/" + payment + "/refunds", Map.of("amountMinor", 5_000, "reason", "Повернення")))).isEqualTo("422 REFUND_EXCEEDS_PAYMENT");
        ok(step("/refunds/" + first + "/cancel", 1), 200);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<Integer> call = () -> post("owner", "/payments/" + payment + "/refunds", Map.of("amountMinor", 6_000, "reason", "Повернення")).statusCode();
            var codes = workers.invokeAll(List.of(call, call, call)).stream().map(Future::resultNow).sorted().toList();
            assertThat(codes).as("concurrent refunds").containsExactly(201, 422, 422);
        }
        var id = get("/refunds?state=READY").path("refunds").get(0).path("id").stringValue();
        assertThat(error(step("/refunds/" + id + "/submit", 1))).isEqualTo("409 SIGNATURE_REQUIRED");
        var request = ok(step("/refunds/" + id + "/signing", 1), 200).path("signing").path("requestId").stringValue();
        var content = json.readTree(Base64.getDecoder().decode(json.readTree(Base64.getDecoder().decode(StandIns.SIGNING.get(request).getContentBase64())).path("payloadBase64").stringValue()));
        assertThat(content.path("refundMinor").longValue()).isEqualTo(6_000); assertThat(content.path("orderId").stringValue()).isEqualTo("A-1");
        StandIns.SIGNING.get(request).setState("VERIFIED");
        for (java.util.function.UnaryOperator<ua.obs.acquiring.infrastructure.esignwire.AuthorizationEvidence.Builder> forgery : List.<java.util.function.UnaryOperator<ua.obs.acquiring.infrastructure.esignwire.AuthorizationEvidence.Builder>>of(
                evidence -> evidence.setResourceType("ACQUIRING_MERCHANT"), evidence -> evidence.clearSignatures(), evidence -> evidence.setSignatures(1, evidence.getSignatures(0)))) {
            StandIns.tamper = forgery::apply;
            assertThat(error(step("/refunds/" + id + "/submit", 1))).isEqualTo("409 INVALID_SIGNING_EVIDENCE");
        }
        StandIns.tamper = evidence -> evidence;
        assertThat(ok(step("/refunds/" + id + "/submit", 1), 200).path("state").stringValue()).isEqualTo("QUEUED");

        StandIns.refundAnswer = call -> null;
        for (int i = 0; i < 3; i++) { assertThat(refunds.dispatchNext()).isTrue(); StandIns.now = StandIns.now.plusSeconds(3600); }
        assertThat(get("/refunds/" + id).path("state").stringValue()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(refunds.dispatchNext()).as("the bank proves that it never took the refund").isTrue();
        var failed = get("/refunds/" + id);
        assertThat(failed.path("failureCode").stringValue()).isEqualTo("DISPATCH_ATTEMPTS_EXHAUSTED"); assertThat(failed.path("retryable").booleanValue()).isTrue();
        assertThat(error(post("owner", "/payments/" + payment + "/refunds", Map.of("amountMinor", 5_000, "reason", "Ще")))).as("the money may have left").isEqualTo("422 REFUND_EXCEEDS_PAYMENT");
        var done = ReportRefundRequest.newBuilder().setProcessingRefundId("RF-" + id).setRefundId(id).setProcessingPaymentId("PP-" + payment).setAmountMinor(6_000).setCurrency("UAH").setOccurredAt(time(NOON)).build();
        assertStatus(Status.Code.ABORTED, () -> processing().reportRefund(done));
        StandIns.refundAnswer = call -> SubmitRefundResponse.newBuilder().setAccepted(true).setProcessingRefundId("RF-" + call.getRefundId()).build();
        ok(step("/refunds/" + id + "/retry", failed.path("revision").longValue()), 200);
        assertThat(refunds.dispatchNext()).isTrue(); assertThat(refunds.dispatchNext()).isFalse();
        assertThat(StandIns.LOOKUPS).as("asked before every repeat").hasSize(4).allMatch(call -> call.getContentHash().equals(StandIns.REFUNDS.getFirst().getContentHash()));
        assertThat(StandIns.REFUNDS).hasSize(4).allMatch(call -> call.getRefundId().equals(id) && call.getSignedBody().equals(StandIns.REFUNDS.getFirst().getSignedBody()) && call.getSignaturesCount() == 2);
        processing().reportRefund(done); processing().reportRefund(done);
        assertThat(get("/payments/" + payment).path("refundedMinor").longValue()).as("a repeated report returns the money once").isEqualTo(6_000);
        assertThat(get("/refunds/" + id).path("state").stringValue()).isEqualTo("EXECUTED");

        // The bank gives the rest back itself.
        processing().reportRefund(done.toBuilder().clearRefundId().setProcessingRefundId("BANK-1").setAmountMinor(4_000).build());
        assertThat(get("/payments/" + payment).path("refundedMinor").longValue()).isEqualTo(10_000);
        assertThat(error(post("owner", "/payments/" + payment + "/refunds", Map.of("amountMinor", 1, "reason", "Ще")))).isEqualTo("422 REFUND_EXCEEDS_PAYMENT");
        assertStatus(Status.Code.ABORTED, () -> processing().reportRefund(done.toBuilder().clearRefundId().setProcessingRefundId("BANK-2").setProcessingPaymentId("PP-unknown").build()));
    }

    @Test void aReversedPaymentIsNotReturnedAgain() throws Exception {
        var shop = shop("M-1"); var payment = sale(shop, "A-1", 500); var id = refund(payment, 500);
        StandIns.SIGNING.get(ok(step("/refunds/" + id + "/signing", 1), 200).path("signing").path("requestId").stringValue()).setState("VERIFIED");
        processing().reportPayment(paid(payment, 2, 500).setState(PaymentState.PAYMENT_STATE_REVERSED).build());
        assertThat(error(step("/refunds/" + id + "/submit", 1))).isEqualTo("409 PAYMENT_NOT_REFUNDABLE");
        assertThat(refunds.dispatchNext()).isFalse();
    }

    @Test void aReversalOrAnExternalRefundAfterQueueingStopsDispatch() throws Exception {
        var shop = shop("M-1");
        var first = sale(shop, "A-1", 500);
        var firstRefund = queuedRefund(first, 500);
        processing().reportPayment(paid(first, 2, 500).setState(PaymentState.PAYMENT_STATE_REVERSED).build());
        assertThat(refunds.dispatchNext()).isTrue();
        assertThat(get("/refunds/" + firstRefund).path("failureCode").stringValue()).isEqualTo("PAYMENT_NOT_REFUNDABLE");

        var second = sale(shop, "A-2", 500);
        var secondRefund = queuedRefund(second, 400);
        processing().reportRefund(bankRefund(second, "B-1", 200));
        assertThat(refunds.dispatchNext()).isTrue();
        var failed = get("/refunds/" + secondRefund);
        assertThat(failed.path("failureCode").stringValue()).isEqualTo("REFUND_EXCEEDS_PAYMENT");
        assertThat(failed.path("retryable").booleanValue()).isFalse();
        assertThat(StandIns.REFUNDS).isEmpty();
        assertThat(refunds.dispatchNext()).isFalse();
        refund(second, 300);
    }

    @Test void anUnknownRefundOutcomeKeepsItsReservationAfterAnExternalRefund() throws Exception {
        var shop = shop("M-1"); var payment = sale(shop, "A-1", 500);
        var id = queuedRefund(payment, 400);
        StandIns.refundAnswer = call -> SubmitRefundResponse.newBuilder().setAccepted(true).setProcessingRefundId("RF-1").setCode("DECLINED").build();
        assertThat(refunds.dispatchNext()).isTrue();
        assertThat(get("/refunds/" + id).path("state").stringValue()).isEqualTo("QUEUED");
        processing().reportRefund(bankRefund(payment, "B-1", 200));
        var answers = List.<java.util.function.Function<LookupRefundRequest, LookupRefundResponse>>of(call -> null,
                call -> StandIns.found(call, RefundLookupStatus.REFUND_LOOKUP_STATUS_NOT_ACCEPTED).setContentHash("0".repeat(64)).build(),
                call -> StandIns.found(call, RefundLookupStatus.REFUND_LOOKUP_STATUS_ACCEPTED).build());
        for (var answer : answers) {
            StandIns.lookupAnswer = answer; StandIns.now = StandIns.now.plusSeconds(3600);
            assertThat(refunds.dispatchNext()).isTrue();
        }
        assertThat(StandIns.REFUNDS).as("sent once whatever the unclear answers").hasSize(1);
        var unknown = get("/refunds/" + id);
        assertThat(unknown.path("state").stringValue()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(unknown.path("retryable").booleanValue()).isTrue();
        assertThat(error(post("owner", "/payments/" + payment + "/refunds", Map.of("amountMinor", 1, "reason", "Перевірка")))).isEqualTo("422 REFUND_EXCEEDS_PAYMENT");
        // The company may only hurry the question. Proof that the money never left ends the refund and frees the amount.
        ok(step("/refunds/" + id + "/retry", unknown.path("revision").longValue()), 200);
        StandIns.lookupAnswer = call -> StandIns.found(call, RefundLookupStatus.REFUND_LOOKUP_STATUS_NOT_ACCEPTED).build();
        assertThat(refunds.dispatchNext()).isTrue(); assertThat(refunds.dispatchNext()).as("the earlier task is closed").isFalse();
        assertThat(get("/refunds/" + id).path("failureCode").stringValue()).isEqualTo("REFUND_EXCEEDS_PAYMENT");
        assertThat(StandIns.REFUNDS).hasSize(1);
        refund(payment, 300);
    }

    @Test void aRefundTheBankNeverTookCanBeGivenUp() throws Exception {
        var shop = shop("M-1"); var payment = sale(shop, "A-1", 500); StandIns.refundAnswer = call -> null;
        var id = queuedRefund(payment, 400);
        for (int i = 0; i < 3; i++) { assertThat(refunds.dispatchNext()).isTrue(); StandIns.now = StandIns.now.plusSeconds(3600); }
        var unknown = get("/refunds/" + id);
        assertThat(error(step("/refunds/" + id + "/cancel", unknown.path("revision").longValue()))).as("the money may have left").isEqualTo("409 INVALID_REFUND_STATE");
        assertThat(refunds.dispatchNext()).isTrue();
        ok(step("/refunds/" + id + "/cancel", get("/refunds/" + id).path("revision").longValue()), 200);
        assertThat(get("/refunds/" + id).path("state").stringValue()).isEqualTo("CANCELLED");
        refund(payment, 500);
    }

    @Test void aLostRefundAcceptanceIsFoundOrReportedButNeverSentAgain() throws Exception {
        var shop = shop("M-1"); StandIns.refundAnswer = call -> null;
        var first = queuedRefund(sale(shop, "A-1", 500), 500);
        assertThat(refunds.dispatchNext()).isTrue(); StandIns.now = StandIns.now.plusSeconds(60);
        StandIns.lookupAnswer = call -> StandIns.found(call, RefundLookupStatus.REFUND_LOOKUP_STATUS_ACCEPTED).setProcessingRefundId("RF-1").build();
        assertThat(refunds.dispatchNext()).isTrue();
        assertThat(get("/refunds/" + first).path("state").stringValue()).isEqualTo("IN_BANK");

        var payment = sale(shop, "A-2", 500); var second = queuedRefund(payment, 500);
        assertThat(refunds.dispatchNext()).isTrue();
        var hash = StandIns.REFUNDS.getLast().getContentHash();
        var report = bankRefund(payment, "RF-2", 500).toBuilder().setRefundId(second);
        assertStatus(Status.Code.ABORTED, () -> processing().reportRefund(report.build()));
        assertStatus(Status.Code.FAILED_PRECONDITION, () -> processing().reportRefund(report.clone().setContentHash("0".repeat(64)).build()));
        processing().reportRefund(report.clone().setContentHash(hash).build()); processing().reportRefund(report.clone().setContentHash(hash).build());
        assertThat(get("/refunds/" + second).path("state").stringValue()).isEqualTo("EXECUTED");
        assertThat(get("/payments/" + payment).path("refundedMinor").longValue()).isEqualTo(500);
        StandIns.now = StandIns.now.plusSeconds(3600);
        assertThat(refunds.dispatchNext()).isFalse();

        var third = queuedRefund(sale(shop, "A-3", 500), 500);
        assertThat(refunds.dispatchNext()).isTrue(); StandIns.now = StandIns.now.plusSeconds(60);
        StandIns.lookupAnswer = call -> StandIns.found(call, RefundLookupStatus.REFUND_LOOKUP_STATUS_REJECTED).setCode("CARD_CLOSED").build();
        assertThat(refunds.dispatchNext()).isTrue();
        assertThat(get("/refunds/" + third).path("failureCode").stringValue()).isEqualTo("CARD_CLOSED");
        assertThat(StandIns.REFUNDS).hasSize(3);
    }

    @Test void upgradeAsksTheBankAboutRefundsGivenUpEarlier() {
        sql.execute("DROP DATABASE IF EXISTS upgrade"); sql.execute("CREATE DATABASE upgrade");
        String url = postgres.getJdbcUrl().replace("/" + postgres.getDatabaseName(), "/upgrade");
        var flyway = org.flywaydb.core.Flyway.configure().dataSource(url, postgres.getUsername(), postgres.getPassword()).schemas("acquiring").defaultSchema("acquiring");
        flyway.target("2").load().migrate();
        var old = new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword()));
        // Only the refund matters here, not its shop and payment.
        old.execute("ALTER TABLE acquiring.refunds DROP CONSTRAINT refunds_payment_id_fkey");
        var ids = new java.util.ArrayList<UUID>();
        for (var code : List.of("DISPATCH_ATTEMPTS_EXHAUSTED", "CARD_CLOSED")) {
            var id = old.queryForObject("INSERT INTO acquiring.refunds (payment_id, client_id, amount_minor, currency, state, revision, failure_code, created_at, updated_at) VALUES (?, ?, 1, 'UAH', 'FAILED', 9, ?, now(), now()) RETURNING refund_id",
                    UUID.class, StandIns.id(), StandIns.id(), code);
            old.update("INSERT INTO acquiring.tasks (kind, subject_id, state, available_at) VALUES ('REFUND', ?, 'DONE', now())", id);
            old.update("INSERT INTO acquiring.history (subject_id, revision, state, action, actor, occurred_at) VALUES (?, 5, 'SENDING', 'REFUND_DISPATCH_STARTED', 'job', now())", id);
            ids.add(id);
        }
        flyway.target("latest").load().migrate();
        assertThat(old.queryForList("SELECT state FROM acquiring.refunds ORDER BY refund_id", String.class)).containsExactly("OUTCOME_UNKNOWN", "FAILED");
        assertThat(old.queryForList("SELECT subject_id FROM acquiring.tasks WHERE state = 'PENDING' AND submitted", UUID.class)).containsExactly(ids.getFirst());
    }

    @Test void aSettlementBelongsToOneMerchantEvenWithTheSameClientAndAccount() throws Exception {
        var first = shop("M-1"); shop("M-2");
        var payment = sale(first, "A-1", 500);
        processing().reportRefund(bankRefund(payment, "BANK-1", 50));
        var detail = SettlementItem.newBuilder().setType(SettlementItemType.SETTLEMENT_ITEM_TYPE_REFUND).setReference("BANK-1").setAmountMinor(50);
        var report = ReportSettlementRequest.newBuilder().setSettlementId("S-1").setProcessingMerchantId("M-2").setVersion(1)
                .setSettlementDate("2026-12-23").setCurrency("UAH").setReturnedMinor(50).setNetMinor(-50).addItems(detail).build();
        processing().reportSettlement(report);
        var url = "/settlements/" + settlements().get(0).path("id").stringValue();
        var details = get(url);
        assertThat(details.path("unknownItems").intValue()).isOne();
        assertThat(details.path("items").get(0).path("unknown").booleanValue()).isTrue();
        assertThat(error(send("owner", "GET", url + "?afterItem=-1", null, null))).isEqualTo("400 INVALID_PAGE");
        assertStatus(Status.Code.FAILED_PRECONDITION, () -> processing().reportSettlement(report.toBuilder().setVersion(2).setProcessingMerchantId("M-1").build()));
        assertThat(get(url).path("settlement").path("version").longValue()).isOne();
        processing().reportSettlement(report.toBuilder().setSettlementId("S-2").setProcessingMerchantId("M-1").build());
        assertThat(get("/settlements/" + settlements().get(0).path("id").stringValue()).path("unknownItems").intValue()).isZero();
        assertStatus(Status.Code.FAILED_PRECONDITION, () -> processing().reportPayment(paid(payment, 2, 500).clearPaymentId().setProcessingPaymentId("POS-1")
                .setChannel(Channel.CHANNEL_POS).setTerminalId("T-1").build()));
    }

    private String queuedRefund(String payment, long amount) throws Exception {
        var id = refund(payment, amount);
        StandIns.SIGNING.get(ok(step("/refunds/" + id + "/signing", 1), 200).path("signing").path("requestId").stringValue()).setState("VERIFIED");
        ok(step("/refunds/" + id + "/submit", 1), 200);
        return id;
    }
    private static ReportRefundRequest bankRefund(String payment, String processingId, long amount) {
        return ReportRefundRequest.newBuilder().setProcessingRefundId(processingId).setProcessingPaymentId("PP-" + payment).setAmountMinor(amount)
                .setCurrency("UAH").setOccurredAt(time(NOON)).build();
    }

    @Test void settlementsAreComparedWithSalesAndWithTheAccount() throws Exception {
        var shop = shop("M-1"); var one = sale(shop, "A-1", 10_000); sale(shop, "A-2", 5_000);
        var report = ReportSettlementRequest.newBuilder().setSettlementId("S-1").setProcessingMerchantId("M-1").setVersion(1).setSettlementDate("2026-12-23").setCurrency("UAH").setGrossMinor(15_000).setReturnedMinor(0).setFeeMinor(225)
                .setNetMinor(14_775).setPostingReference("OP-1").addItems(item("PP-" + one, 10_000, 150)).addItems(item("PP-gone", 5_000, 75)).build();
        processing().reportSettlement(report); assertThat(processing().reportSettlement(report).getVersion()).isEqualTo(1);
        assertStatus(Status.Code.FAILED_PRECONDITION, () -> processing().reportSettlement(report.toBuilder().setFeeMinor(1).build()));
        var listed = settlements().get(0);
        assertThat(listed.path("credit").stringValue()).isEqualTo("EXPECTED"); assertThat(listed.path("discrepancies").isEmpty()).isTrue();
        var details = get("/settlements/" + listed.path("id").stringValue() + "?size=1");
        assertThat(details.path("unknownItems").intValue()).isEqualTo(1); assertThat(details.path("items").get(0).path("subjectId").stringValue()).isEqualTo(one); assertThat(details.path("nextItem").intValue()).isEqualTo(1);
        StandIns.now = NOON.plusSeconds(3 * 86_400);
        assertThat(settlements().get(0).path("credit").stringValue()).isEqualTo("OVERDUE");

        try (var producer = new KafkaProducer<String, byte[]>(Map.of("bootstrap.servers", kafka.getBootstrapServers()), new StringSerializer(), new ByteArraySerializer())) {
            producer.send(new ProducerRecord<>(TOPIC, account, "{broken".getBytes(StandardCharsets.UTF_8))).get();
            producer.send(new ProducerRecord<>(TOPIC, account, posting(StandIns.id().toString(), "OTHER", 5))).get();
            producer.send(new ProducerRecord<>(TOPIC, account, posting(account, "OP-1", 14_775))).get();
        }
        await().atMost(Duration.ofSeconds(40)).until(() -> sql.queryForObject("SELECT count(*) FROM acquiring.postings", Integer.class) == 1);
        assertThat(settlements().get(0).path("credit").stringValue()).isEqualTo("CREDITED");
        // The bank corrects itself: now nothing adds up, and that is shown.
        processing().reportSettlement(report.toBuilder().setVersion(2).setNetMinor(14_000).setFeeMinor(300).build());
        var wrong = settlements().get(0);
        assertThat(wrong.path("credit").stringValue()).isEqualTo("MISMATCH"); assertThat(wrong.path("discrepancies").toString()).contains("NET_AMOUNT", "FEE_AMOUNT").doesNotContain("GROSS");
        assertThat(processing().reportSettlement(report).getVersion()).isEqualTo(2);
    }

    @Test void terminalsReportSalesOfPhysicalShops() throws Exception {
        var terms = new HashMap<>(site()); terms.remove("siteUrl"); terms.put("channel", "POS"); terms.put("address", "Київ, Хрещатик 1"); terms.put("name", "=Кава");
        var shop = connect(terms, "P-1");
        var terminal = ReportTerminalRequest.newBuilder().setTerminalId("T1").setProcessingMerchantId("P-1").setVersion(2).setState(TerminalState.TERMINAL_STATE_ACTIVE).setModel("Lane 3000").setAddress("Каса 1").build();
        processing().reportTerminal(terminal); processing().reportTerminal(terminal.toBuilder().setVersion(1).setState(TerminalState.TERMINAL_STATE_BLOCKED).build());
        assertThat(get("/terminals").get(0).path("state").stringValue()).isEqualTo("ACTIVE");
        var sale = ReportPaymentRequest.newBuilder().setProcessingPaymentId("POS-1").setProcessingMerchantId("P-1").setChannel(Channel.CHANNEL_POS).setVersion(1).setState(PaymentState.PAYMENT_STATE_PAID).setAmountMinor(4_550).setCurrency("UAH")
                .setCard(card()).setTerminalId("T1").setOccurredAt(time(NOON)).build();
        assertThat(processing().reportPayment(sale)).isEqualTo(processing().reportPayment(sale));
        assertThat(error(send("owner", "POST", "/merchants/" + shop + "/callback-secret", key(), null))).isEqualTo("409 ONLINE_MERCHANT_REQUIRED");
        assertThat(get("/payments/summary?" + DAY).get(0).path("paidMinor").longValue()).isEqualTo(4_550);
        var csv = send("owner", "GET", "/payments.csv?" + DAY, null, null);
        assertThat(csv.statusCode()).isEqualTo(200); assertThat(csv.body()).startsWith("\uFEFFpaymentId").contains(";45,50;0,00;UAH;444433******1111;VISA;").endsWith("\r\n");
        assertThat(error(send("owner", "GET", "/payments.csv?from=2026-01-01&to=2026-12-23", null, null))).isEqualTo("400 INVALID_PERIOD");
        assertThat(get("/payments?" + DAY + "&state=DECLINED").path("payments").isEmpty()).isTrue();
        assertThat(events.deliverNext()).as("terminal sales are not sent to a site").isFalse();
    }

    private static final String DAY = "from=2026-12-23&to=2026-12-23";
    private record Shop(String id, String secret) {
        HttpResponse<String> pay(Object order) throws Exception { return call("POST", "", order); }
        HttpResponse<String> get(String payment) throws Exception { return call("GET", "/" + payment, null); }
        HttpResponse<String> cards(String method, String path) throws Exception { return raw(currentPort, "/api/merchant/v1/customers" + path, secret, method, null, null); }
        private HttpResponse<String> call(String method, String path, Object body) throws Exception { return raw(currentPort, "/api/merchant/v1/payments" + path, secret, method, null, body); }
    }
    private static int currentPort;
    private Shop shop(String processingId) throws Exception {
        var id = connect(site(), processingId); currentPort = port;
        return new Shop(id, ok(post("owner", "/merchants/" + id + "/keys", Map.of("name", "Сайт")), 201).path("key").stringValue());
    }
    private String connect(Map<String, Object> terms, String processingId) throws Exception {
        currentPort = port;
        var id = ok(send("owner", "POST", "/merchants", key(), terms), 201).path("id").stringValue();
        ok(step("/merchants/" + id + "/ready", 1), 200);
        StandIns.SIGNING.get(ok(step("/merchants/" + id + "/signing", 2), 200).path("signing").path("requestId").stringValue()).setState("VERIFIED");
        ok(step("/merchants/" + id + "/submit", 2), 200);
        review().decideMerchant(DecideMerchantRequest.newBuilder().setEmployeeId(EMPLOYEE).setMerchantId(id).setExpectedRevision(3).setApproval(MerchantApproval.newBuilder().setTariff(Tariff.newBuilder().setRateBasisPoints(150)).setProcessingMerchantId(processingId)).build());
        return id;
    }
    private String sale(Shop shop, String order, long amount) throws Exception {
        var id = ok(shop.pay(order(order, amount)), 200).path("paymentId").stringValue();
        processing().reportPayment(paid(id, 1, amount).build());
        return id;
    }
    private String refund(String payment, long amount) throws Exception { return ok(post("owner", "/payments/" + payment + "/refunds", Map.of("amountMinor", amount, "reason", "Повернення товару")), 201).path("id").stringValue(); }
    private JsonNode settlements() throws Exception { return get("/settlements?from=2026-12-01&to=2026-12-31"); }
    private Map<String, Object> site() { return Map.of("channel", "ONLINE", "name", "Крамниця", "mcc", "5732", "siteUrl", "https://shop.example", "settlementAccountId", account); }
    private static Map<String, Object> order(String id, long amount) { return new HashMap<>(Map.of("orderId", id, "amountMinor", amount, "currency", "UAH", "description", "Замовлення " + id, "returnUrl", "https://shop.example/thanks")); }
    private static Card.Builder card() { return Card.newBuilder().setMaskedNumber("444433******1111").setScheme("VISA").setAuthorizationCode("A1B2C3").setRrn("123456789012"); }
    private ReportPaymentRequest.Builder paid(String payment, long version, long amount) {
        var merchant = sql.queryForObject("SELECT m.processing_merchant_id FROM acquiring.payments p JOIN acquiring.merchants m USING (merchant_id) WHERE payment_id = ?::uuid", String.class, payment);
        return ReportPaymentRequest.newBuilder().setProcessingPaymentId("PP-" + payment).setPaymentId(payment).setProcessingMerchantId(merchant).setChannel(Channel.CHANNEL_ONLINE).setVersion(version).setState(PaymentState.PAYMENT_STATE_PAID)
                .setAmountMinor(amount).setCurrency("UAH").setCard(card()).setOccurredAt(time(NOON));
    }
    private static SettlementItem item(String reference, long amount, long fee) { return SettlementItem.newBuilder().setType(SettlementItemType.SETTLEMENT_ITEM_TYPE_SALE).setReference(reference).setAmountMinor(amount).setFeeMinor(fee).build(); }
    private byte[] posting(String accountId, String operation, long amount) throws Exception {
        return JsonFormat.printer().print(AccountOperationEvent.newBuilder().setSchemaVersion(1).setEventId(StandIns.id().toString()).setOperationId(StandIns.id().toString()).setClientId(owner.client().toString()).setAccountId(accountId)
                .setBankOperationId(operation).setDirection(PostedDirection.POSTED_DIRECTION_INCOMING).setAmountMinor(amount).setCurrency("UAH").setOccurredAt(time(NOON)).setBookingDate("2026-12-24")).getBytes(StandardCharsets.UTF_8);
    }
    private static Timestamp time(Instant value) { return Timestamp.newBuilder().setSeconds(value.getEpochSecond()).build(); }
    private AcquiringEventServiceGrpc.AcquiringEventServiceBlockingStub processing() { return AcquiringEventServiceGrpc.newBlockingStub(channel(tls.connector)).withDeadlineAfter(10, TimeUnit.SECONDS); }
    private AcquiringReviewServiceGrpc.AcquiringReviewServiceBlockingStub review() { return AcquiringReviewServiceGrpc.newBlockingStub(channel(tls.backoffice)).withDeadlineAfter(10, TimeUnit.SECONDS); }
    private ManagedChannel channel(TlsTestMaterial.Leaf leaf) {
        try {
            var channel = NettyChannelBuilder.forAddress("localhost", grpc.getPort()).sslContext(GrpcSslContexts.forClient().trustManager(tls.caCertificate.toFile()).keyManager(leaf.certificate().toFile(), leaf.key().toFile()).build()).build();
            channels.add(channel);
            return channel;
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
    private static void assertStatus(Status.Code code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) { assertThatThrownBy(call).satisfies(failure -> assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(code)); }
    private static StandIns.User user(String token, UUID client) { var user = new StandIns.User(StandIns.id(), StandIns.id(), client, StandIns.id()); StandIns.USERS.put(token, user); return user; }
    private static String key() { return UUID.randomUUID().toString(); }
    private HttpResponse<String> step(String path, long revision) throws Exception { return post("owner", path, Map.of("expectedRevision", revision)); }
    private HttpResponse<String> post(String token, String path, Object body) throws Exception { return send(token, "POST", path, key(), body); }
    private JsonNode get(String path) throws Exception { return ok(send("owner", "GET", path, null, null), 200); }
    private HttpResponse<String> send(String token, String method, String path, String key, Object body) throws Exception { return raw(port, "/api/v1/acquiring" + path, token, method, key, body); }
    private static HttpResponse<String> raw(int port, String path, String token, String method, String key, Object body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        if (key != null) request.header("Idempotency-Key", key);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
    private static JsonNode ok(HttpResponse<String> response, int status) { assertThat(response.statusCode()).as(response.body()).isEqualTo(status); return json.readTree(response.body()); }
    private static String error(HttpResponse<String> response) { return response.statusCode() + " " + json.readTree(response.body()).path("code").stringValue(); }
}
