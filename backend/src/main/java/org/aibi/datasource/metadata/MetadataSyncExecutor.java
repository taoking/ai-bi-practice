package org.aibi.datasource.metadata;

import java.util.Map;

import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

/**
 * {@code metadataSyncExecutor} of 架构 §2.7.4: runs the sync that follows a new datasource in the background. Two
 * threads, a queue of 20; when that is full the task is dropped (the admin can sync by hand). Deliberately not a
 * {@link java.util.concurrent.Executor} bean, so Spring Boot's own task executor is unaffected; tests replace this
 * bean to run or hold the background task themselves.
 *
 * <p>The submitter's MDC (request ID, user ID) is copied to the task, so its log lines can be traced back to the
 * request that created the datasource (PRD §2.9).
 */
@Component("metadataSyncExecutor")
public class MetadataSyncExecutor implements DisposableBean {

    private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

    public MetadataSyncExecutor() {
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("metadata-sync-");
        executor.setTaskDecorator(MetadataSyncExecutor::withMdc);
        executor.initialize();
    }

    /** @return false when the queue was full and the task was dropped */
    public boolean submit(Runnable task) {
        try {
            executor.execute(task);
            return true;
        } catch (TaskRejectedException e) {
            return false;
        }
    }

    @Override
    public void destroy() {
        executor.shutdown();
    }

    private static Runnable withMdc(Runnable task) {
        Map<String, String> context = MDC.getCopyOfContextMap();
        return () -> {
            Map<String, String> previous = MDC.getCopyOfContextMap();
            if (context == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(context);
            }
            try {
                task.run();
            } finally {
                if (previous == null) {
                    MDC.clear();
                } else {
                    MDC.setContextMap(previous);
                }
            }
        };
    }
}
