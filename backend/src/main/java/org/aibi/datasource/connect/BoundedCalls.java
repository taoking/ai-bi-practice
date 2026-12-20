package org.aibi.datasource.connect;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Bound caller wait and worker count independently. A native resolver or driver can ignore interruption. */
public final class BoundedCalls {

    private final ThreadPoolExecutor workers;

    public BoundedCalls(String name, int parallelism) {
        workers = new ThreadPoolExecutor(0, parallelism, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name(name, 1).factory());
    }

    @FunctionalInterface
    public interface Retryable<T> {
        T run(BooleanSupplier mayRetry) throws Exception;
    }

    public <T> T call(long deadlineNanos, Callable<T> task, T timeout) {
        return call(deadlineNanos, ignored -> task.call(), timeout);
    }

    /** A saturated executor cannot accept work before the deadline. Never queue or run on the caller. */
    public <T> T call(long deadlineNanos, Retryable<T> task, T timeout) {
        if (deadlineNanos - System.nanoTime() <= 0) {
            return timeout;
        }
        // Close the retry window before interrupting: a driver may clear the interrupt flag.
        var active = new AtomicBoolean(true);
        BooleanSupplier mayRetry = () -> active.get() && !workers.isShutdown()
                && deadlineNanos - System.nanoTime() > 0;
        Future<T> future;
        try {
            future = workers.submit(() -> task.run(mayRetry));
        } catch (RejectedExecutionException e) {
            return timeout;
        }
        try {
            T result = future.get(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
            return deadlineNanos - System.nanoTime() > 0 ? result : timeout;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return timeout;
        } catch (TimeoutException e) {
            return timeout;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            if (e.getCause() instanceof Error cause) {
                throw cause;
            }
            throw new IllegalStateException(e.getCause());
        } finally {
            active.set(false);
            future.cancel(true);
        }
    }

    public void shutdown() {
        workers.shutdownNow();
    }
}
