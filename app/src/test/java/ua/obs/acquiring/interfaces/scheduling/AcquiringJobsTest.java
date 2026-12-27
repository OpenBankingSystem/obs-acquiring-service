package ua.obs.acquiring.interfaces.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.EnableScheduling;
import ua.obs.acquiring.application.OnlinePayments;
import ua.obs.acquiring.application.Refunds;
import ua.obs.acquiring.application.ShopEvents;

class AcquiringJobsTest {
    @EnableScheduling static class Enabled { }

    @Test void aSilentShopHoldsNeitherRefundsNorOtherShops() throws Exception {
        var release = new CountDownLatch(1); var refunded = new CountDownLatch(1); var others = new CountDownLatch(5); var calls = new AtomicInteger();
        var events = mock(ShopEvents.class); var refunds = mock(Refunds.class);
        when(events.deliverNext()).thenAnswer(call -> {
            int number = calls.incrementAndGet();
            if (number == 2) release.await(20, TimeUnit.SECONDS); else if (number <= 7) others.countDown();
            return number <= 7;
        });
        // Counted only while the shop is silent.
        when(refunds.dispatchNext()).thenAnswer(call -> { if (calls.get() >= 2) refunded.countDown(); return false; });
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ShopEvents.class, () -> events); context.registerBean(Refunds.class, () -> refunds); context.registerBean(OnlinePayments.class, () -> mock(OnlinePayments.class));
            context.register(Enabled.class, SchedulingConfiguration.class, AcquiringJobs.class);
            context.refresh();
            try {
                assertThat(others.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(refunded.await(10, TimeUnit.SECONDS)).isTrue();
            } finally { release.countDown(); }
        }
    }
}
