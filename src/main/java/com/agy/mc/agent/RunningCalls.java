package com.agy.mc.agent;

import com.google.gson.JsonObject;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** The tool calls that are running right now, so that sudden danger can end the long ones early. */
public final class RunningCalls {
    /** Thrown inside a tool that must not go on to its next step. */
    public static final class Interrupted extends RuntimeException {}

    /**
     * @param owner whose terminal sent the call, or null
     * @param subject the player it acts on, or null
     * @param stop ends what the subject is doing; null if the call must not be interrupted
     */
    public record Call(UUID owner, UUID subject, Runnable stop, CompletableFuture<JsonObject> danger) {
        /** What ended this call early, or null. */
        public JsonObject emergency() {
            return danger.getNow(null);
        }

        /** @return false if danger ended the call meanwhile */
        public boolean sleep(long millis) throws InterruptedException {
            try {
                danger.get(millis, TimeUnit.MILLISECONDS);
                return false;
            } catch (TimeoutException e) {
                return true;
            } catch (ExecutionException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private final Set<Call> calls = ConcurrentHashMap.newKeySet();

    public Call start(UUID owner, UUID subject, Runnable stop) {
        Call call = new Call(owner, subject, stop, new CompletableFuture<>());
        calls.add(call);
        return call;
    }

    public void end(Call call) {
        calls.remove(call);
    }

    public boolean isActive(UUID owner) {
        return calls.stream().anyMatch(call -> owner.equals(call.owner()));
    }

    /** @return whether there was something to interrupt */
    public boolean interrupt(UUID subject, JsonObject emergency) {
        boolean any = false;
        for (Call call : calls) {
            if (call.stop() != null && subject.equals(call.subject()) && call.danger().complete(emergency)) {
                call.stop().run();
                any = true;
            }
        }
        return any;
    }
}
