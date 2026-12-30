package com.agy.mc.mcp;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ServerThreadTaskTest {

    @Test
    void anActionReportedAsCancelledNeverRuns() {
        Queue<Runnable> frozenServer = new ArrayDeque<>();
        AtomicInteger runs = new AtomicInteger();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> MinecraftMcpTools.runOn(frozenServer::add, runs::incrementAndGet, 0, 1));
        assertTrue(error.getMessage().contains("cancelled"), error.getMessage());

        frozenServer.remove().run();
        assertEquals(0, runs.get());
    }

    @Test
    void anActionThatAlreadyStartedStillReportsItsResult() {
        CompletableFuture<Void> started = new CompletableFuture<>();
        String result = MinecraftMcpTools.runOn(task -> {
            Thread.ofVirtual().start(task);
            started.join();
        }, () -> {
            started.complete(null);
            CompletableFuture.runAsync(() -> { }, CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS)).join();
            return "done";
        }, 0, 5);
        assertEquals("done", result);
    }

    @Test
    void keepsTheOriginalErrorMessage() {
        assertEquals("bad y", assertThrows(IllegalArgumentException.class, () -> MinecraftMcpTools.runOn(Runnable::run, () -> {
            throw new IllegalArgumentException("bad y");
        }, 1, 1)).getMessage());
    }
}
