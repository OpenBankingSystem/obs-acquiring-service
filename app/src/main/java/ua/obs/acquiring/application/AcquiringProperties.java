package ua.obs.acquiring.application;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Signing time stays below a day, the longest eSign accepts, to allow for clock differences. */
@ConfigurationProperties("acquiring.settings")
public record AcquiringProperties(@DefaultValue("PT23H") Duration signingTime, @DefaultValue("PT2M") Duration dispatchLease,
        @DefaultValue("PT5S") Duration dispatchRetry, @DefaultValue("8") int dispatchAttempts, @DefaultValue("20") int notifyAttempts,
        @DefaultValue("PT15M") Duration reconcileDelay) {
    public AcquiringProperties {
        if (outside(signingTime, Duration.ofMinutes(1), Duration.ofMinutes(23 * 60 + 55)) || outside(dispatchLease, Duration.ofSeconds(1), Duration.ofHours(1))
                || outside(dispatchRetry, Duration.ofMillis(1), Duration.ofHours(1)) || dispatchAttempts < 1 || dispatchAttempts > 100 || notifyAttempts < 1 || notifyAttempts > 100
                || outside(reconcileDelay, Duration.ofSeconds(10), Duration.ofHours(24)))
            throw new IllegalArgumentException("Invalid acquiring.settings");
    }
    private static boolean outside(Duration value, Duration low, Duration high) { return value.compareTo(low) < 0 || value.compareTo(high) > 0; }
    Duration delay(int attempt) {
        var delay = dispatchRetry.multipliedBy(1L << Math.min(14, attempt - 1));
        return delay.compareTo(Duration.ofHours(6)) > 0 ? Duration.ofHours(6) : delay;
    }
}
