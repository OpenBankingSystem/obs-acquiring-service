package ua.obs.acquiring.interfaces.scheduling;

import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ua.obs.acquiring.application.OnlinePayments;
import ua.obs.acquiring.application.Refunds;
import ua.obs.acquiring.application.ShopEvents;

@Component
@ConditionalOnProperty(name = "acquiring.dispatch.enabled", havingValue = "true", matchIfMissing = true)
class AcquiringJobs {
    private static final int PER_RUN = 20, SHOPS_AT_ONCE = 8;
    private final Refunds refunds;
    private final ShopEvents events;
    private final OnlinePayments payments;
    AcquiringJobs(Refunds refunds, ShopEvents events, OnlinePayments payments) { this.refunds = refunds; this.events = events; this.payments = payments; }

    @Scheduled(fixedDelayString = "${acquiring.dispatch.interval:PT1S}") void sendRefunds() { drain(refunds::dispatchNext); }
    /** A shop that does not answer holds one worker, not the notifications of the others. */
    @Scheduled(fixedDelayString = "${acquiring.dispatch.interval:PT1S}") void notifyShops() {
        if (!events.deliverNext()) return;
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) { for (int i = 0; i < SHOPS_AT_ONCE; i++) workers.submit(() -> drain(events::deliverNext)); }
    }
    @Scheduled(fixedDelayString = "PT1M") void expirePayments() { while (payments.expire() == 100) { } }

    private static void drain(BooleanSupplier next) { for (int i = 0; i < PER_RUN && next.getAsBoolean(); i++) { } }
}
