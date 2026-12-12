package com.robomwm.ai.matrixrobobot;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sends configured DMs on a weekly schedule.
 */
public final class ScheduledDmService {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class ScheduledDm {
        public String userId;
        public String message;
        /** 1=Monday .. 7=Sunday (ISO-8601), also accepts "SUN"/"SUNDAY" etc. */
        public String dayOfWeek;
        /** 0-23 */
        public Integer hour;
        /** 0-59, default 0 */
        public Integer minute;
        /** IANA zone, e.g. Asia/Singapore. Default UTC. */
        public String timezone;
        /** Optional label for logs. */
        public String name;

        boolean valid() {
            return userId != null && !userId.isBlank()
                    && message != null && !message.isBlank()
                    && dayOfWeek != null && !dayOfWeek.isBlank()
                    && hour != null && hour >= 0 && hour <= 23;
        }
    }

    private final MatrixClient matrixClient;
    private final ScheduledExecutorService scheduler;

    public ScheduledDmService(MatrixClient matrixClient) {
        this.matrixClient = matrixClient;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "scheduled-dm");
            t.setDaemon(true);
            return t;
        });
    }

    public void start(List<ScheduledDm> dms) {
        if (dms == null) return;
        for (ScheduledDm dm : dms) {
            if (dm == null || !dm.valid()) {
                System.out.println("ScheduledDm: skipping invalid entry " + (dm == null ? "null" : dm.name));
                continue;
            }
            try {
                schedule(dm);
            } catch (Exception e) {
                System.out.println("ScheduledDm: failed to schedule (" + label(dm) + "): " + e.getMessage());
            }
        }
    }

    private void schedule(ScheduledDm dm) {
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    send(dm);
                } catch (Throwable t) {
                    System.out.println("ScheduledDm failed (" + label(dm) + "): " + t.getMessage());
                } finally {
                    try {
                        scheduleNext(dm, this);
                    } catch (Throwable t) {
                        System.out.println("ScheduledDm: reschedule failed (" + label(dm) + "): " + t.getMessage());
                    }
                }
            }
        };
        scheduleNext(dm, task);
    }

    private void scheduleNext(ScheduledDm dm, Runnable task) {
        ZoneId zone = zone(dm);
        ZonedDateTime now = ZonedDateTime.now(zone);
        ZonedDateTime next = nextRun(now, parseDay(dm.dayOfWeek), dm.hour, dm.minute == null ? 0 : dm.minute);
        long delayMs = Math.max(0, Duration.between(now, next).toMillis());
        scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        System.out.println("ScheduledDm scheduled (" + label(dm) + ") next=" + next + " in=" + delayMs + "ms");
    }

    private void send(ScheduledDm dm) {
        String roomId = matrixClient.ensureDirectRoom(dm.userId);
        if (roomId == null) {
            System.out.println("ScheduledDm: no DM room for " + dm.userId + " (" + label(dm) + ")");
            return;
        }
        matrixClient.sendText(roomId, dm.message);
        System.out.println("ScheduledDm sent (" + label(dm) + ") to " + dm.userId + " room=" + roomId);
    }

    static ZonedDateTime nextRun(ZonedDateTime now, DayOfWeek day, int hour, int minute) {
        ZonedDateTime candidate = now.with(TemporalAdjusters.nextOrSame(day))
                .withHour(hour).withMinute(minute).withSecond(0).withNano(0);
        if (!candidate.isAfter(now)) {
            candidate = candidate.plusWeeks(1);
        }
        return candidate;
    }

    static DayOfWeek parseDay(String raw) {
        String s = raw.trim().toUpperCase();
        switch (s) {
            case "1": case "MON": case "MONDAY": return DayOfWeek.MONDAY;
            case "2": case "TUE": case "TUES": case "TUESDAY": return DayOfWeek.TUESDAY;
            case "3": case "WED": case "WEDNESDAY": return DayOfWeek.WEDNESDAY;
            case "4": case "THU": case "THUR": case "THURS": case "THURSDAY": return DayOfWeek.THURSDAY;
            case "5": case "FRI": case "FRIDAY": return DayOfWeek.FRIDAY;
            case "6": case "SAT": case "SATURDAY": return DayOfWeek.SATURDAY;
            case "7": case "SUN": case "SUNDAY": return DayOfWeek.SUNDAY;
            default: return DayOfWeek.valueOf(s);
        }
    }

    private static ZoneId zone(ScheduledDm dm) {
        if (dm.timezone == null || dm.timezone.isBlank()) return ZoneId.of("UTC");
        return ZoneId.of(dm.timezone.trim());
    }

    private static String label(ScheduledDm dm) {
        return (dm.name != null && !dm.name.isBlank()) ? dm.name : dm.userId;
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }
}
