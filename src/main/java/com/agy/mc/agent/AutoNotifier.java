package com.agy.mc.agent;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** Types game events into a player's agy terminal, but only for players who turned that on with /agy auto. */
public final class AutoNotifier {
    static final long MIN_GAP_MS = 10_000;
    static final long PAUSE_AFTER_ENTER_MS = 5_000;
    static final long PAUSE_AFTER_TYPING_MS = 60_000;

    /** The terminal side. */
    public interface Terminal {
        boolean isRunning(UUID player);

        /** Until when the player may still be typing there, or 0. */
        long typingUntil(UUID player);

        void submit(UUID player, String line);
    }

    private static final class State {
        long seenSeq;
        long lastPush;
    }

    private final EventFeed feed;
    private final Terminal terminal;
    private final Map<UUID, State> enabled = new ConcurrentHashMap<>();

    public AutoNotifier(EventFeed feed, Terminal terminal) {
        this.feed = feed;
        this.terminal = terminal;
    }

    /** How long to leave the terminal alone after this input. A half-written prompt would be sent off together with the event. */
    public static long pauseAfter(byte[] input) {
        String keys = new String(input, StandardCharsets.UTF_8);
        boolean sent = keys.equals("\r") || keys.equals("\u0003"); // Enter or Ctrl+C
        return sent ? PAUSE_AFTER_ENTER_MS : PAUSE_AFTER_TYPING_MS;
    }

    /** Off by default, and off again after the player leaves. */
    public void setEnabled(UUID player, boolean on) {
        if (on) {
            State state = new State();
            state.seenSeq = feed.lastSeq(); // only what happens from now on
            enabled.putIfAbsent(player, state);
        } else {
            enabled.remove(player);
        }
    }

    public boolean isEnabled(UUID player) {
        return enabled.containsKey(player);
    }

    /** Call regularly. Events wait while the player is typing, so they never land in a half-written prompt. */
    public void tick(long now) {
        enabled.forEach((player, state) -> {
            if (now - state.lastPush < MIN_GAP_MS || now < terminal.typingUntil(player) || !terminal.isRunning(player)) {
                return;
            }
            List<EventFeed.Event> news = feed.since(player, state.seenSeq);
            if (news.isEmpty()) return;
            state.seenSeq = news.getLast().seq();
            String line = news.stream().filter(e -> e.push() && !feed.isAlertRead(player, e)).map(e -> e.type() + ": " + e.text())
                    .distinct().limit(8).collect(Collectors.joining("; "));
            if (!line.isEmpty()) {
                state.lastPush = now;
                feed.markAlertsRead(player, state.seenSeq); // or the next tool answer would repeat them
                terminal.submit(player, "[Minecraft event] " + line);
            }
        });
    }
}
