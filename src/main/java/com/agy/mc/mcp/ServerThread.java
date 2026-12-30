package com.agy.mc.mcp;

import com.agy.mc.agent.RunningCalls;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Hands tool work from MCP request threads to the Minecraft server thread. */
public final class ServerThread {
    /** Player whose terminal sent the current call, or null. */
    static final ScopedValue<String> CALLER = ScopedValue.newInstance();

    /** The tool call that this thread works on. Not set on the server thread, nor for work that outlasts the call. */
    static final ScopedValue<RunningCalls.Call> CALL = ScopedValue.newInstance();

    private ServerThread() {}

    /** Null outside a tool call. */
    public static RunningCalls.Call call() {
        return CALL.isBound() ? CALL.get() : null;
    }

    public static String caller() {
        return CALLER.isBound() ? CALLER.get() : null;
    }

    /**
     * Runs a task on the executor's thread and waits for it. A task that has not started after startSeconds never runs,
     * so a call reported as cancelled cannot change the world later.
     */
    public static <T> T runOn(Executor executor, Supplier<T> task, long startSeconds, long finishSeconds) {
        String caller = caller();
        AtomicBoolean claimed = new AtomicBoolean(); // by the task when it starts, or by us when we give up
        CompletableFuture<T> future = new CompletableFuture<>();
        executor.execute(() -> {
            if (!claimed.compareAndSet(false, true)) return;
            try {
                future.complete(ScopedValue.where(CALLER, caller).call(task::get));
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        try {
            try {
                return future.get(startSeconds, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                if (claimed.compareAndSet(false, true)) {
                    throw new IllegalStateException("The Minecraft server is too busy. The action was cancelled and changed nothing.");
                }
                return future.get(finishSeconds, TimeUnit.SECONDS);
            }
        } catch (TimeoutException e) {
            throw new IllegalStateException("The action is still running on the Minecraft server. Check the result before trying again.");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            claimed.set(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the Minecraft server.");
        }
    }
}
