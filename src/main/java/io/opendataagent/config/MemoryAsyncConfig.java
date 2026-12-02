package io.opendataagent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * Async executor for non-blocking memory archive writes.
 */
@Configuration
@EnableAsync
public class MemoryAsyncConfig {

    @Bean("memoryArchiveExecutor")
    public ThreadPoolTaskExecutor memoryArchiveExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("memory-archive-");
        executor.initialize();
        return executor;
    }
}
