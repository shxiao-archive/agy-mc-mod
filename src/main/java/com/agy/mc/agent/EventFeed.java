package com.agy.mc.agent;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The last notable things that happened to each online player. Kept in memory only. */
public final class EventFeed {
    static final int MAX_EVENTS = 100;
    static final int MAX_ALERTS = 8;
    static final long MAX_ALERT_AGE_MS = 5 * 60_000;
    private static final Set<String> URGENT = Set.of("damaged", "low_health", "died", "hostile_nearby", "player_stop");

    /** @param push whether /agy auto may type this into the terminal; never set for text that other players wrote */
    public record Event(long seq, long timeMillis, String type, String text, boolean push) {}

    private final Map<UUID, Deque<Event>> events = new HashMap<>();
    private final Map<UUID, Long> alertsRead = new HashMap<>();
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

    /** The danger that the agent has not been told about yet. Each event is returned only once, and stays in the feed. */
    public synchronized List<Event> takeAlerts(UUID player) {
        long oldest = System.currentTimeMillis() - MAX_ALERT_AGE_MS;
        List<Event> alerts = since(player, 0).stream()
                .filter(e -> URGENT.contains(e.type()) && !isAlertRead(player, e) && e.timeMillis() >= oldest).toList();
        markAlertsRead(player, lastSeq);
        return alerts.subList(Math.max(0, alerts.size() - MAX_ALERTS), alerts.size());
    }

    synchronized boolean isAlertRead(UUID player, Event event) {
        return URGENT.contains(event.type()) && event.seq() <= alertsRead.getOrDefault(player, 0L);
    }

    synchronized void markAlertsRead(UUID player, long seq) {
        alertsRead.merge(player, seq, Math::max);
    }

    public synchronized long lastSeq() {
        return lastSeq;
    }

    public synchronized void forget(UUID player) {
        events.remove(player);
        alertsRead.remove(player);
    }

    /** Control characters could press keys in the terminal. */
    static String clean(String text) {
        String line = text.replaceAll("\\p{C}+", " ").trim();
        return line.length() > 300 ? line.substring(0, 300) + "…" : line;
    }
}
