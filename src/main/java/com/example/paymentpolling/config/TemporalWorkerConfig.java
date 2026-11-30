package com.example.paymentpolling.config;

import com.example.paymentpolling.workflow.TaskQueues;
import io.temporal.spring.boot.WorkerOptionsCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class TemporalWorkerConfig {

    /**
     * Cap calls to the provider across ALL workers polling the psp-polling queue. The Temporal server
     * enforces this, so 1 or 50 app instances together still stay under the provider's rate limit.
     */
    @Bean
    WorkerOptionsCustomizer pspRateLimit(PollingProperties polling) {
        return (builder, workerName, taskQueue) -> TaskQueues.PSP_POLLING.equals(taskQueue)
                ? builder.setMaxTaskQueueActivitiesPerSecond(polling.pspMaxRequestsPerSecond())
                : builder;
    }
}
