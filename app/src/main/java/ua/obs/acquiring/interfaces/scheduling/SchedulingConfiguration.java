package ua.obs.acquiring.interfaces.scheduling;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** The default scheduler for virtual threads runs every fixed-delay job on one thread, so slow shops would hold refunds back. */
@Configuration(proxyBeanMethods = false)
class SchedulingConfiguration {
    @Bean ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4); scheduler.setThreadNamePrefix("acquiring-"); scheduler.setWaitForTasksToCompleteOnShutdown(true); scheduler.setAwaitTerminationSeconds(20);
        return scheduler;
    }
}
