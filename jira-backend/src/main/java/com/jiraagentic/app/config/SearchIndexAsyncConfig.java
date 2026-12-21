package com.jiraagentic.app.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@EnableAsync
@Slf4j
public class SearchIndexAsyncConfig {

    public static final String SEARCH_INDEX_EXECUTOR = "searchIndexExecutor";

    /**
     * Search-index updates run here instead of on the request thread. On the request thread each
     * update needed a second DB connection while the request still held its first, so 10+ concurrent
     * writes could hold every pooled connection and wait forever for one more (30 s timeouts).
     * One thread keeps index writes in the order the commits happened.
     */
    @Bean(name = SEARCH_INDEX_EXECUTOR)
    public ThreadPoolTaskExecutor searchIndexExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(10_000);
        executor.setThreadNamePrefix("search-index-");
        // A full queue drops the update: indexing is already at-most-once, and
        // POST /internal/search/reindex repairs the index from Postgres.
        executor.setRejectedExecutionHandler((task, pool) ->
                log.warn("Search index queue is full; dropped one index update"));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }
}
