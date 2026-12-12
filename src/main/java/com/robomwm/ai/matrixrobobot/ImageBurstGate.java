package com.robomwm.ai.matrixrobobot;

import java.util.LinkedHashMap;
import java.util.Map;

final class ImageBurstGate {
    static final int MAX_CONSECUTIVE_IMAGES = 4;
    static final long WINDOW_MILLIS = 5 * 60 * 1000L;
    private static final int MAX_TRACKED_EVENTS = 10_000;

    private static final class Streak {
        final String sender;
        int count;
        long lastTimestamp;

        Streak(String sender, int count, long lastTimestamp) {
            this.sender = sender;
            this.count = count;
            this.lastTimestamp = lastTimestamp;
        }
    }

    private final Map<String, Streak> streaks = new LinkedHashMap<>();
    private final Map<String, Boolean> decisions = new LinkedHashMap<>(128, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > MAX_TRACKED_EVENTS;
        }
    };

    synchronized boolean allow(String roomId, String eventId, String sender, long timestamp) {
        if (roomId == null || sender == null || sender.isBlank()) return true;
        if (eventId != null && !eventId.isBlank()) {
            Boolean previous = decisions.get(eventId);
            if (previous != null) return previous;
        }
        long at = timestamp > 0 ? timestamp : System.currentTimeMillis();
        Streak streak = streaks.get(roomId);
        boolean allowed;
        if (streak == null || !sender.equals(streak.sender) || at - streak.lastTimestamp > WINDOW_MILLIS) {
            streak = new Streak(sender, 1, at);
            streaks.put(roomId, streak);
            allowed = true;
        } else if (at < streak.lastTimestamp) {
            allowed = true;
        } else {
            streak.count++;
            streak.lastTimestamp = at;
            allowed = streak.count <= MAX_CONSECUTIVE_IMAGES;
        }
        if (eventId != null && !eventId.isBlank()) decisions.put(eventId, allowed);
        return allowed;
    }
}
