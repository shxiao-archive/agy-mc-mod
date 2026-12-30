package com.agy.mc.agent;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The last notable things that happened to each online player. Kept in memory only. */
public final class EventFeed {
    static final int MAX_EVENTS = 100;

    /** @param push whether /agy auto may type this into the terminal; never set for text that other players wrote */
    public record Event(long seq, long timeMillis, String type, String text, boolean push) {}

    private final Map<UUID, Deque<Event>> events = new HashMap<>();
    private long lastSeq;

    public synchronized Event add(UUID player, String type, String text, boolean push) {
        Event event = new Event(++lastSeq, System.currentTimeMillis(), type, clean(text), push);
        Deque<Event> feed = events.computeIfAbsent(player, k -> new ArrayDeque<>());
        feed.addLast(event);
        if (feed.size() > MAX_EVENTS) {
            feed.removeFirst();
        }
        notifyAll();
        return event;
    }

    public synchronized List<Event> since(UUID player, long seq) {
        Deque<Event> feed = events.get(player);
        return feed == null ? List.of() : feed.stream().filter(e -> e.seq() > seq).toList();
    }

    /** Like since, but waits for something to happen first if there is nothing yet. */
    public synchronized List<Event> await(UUID player, long seq, long millis) throws InterruptedException {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        List<Event> found = since(player, seq);
        for (long left = millis; found.isEmpty() && left > 0; left = (deadline - System.nanoTime()) / 1_000_000L) {
            wait(left);
            found = since(player, seq);
        }
        return found;
    }

    public synchronized long lastSeq() {
        return lastSeq;
    }

    public synchronized void forget(UUID player) {
        events.remove(player);
    }

    /** Control characters could press keys in the terminal. */
    static String clean(String text) {
        String line = text.replaceAll("\\p{C}+", " ").trim();
        return line.length() > 300 ? line.substring(0, 300) + "…" : line;
    }
}
