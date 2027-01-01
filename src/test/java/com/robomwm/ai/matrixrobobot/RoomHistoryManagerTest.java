package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class RoomHistoryManagerTest {

    @Test
    void countBasedCommandUsesEpochWindow() {
        long before = System.currentTimeMillis();
        long[] window = CommandDispatcher.resolveHistoryWindowForCountRequest(-1, 25);
        long after = System.currentTimeMillis();

        assertEquals(0L, window[0]);
        assertTrue(window[1] >= before);
        assertTrue(window[1] <= after + 1000L);
    }

    @Test
    void durationCommandKeepsNegativeSentinel() {
        long[] window = CommandDispatcher.resolveHistoryWindowForCountRequest(6, -1);

        assertEquals(-1L, window[0]);
        assertEquals(-1L, window[1]);
    }

    @Test
    void countBasedHistoryIncludesRecentMessagesWithoutAnHourWindow() throws Exception {
        long eventTimestamp = System.currentTimeMillis() - 1000L;
        String responseBody = "{\"chunk\":[{\"type\":\"m.room.message\",\"origin_server_ts\":"
                + eventTimestamp + ",\"sender\":\"@user:example.org\",\"event_id\":\"$event\","
                + "\"content\":{\"msgtype\":\"m.text\",\"body\":\"recent message\"}}],\"end\":\"NEXT\"}";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = responseBody.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            RoomHistoryManager historyManager = new RoomHistoryManager(
                    HttpClient.newHttpClient(),
                    new ObjectMapper(),
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "test-token");

            RoomHistoryManager.ChatLogsResult result = historyManager.fetchRoomHistoryRelative(
                    "!room:example.org", -1, "START", null, null, false, ZoneId.of("UTC"),
                    1, false, true, null, null);

            assertEquals(1, result.logs.size());
            assertTrue(result.logs.get(0).contains("recent message"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void countUnreadMessagesFindsReadMarkerAfterMoreThanFiveThousandMessages() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger pagesRead = new AtomicInteger();
        server.createContext("/_matrix/client/v3/sync", exchange -> {
            byte[] body = "{\"next_batch\":\"page-0\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/_matrix/client/v3/rooms/", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            int page = Integer.parseInt(query.substring("from=page-".length(), query.indexOf('&')));
            List<Map<String, Object>> chunk = new ArrayList<>();
            int messageCount = page <= 50 ? 100 : 99;
            for (int i = 0; i < messageCount; i++) {
                chunk.add(Map.of(
                        "type", "m.room.message",
                        "event_id", "$message-" + page + "-" + i,
                        "content", Map.of("msgtype", "m.text")));
            }
            if (page == 51) {
                chunk.add(Map.of(
                        "type", "m.room.message",
                        "event_id", "$read",
                        "content", Map.of("msgtype", "m.text")));
            }
            byte[] body = mapper.writeValueAsBytes(Map.of("chunk", chunk, "end", "page-" + (page + 1)));
            pagesRead.incrementAndGet();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            Path tempDir = Files.createTempDirectory("history-unread-cap-");
            RoomHistoryManager historyManager = new RoomHistoryManager(
                    HttpClient.newHttpClient(), mapper,
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "test-token", tempDir.resolve("matrix-export-room.jsonl"));

            assertEquals(5199, historyManager.countUnreadMessages("!room:example.org", "$read"));
            assertEquals(52, pagesRead.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void imagePlaceholderFallsBackToOriginalCaptionWhenUncached() throws Exception {
        RoomHistoryManager historyManager = new RoomHistoryManager(
                HttpClient.newHttpClient(),
                new ObjectMapper(),
                "http://127.0.0.1:1",
                "test-token");
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("history-image-miss-");
        MatrixImageCache cache = new MatrixImageCache(
                HttpClient.newHttpClient(), "http://127.0.0.1:1", "test-token", root);
        historyManager.setImageCache(cache);

        assertEquals("original caption",
                historyManager.formatImagePlaceholder("!room:example.org", "$event",
                        "mxc://example.org/media", "original caption"));
    }

    @Test
    void gatherRecoversRedactedImageFromEventIndex() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Path dir = Files.createTempDirectory("history-redacted-");
        RoomHistoryManager historyManager = new RoomHistoryManager(HttpClient.newHttpClient(), mapper,
                "http://127.0.0.1:1", "test-token", dir.resolve("matrix-export-room.jsonl"));
        historyManager.setSyncedExportRoomId("!room:x");
        historyManager.recordSyncedExportEvents("!room:x", mapper.readTree("["
                + "{\"type\":\"m.room.message\",\"event_id\":\"$read\",\"sender\":\"@u:x\","
                + "\"content\":{\"msgtype\":\"m.text\",\"body\":\"anchor\"}},"
                + "{\"type\":\"m.room.message\",\"event_id\":\"$img\",\"sender\":\"@u:x\",\"content\":{}}"
                + "]"));
        ImageSummaryService summaries = new ImageSummaryService(HttpClient.newHttpClient(), mapper,
                List.of(), dir.resolve("image-summaries.json"));
        try {
            summaries.putSummary("mxc://example.org/img.png", "A guess.", "test:m");
            summaries.recordEventImage("!room:x", "$img", "mxc://example.org/img.png");
            MatrixImageCache cache = new MatrixImageCache(HttpClient.newHttpClient(), "http://127.0.0.1:1",
                    "test-token", dir.resolve("images"));
            cache.setSummaryService(summaries);
            historyManager.setImageCache(cache);

            RoomHistoryManager.ChatLogsResult result = historyManager.fetchUnreadMessages(
                    "!room:x", "$read", ZoneId.of("UTC"), true, false, null, null);

            assertFalse(result.logs.stream().anyMatch(line -> line.contains("[image removed]")));
            assertTrue(result.paseoLogs.stream().anyMatch(line -> line.contains("[image removed]")));
            assertEquals(List.of("mxc://example.org/img.png"), result.imageUrls);
            List<String> annotated = AIService.withImageSummaryHints(result.paseoLogs, result.paseoEventIds,
                    Map.of("$img", "A guess."));
            assertTrue(annotated.stream().anyMatch(line -> line.contains("[ai-image-guess: \"A guess.\"]")));

            summaries.deleteSummary("mxc://example.org/img.png");
            List<String> afterDelete = AIService.withImageSummaryHints(result.paseoLogs, result.paseoEventIds,
                    summaries.summaryFor("mxc://example.org/img.png") == null ? Map.of() : Map.of("$img", summaries.summaryFor("mxc://example.org/img.png")));
            assertFalse(afterDelete.stream().anyMatch(line -> line.contains("[ai-image-guess:")));
            assertTrue(afterDelete.stream().anyMatch(line -> line.contains("[image removed]")));
        } finally {
            summaries.shutdown();
        }
    }

    @Test
    void historySkipsNoticeMessages() throws Exception {
        long eventTimestamp = System.currentTimeMillis() - 1000L;
        String responseBody = "{\"chunk\":["
                + "{\"type\":\"m.room.message\",\"origin_server_ts\":" + eventTimestamp
                + ",\"sender\":\"@bob:example.org\",\"event_id\":\"$text2\","
                + "\"content\":{\"msgtype\":\"m.text\",\"body\":\"world\"}},"
                + "{\"type\":\"m.room.message\",\"origin_server_ts\":" + (eventTimestamp - 1000L)
                + ",\"sender\":\"@bot:example.org\",\"event_id\":\"$notice\","
                + "\"content\":{\"msgtype\":\"m.notice\",\"body\":\"@alice:example.org turned `!captions on`\"}},"
                + "{\"type\":\"m.room.message\",\"origin_server_ts\":" + (eventTimestamp - 2000L)
                + ",\"sender\":\"@alice:example.org\",\"event_id\":\"$text1\","
                + "\"content\":{\"msgtype\":\"m.text\",\"body\":\"hello\"}}]}";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = responseBody.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            RoomHistoryManager historyManager = new RoomHistoryManager(
                    HttpClient.newHttpClient(),
                    new ObjectMapper(),
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "test-token");

            RoomHistoryManager.ChatLogsResult result = historyManager.fetchRoomHistoryRelative(
                    "!room:example.org", 1, "START", null, null, false, ZoneId.of("UTC"),
                    0, false, true, null, null);

            assertEquals(2, result.logs.size());
            assertTrue(result.logs.get(0).contains("hello"));
            assertTrue(result.logs.get(1).contains("world"));
        } finally {
            server.stop(0);
        }
    }

    /**
     * The gather loop accumulates a running total per line instead of re-summing
     * the whole prompt (that was O(n^2) and, with a character-class estimator,
     * ~640ms per gather). The two must agree exactly, including across date
     * rollovers where the date prefix is printed once per day.
     */
    @Test
    void incrementalRunningTotalMatchesFullRecompute() {
        Random rnd = new Random(20261018L);
        long day = 86_400_000L;
        ZoneId zone = ZoneId.of("UTC");
        String[] models = {null, "openai/gpt-oss-120b", "qwen/qwen3.8-27b"};
        for (int trial = 0; trial < 500; trial++) {
            int n = 1 + rnd.nextInt(40);
            List<RawLogLine> lines = new ArrayList<>(n);
            // Cluster timestamps into a few days so date rollovers actually occur.
            long base = 1_700_000_000_000L + (long) rnd.nextInt(30) * day;
            for (int i = 0; i < n; i++) {
                long ts = base + (long) rnd.nextInt(3) * day + rnd.nextInt((int) day);
                String body = rnd.nextInt(4) == 0
                        ? "[12:34:56] <@u:x> 🚀 0xdeadbeef 今天天气不错 lgtm"
                        : "message body " + rnd.nextInt(1000);
                lines.add(new RawLogLine(ts, "@user" + rnd.nextInt(5) + ":matrix.org", body, "$e" + i));
            }
            for (String model : models) {
                for (boolean aiFriendly : new boolean[]{true, false}) {
                    int full = RoomHistoryManager.estimateTokensForReverseRawLines(lines, zone, aiFriendly, model);
                    int incremental = RoomHistoryManager.estimateTokensIncremental(lines, zone, aiFriendly, model);
                    // Accumulating in a different order reorders double additions, so the
                    // sums can differ by ~1 ULP; ceil() then straddles an integer. Allow a
                    // one-token band, which is far below the 15% headroom trim uses.
                    assertTrue(Math.abs(full - incremental) <= 1,
                            "running total must match full recompute within a token"
                                    + " (n=" + n + ", model=" + model
                                    + ", full=" + full + ", incremental=" + incremental + ")");
                }
            }
        }
    }

    /** Running total grows monotonically as lines are gathered. */
    @Test
    void runningTotalGrowsMonotonicallyAsLinesAppend() {
        ZoneId zone = ZoneId.of("UTC");
        List<RawLogLine> lines = new ArrayList<>();
        int prev = 0;
        for (int i = 0; i < 60; i++) {
            lines.add(new RawLogLine(1_700_000_000_000L + i * 1000L, "@u:matrix.org", "body " + i + " 🚀", "$e" + i));
            int now = RoomHistoryManager.estimateTokensIncremental(lines, zone, true, null);
            assertTrue(now > prev, "total must grow with each appended line");
            prev = now;
        }
    }

    @Test
    void conservativeRunningTotalUsesLargestFullFamilyEstimate() {
        ZoneId zone = ZoneId.of("UTC");
        List<RawLogLine> lines = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            lines.add(new RawLogLine(1_700_000_000_000L + i * 1000L,
                    "@user123:matrix.org", "1234567890", "$e" + i));
        }

        int gptEstimate = RoomHistoryManager.estimateTokensIncremental(
                lines, zone, true, "openai/gpt-oss-20b");
        int qwenEstimate = RoomHistoryManager.estimateTokensIncremental(
                lines, zone, true, "qwen/qwen3.8-27b");
        int conservativeEstimate = RoomHistoryManager.estimateTokensIncrementalConservative(
                lines, zone, true, List.of("openai/gpt-oss-20b", "qwen/qwen3.8-27b"));

        assertEquals(Math.max(gptEstimate, qwenEstimate), conservativeEstimate);
        assertTrue(conservativeEstimate >= gptEstimate && conservativeEstimate >= qwenEstimate);
    }
}
