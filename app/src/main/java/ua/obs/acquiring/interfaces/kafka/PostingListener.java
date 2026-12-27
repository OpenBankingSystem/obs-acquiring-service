package ua.obs.acquiring.interfaces.kafka;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import ua.obs.acquiring.application.Sales;
import ua.obs.acquiring.application.SettlementStore;
import ua.obs.acquiring.interfaces.kafka.wire.AccountOperationEvent;
import ua.obs.acquiring.interfaces.kafka.wire.PostedDirection;

/** Credits on accounts, to see that a settlement has really arrived. */
@Component
class PostingListener {
    private static final Logger LOG = LoggerFactory.getLogger(PostingListener.class);
    private static final ZoneId KYIV = ZoneId.of("Europe/Kyiv");
    private final JsonFormat.Parser parser = JsonFormat.parser().ignoringUnknownFields();
    private final Sales sales;
    PostingListener(Sales sales) { this.sales = sales; }

    @KafkaListener(id = "acquiring-postings", topics = "${acquiring.operations.topic}", groupId = "${spring.kafka.consumer.group-id}", autoStartup = "${acquiring.operations.enabled}")
    void receive(List<ConsumerRecord<String, byte[]>> records) {
        var credits = new ArrayList<SettlementStore.Posting>();
        for (var record : records) {
            // The statement service keeps broken records in its quarantine; here one is only skipped, never retried forever.
            try {
                var event = AccountOperationEvent.newBuilder();
                parser.merge(new String(record.value(), StandardCharsets.UTF_8), event);
                if (event.getSchemaVersion() != 1 || event.getBankOperationId().isEmpty() || event.getBankOperationId().length() > 255 || event.getAmountMinor() < 1 || !event.hasOccurredAt()) throw new IllegalArgumentException();
                if (event.getDirection() != PostedDirection.POSTED_DIRECTION_INCOMING) continue;
                var day = event.hasBookingDate() ? LocalDate.parse(event.getBookingDate()) : LocalDate.ofInstant(Instant.ofEpochSecond(event.getOccurredAt().getSeconds()), KYIV);
                credits.add(new SettlementStore.Posting(UUID.fromString(event.getAccountId()), UUID.fromString(event.getClientId()), event.getBankOperationId(), event.getAmountMinor(), event.getCurrency(), day));
            } catch (InvalidProtocolBufferException | RuntimeException invalid) {
                LOG.error("Operation event {}-{}@{} is skipped: {}", record.topic(), record.partition(), record.offset(), invalid.getClass().getSimpleName());
            }
        }
        sales.record(credits);
    }
}
