package com.app.eventmanagmentsystem.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * Replaces Spring's default single-threaded {@code scheduling-1} executor with
 * isolated, strictly bounded pools for scheduling, campaign planning, image rendering,
 * WhatsApp dispatch, and Email delivery.
 *
 * <p>All queues are bounded (never {@code Integer.MAX_VALUE}) and use caller-runs
 * or timed backpressure so memory usage remains flat under backlog spikes and
 * HikariCP database connections stay reserved for REST API traffic.
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class AsyncAndSchedulerConfig implements SchedulingConfigurer {

    private final BackgroundProcessingProperties workerProps;

    @Bean(name = "appTaskScheduler")
    public ThreadPoolTaskScheduler appTaskScheduler() {
        int poolSize = Math.max(2, Math.min(8, workerProps.getScheduler().getPoolSize()));
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix("sched-worker-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(15);
        scheduler.setErrorHandler(t -> log.error("Unhandled scheduler exception: {}", t.getMessage(), t));
        scheduler.initialize();
        return scheduler;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar taskRegistrar) {
        taskRegistrar.setTaskScheduler(appTaskScheduler());
    }

    @Bean(name = "campaignPlannerExecutor")
    public ThreadPoolTaskExecutor campaignPlannerExecutor() {
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(1);
        exec.setMaxPoolSize(1);
        exec.setQueueCapacity(Math.max(10, workerProps.getCampaign().getQueueCapacity()));
        exec.setThreadNamePrefix("campaign-planner-");
        exec.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardOldestPolicy());
        exec.setWaitForTasksToCompleteOnShutdown(true);
        exec.setAwaitTerminationSeconds(15);
        exec.initialize();
        return exec;
    }

    @Bean(name = "campaignDispatchExecutor")
    public ThreadPoolTaskExecutor campaignDispatchExecutor() {
        int threads = Math.max(1, Math.min(6, workerProps.getCampaign().getConcurrency()));
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(threads);
        exec.setMaxPoolSize(threads);
        exec.setQueueCapacity(Math.max(20, workerProps.getCampaign().getQueueCapacity()));
        exec.setThreadNamePrefix("campaign-disp-");
        exec.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        exec.setWaitForTasksToCompleteOnShutdown(true);
        exec.setAwaitTerminationSeconds(15);
        exec.initialize();
        return exec;
    }

    @Bean(name = "whatsappWorkerExecutor")
    public ThreadPoolTaskExecutor whatsappWorkerExecutor() {
        int threads = Math.max(1, Math.min(8, workerProps.getWhatsapp().getConcurrency()));
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(threads);
        exec.setMaxPoolSize(threads);
        exec.setQueueCapacity(Math.max(20, workerProps.getWhatsapp().getQueueCapacity()));
        exec.setThreadNamePrefix("wa-worker-");
        exec.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        exec.setWaitForTasksToCompleteOnShutdown(true);
        exec.setAwaitTerminationSeconds(15);
        exec.initialize();
        return exec;
    }

    @Bean(name = "emailWorkerExecutor")
    public ThreadPoolTaskExecutor emailWorkerExecutor() {
        int threads = Math.max(1, Math.min(4, workerProps.getEmail().getConcurrency()));
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(threads);
        exec.setMaxPoolSize(threads);
        exec.setQueueCapacity(Math.max(20, workerProps.getEmail().getQueueCapacity()));
        exec.setThreadNamePrefix("email-worker-");
        exec.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        exec.setWaitForTasksToCompleteOnShutdown(true);
        exec.setAwaitTerminationSeconds(15);
        exec.initialize();
        return exec;
    }

    @Bean(name = "imageWorkerExecutor")
    public ThreadPoolTaskExecutor imageWorkerExecutor() {
        int threads = Math.max(1, Math.min(4, workerProps.getImage().getConcurrency()));
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(threads);
        exec.setMaxPoolSize(threads);
        exec.setQueueCapacity(Math.max(20, workerProps.getImage().getQueueCapacity()));
        exec.setThreadNamePrefix("img-worker-");
        exec.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        exec.setWaitForTasksToCompleteOnShutdown(true);
        exec.setAwaitTerminationSeconds(15);
        exec.initialize();
        return exec;
    }
}
