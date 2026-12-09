package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MatrixRobobotCaptionGateTest {

    @Test
    void suppressesStartupAndBackfillCaptionsWhileLoggingOnlyPostStartImages() throws Exception {
        byte[] png = new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2, 3 };
        ObjectMapper mapper = new ObjectMapper();
        List<String> postedReplies = new CopyOnWriteArrayList<>();
        AtomicInteger summaryHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_matrix/client/v1/media/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
        server.createContext("/_matrix/client/v3/rooms/", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            postedReplies.add(raw);
            byte[] resp = ("{\"event_id\":\"$reply" + postedReplies.size() + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/summary", exchange -> {
            int n = summaryHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] resp = ("{\"choices\":[{\"message\":{\"content\":\"Summary " + n + ".\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();

        Path dir = Files.createTempDirectory("robobot-caption-gate-");
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        HttpClient http = HttpClient.newHttpClient();
        ImageSummaryService summaries = new ImageSummaryService(http, mapper,
                List.of(new ImageSummaryService.Target("test", baseUrl + "/summary", "key", "m")),
                dir.resolve("image-summaries.json"));
        MatrixMessageQueue.resetInstance();
        try {
            // Seed one pre-existing summary (simulating data/image-summaries.json across restarts)
            // and two stored historical export events (one summarized, one not).
            summaries.putSummary("mxc://example.org/stored-summarized", "Old cached caption.", "test:m");
            Path exportLog = dir.resolve("matrix-export-room.jsonl");
            long now = System.currentTimeMillis();
            Files.writeString(exportLog,
                    eventLine(mapper, "$stored1", now - 100_000, "mxc://example.org/stored-summarized") + "\n"
                            + eventLine(mapper, "$stored2", now - 90_000, "mxc://example.org/stored-uncached") + "\n");

            RoomHistoryManager historyManager = new RoomHistoryManager(http, mapper, baseUrl, "token", exportLog);
            historyManager.setSyncedExportRoomId("!export:x");
            MatrixImageCache imageCache = new MatrixImageCache(http, baseUrl, "token", dir.resolve("images"));
            imageCache.setSummaryService(summaries);
            MatrixClient matrixClient = new MatrixClient(http, mapper, baseUrl, "token");
            Path stateFile = dir.resolve("caption-mode.txt");
            Path captionLog = dir.resolve("image-caption-replies.log");
            ImageCaptionReplyService replyService = new ImageCaptionReplyService(matrixClient, stateFile, captionLog);
            imageCache.setCaptionListener(replyService::sendCaption);
            CommandDispatcher dispatcher = new CommandDispatcher(http, mapper, baseUrl, "token",
                    "!cmd:x", "!export:x", historyManager, new java.util.concurrent.ConcurrentHashMap<>(),
                    null, null, null, null, replyService);

            // 1. Startup prefetch of stored export images must summarize internally without posting or logging.
            historyManager.prefetchStoredExportImages("!export:x", imageCache);
            awaitSummary(summaries, "mxc://example.org/stored-uncached");
            assertTrue(postedReplies.isEmpty());
            assertTrue(!Files.exists(captionLog));

            long botStartedAt = System.currentTimeMillis();
            Set<String> handledIds = MatrixRobobot.newBoundedEventIdSet(128);

            // 2. Initial bootstrap sync (since == null) must never post or log, even if timestamp >= botStartedAt.
            JsonNode bootstrapTimeline = mapper.readTree("{\"events\":["
                    + eventLine(mapper, "$bootstrap", botStartedAt + 5_000, "mxc://example.org/bootstrap")
                    + "," + textEventLine(mapper, "$bootstrapCmd", botStartedAt + 5_000, "@alice:x", "!caption on")
                    + "]}");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    bootstrapTimeline, "!export:x", "@bot:x", botStartedAt, true, handledIds);
            awaitSummary(summaries, "mxc://example.org/bootstrap");
            assertEquals(ImageCaptionReplyService.Mode.LOG, replyService.mode());
            assertTrue(postedReplies.isEmpty());
            assertTrue(!Files.exists(captionLog));

            // 3. Downtime backfill in /sync (origin_server_ts < botStartedAt) must summarize only.
            JsonNode backfillTimeline = mapper.readTree("{\"events\":["
                    + eventLine(mapper, "$downtime", botStartedAt - 10_000, "mxc://example.org/downtime")
                    + "," + textEventLine(mapper, "$downtimeCmd", botStartedAt - 5_000, "@alice:x", "!caption on")
                    + "]}");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    backfillTimeline, "!export:x", "@bot:x", botStartedAt, false, handledIds);
            awaitSummary(summaries, "mxc://example.org/downtime");
            assertEquals(ImageCaptionReplyService.Mode.LOG, replyService.mode());
            assertTrue(postedReplies.isEmpty());
            assertTrue(!Files.exists(captionLog));

            // 4. Live post-start image goes to log only (0 Matrix replies), and re-delivered batch does not duplicate.
            JsonNode liveTimeline = mapper.readTree("{\"events\":["
                    + eventLine(mapper, "$live1", botStartedAt + 1000, "mxc://example.org/live1")
                    + "]}");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    liveTimeline, "!export:x", "@bot:x", botStartedAt, false, handledIds);
            String liveSummary = awaitSummary(summaries, "mxc://example.org/live1");
            awaitCondition(() -> Files.exists(captionLog), "caption log not written");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    liveTimeline, "!export:x", "@bot:x", botStartedAt, false, handledIds);
            Thread.sleep(150);
            assertTrue(postedReplies.isEmpty());
            List<String> logLines = Files.readAllLines(captionLog);
            assertEquals(1, logLines.size());
            assertTrue(logLines.get(0).contains("event=$live1 caption=" + liveSummary), logLines.get(0));

            // 5. After switching to ON via !caption on, a new post-start image sends a reply to the export room.
            replyService.handleCommand("!caption on", "!cmd:x");
            postedReplies.clear();
            JsonNode liveAfterOn = mapper.readTree("{\"events\":["
                    + eventLine(mapper, "$live2", botStartedAt + 2000, "mxc://example.org/live2")
                    + "]}");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    liveAfterOn, "!export:x", "@bot:x", botStartedAt, false, handledIds);
            String live2Summary = awaitSummary(summaries, "mxc://example.org/live2");
            awaitCondition(() -> !postedReplies.isEmpty(), "reply not sent");
            assertEquals(1, postedReplies.size());
            JsonNode sent = mapper.readTree(postedReplies.get(0));
            assertEquals("$live2", sent.path("m.relates_to").path("m.in_reply_to").path("event_id").asText());
            assertEquals(live2Summary, sent.path("body").asText());
        } finally {
            MatrixMessageQueue.resetInstance();
            summaries.shutdown();
            server.stop(0);
        }
    }

    private static String eventLine(ObjectMapper mapper, String eventId, long ts, String mxcUrl) throws Exception {
        return mapper.writeValueAsString(java.util.Map.of(
                "type", "m.room.message",
                "event_id", eventId,
                "origin_server_ts", ts,
                "sender", "@user:x",
                "content", java.util.Map.of("msgtype", "m.image", "body", "pic.png", "url", mxcUrl)));
    }

    private static String textEventLine(ObjectMapper mapper, String eventId, long ts, String sender, String body)
            throws Exception {
        return mapper.writeValueAsString(java.util.Map.of(
                "type", "m.room.message",
                "event_id", eventId,
                "origin_server_ts", ts,
                "sender", sender,
                "content", java.util.Map.of("msgtype", "m.text", "body", body)));
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, String failureMessage)
            throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(25);
        }
        fail(failureMessage);
    }

    private static String awaitSummary(ImageSummaryService service, String mxcUrl) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            String summary = service.summaryFor(mxcUrl);
            if (summary != null) return summary;
            Thread.sleep(50);
        }
        fail("summary never stored for " + mxcUrl);
        return null;
    }
}
