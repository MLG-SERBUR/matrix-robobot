package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    void skipsStartupAndDowntimeImagesWhileLoggingOnlyPostStartImages() throws Exception {
        byte[] png = new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2, 3 };
        ObjectMapper mapper = new ObjectMapper();
        List<String> postedReplies = new CopyOnWriteArrayList<>();
        AtomicInteger summaryHits = new AtomicInteger();
        AtomicInteger mediaHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_matrix/client/v1/media/", exchange -> {
            mediaHits.incrementAndGet();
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
            Path exportLog = dir.resolve("matrix-export-room.jsonl");
            RoomHistoryManager historyManager = new RoomHistoryManager(http, mapper, baseUrl, "token", exportLog);
            historyManager.setSyncedExportRoomId("!export:x");
            MatrixImageCache imageCache = new MatrixImageCache(http, baseUrl, "token", dir.resolve("images"));
            imageCache.setSummaryService(summaries);
            MatrixClient matrixClient = new MatrixClient(http, mapper, baseUrl, "token");
            ImageCaptionReplyService replyService = new ImageCaptionReplyService(matrixClient,
                    dir.resolve("caption-mode.json"));
            imageCache.setCaptionListener(replyService::sendCaption);
            CommandDispatcher dispatcher = new CommandDispatcher(http, mapper, baseUrl, "token",
                    "!cmd:x", "!export:x", historyManager, new java.util.concurrent.ConcurrentHashMap<>(),
                    null, null, null, null, replyService);

            long botStartedAt = System.currentTimeMillis();
            Set<String> handledIds = MatrixRobobot.newBoundedEventIdSet(128);

            // Bootstrap images must not download or summarize, even if their timestamp is current.
            JsonNode bootstrapTimeline = mapper.readTree("{\"events\":["
                    + eventLine(mapper, "$bootstrap", botStartedAt + 5_000, "mxc://example.org/bootstrap")
                    + "," + textEventLine(mapper, "$bootstrapCmd", botStartedAt + 5_000, "@alice:x", "!caption on")
                    + "]}");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    bootstrapTimeline, "!export:x", "@bot:x", botStartedAt, true, handledIds);
            assertEquals(0, mediaHits.get());
            assertEquals(0, summaryHits.get());
            assertEquals(ImageCaptionReplyService.Mode.OFF, replyService.mode());
            assertTrue(postedReplies.isEmpty());

            // Downtime images in /sync must not download or summarize.
            JsonNode backfillTimeline = mapper.readTree("{\"events\":["
                    + eventLine(mapper, "$downtime", botStartedAt - 10_000, "mxc://example.org/downtime")
                    + "," + textEventLine(mapper, "$downtimeCmd", botStartedAt - 5_000, "@alice:x", "!caption on")
                    + "]}");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    backfillTimeline, "!export:x", "@bot:x", botStartedAt, false, handledIds);
            assertEquals(0, mediaHits.get());
            assertEquals(0, summaryHits.get());
            assertEquals(ImageCaptionReplyService.Mode.OFF, replyService.mode());
            assertTrue(postedReplies.isEmpty());

            // Live post-start image summarizes while replies remain off.
            JsonNode liveTimeline = mapper.readTree("{\"events\":["
                    + eventLine(mapper, "$live1", botStartedAt + 1000, "mxc://example.org/live1")
                    + "]}");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    liveTimeline, "!export:x", "@bot:x", botStartedAt, false, handledIds);
            awaitSummary(summaries, "mxc://example.org/live1");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    liveTimeline, "!export:x", "@bot:x", botStartedAt, false, handledIds);
            Thread.sleep(150);
            assertTrue(postedReplies.isEmpty());

            // 5. !captions on works in the export room and enables replies for new images.
            JsonNode captionsCommand = mapper.readTree("{\"events\":["
                    + textEventLine(mapper, "$captionsCmd", botStartedAt + 1500, "@alice:x", "!captions on")
                    + "]}");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    captionsCommand, "!export:x", "@bot:x", botStartedAt, false, handledIds);
            assertEquals(ImageCaptionReplyService.Mode.ON, replyService.mode());
            awaitCondition(() -> !postedReplies.isEmpty(), "caption command response not sent");
            JsonNode confirmation = mapper.readTree(postedReplies.get(0));
            assertEquals("m.notice", confirmation.path("msgtype").asText());
            assertEquals("`@alice:x` turned `!captions on`", confirmation.path("body").asText());
            postedReplies.clear();

            JsonNode noticeCommand = mapper.readTree("{\"events\":["
                    + noticeEventLine(mapper, "$noticeCmd", botStartedAt + 1750, "@bob:x", "!captions off")
                    + "]}");
            MatrixRobobot.processExportRoomTimeline(historyManager, imageCache, dispatcher, "!export:x",
                    noticeCommand, "!export:x", "@bot:x", botStartedAt, false, handledIds);
            assertEquals(ImageCaptionReplyService.Mode.ON, replyService.mode());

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

    @Test
    void redactionDeletesOnlyUnsummarizedImagesFromOtherUsers() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpClient http = HttpClient.newHttpClient();
        String baseUrl = "http://127.0.0.1:1";
        Path dir = Files.createTempDirectory("robobot-redaction-");
        Path images = dir.resolve("images");
        Files.createDirectories(images.resolve("_room_x"));
        for (String name : List.of("_img1.png", "_img2.png", "_img3.png", "_text1.png")) {
            Files.write(images.resolve("_room_x").resolve(name), new byte[] { (byte) 0x89, 'P', 'N', 'G' });
        }
        Path store = dir.resolve("image-summaries.json");
        Files.writeString(store, "{\"mxc://example.org/img2.png\":"
                + "{\"text\":\"summary\",\"model\":\"test\",\"ts\":1}}");
        ImageSummaryService summaries = new ImageSummaryService(http, mapper, List.of(), store);
        try {
            RoomHistoryManager historyManager = new RoomHistoryManager(http, mapper, baseUrl, "token",
                    dir.resolve("matrix-export-room.jsonl"));
            historyManager.setSyncedExportRoomId("!room:x");
            historyManager.recordSyncedExportEvents("!room:x", mapper.readTree("["
                    + "{\"type\":\"m.room.message\",\"event_id\":\"$img1\",\"sender\":\"@author:x\","
                    + "\"content\":{\"msgtype\":\"m.image\",\"body\":\"a.png\","
                    + "\"url\":\"mxc://example.org/img1.png\"}},"
                    + "{\"type\":\"m.room.message\",\"event_id\":\"$img2\",\"sender\":\"@author:x\","
                    + "\"content\":{\"msgtype\":\"m.image\",\"body\":\"b.png\","
                    + "\"url\":\"mxc://example.org/img2.png\"}},"
                    + "{\"type\":\"m.room.message\",\"event_id\":\"$img3\",\"sender\":\"@author:x\","
                    + "\"content\":{\"msgtype\":\"m.image\",\"body\":\"c.png\","
                    + "\"url\":\"mxc://example.org/img3.png\"}},"
                    + "{\"type\":\"m.room.message\",\"event_id\":\"$text1\",\"sender\":\"@author:x\","
                    + "\"content\":{\"msgtype\":\"m.text\",\"body\":\"hello\"}}"
                    + "]"));
            MatrixImageCache cache = new MatrixImageCache(http, baseUrl, "token", images);
            cache.setSummaryService(summaries);

            MatrixRobobot.handleImageRedaction(historyManager, cache, "!room:x",
                    mapper.readTree("{\"type\":\"m.room.redaction\",\"sender\":\"@author:x\","
                            + "\"redacts\":\"$img1\"}"));
            assertTrue(Files.exists(images.resolve("_room_x/_img1.png")));

            MatrixRobobot.handleImageRedaction(historyManager, cache, "!room:x",
                    mapper.readTree("{\"type\":\"m.room.redaction\",\"sender\":\"@mod:x\","
                            + "\"redacts\":\"$img1\"}"));
            assertFalse(Files.exists(images.resolve("_room_x/_img1.png")));

            MatrixRobobot.handleImageRedaction(historyManager, cache, "!room:x",
                    mapper.readTree("{\"type\":\"m.room.redaction\",\"sender\":\"@mod:x\","
                            + "\"content\":{\"redacts\":\"$img2\"}}"));
            assertFalse(Files.exists(images.resolve("_room_x/_img2.png")));
            assertNull(summaries.summaryFor("mxc://example.org/img2.png"));

            MatrixRobobot.handleImageRedaction(historyManager, cache, "!room:x",
                    mapper.readTree("{\"type\":\"m.room.redaction\",\"sender\":\"@mod:x\","
                            + "\"content\":{\"redacts\":\"$img3\"}}"));
            assertFalse(Files.exists(images.resolve("_room_x/_img3.png")));

            MatrixRobobot.handleImageRedaction(historyManager, cache, "!room:x",
                    mapper.readTree("{\"type\":\"m.room.redaction\",\"sender\":\"@mod:x\","
                            + "\"redacts\":\"$text1\"}"));
            assertTrue(Files.exists(images.resolve("_room_x/_text1.png")));
        } finally {
            summaries.shutdown();
        }
    }

    @Test
    void redactionResolvesImageUrlFromEventIndexWhenTargetIsStripped() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpClient http = HttpClient.newHttpClient();
        String baseUrl = "http://127.0.0.1:1";
        Path dir = Files.createTempDirectory("robobot-redaction-index-");
        Path images = dir.resolve("images");
        Files.createDirectories(images.resolve("_room_x"));
        Files.write(images.resolve("_room_x/_uncaptioned.png"), new byte[] { (byte) 0x89, 'P', 'N', 'G' });
        Files.write(images.resolve("_room_x/_guessed.png"), new byte[] { (byte) 0x89, 'P', 'N', 'G' });
        ImageSummaryService summaries = new ImageSummaryService(http, mapper, List.of(),
                dir.resolve("image-summaries.json"));
        try {
            summaries.putSummary("mxc://example.org/guessed.png", "A guess.", "test:m");
            summaries.recordEventImage("!room:x", "$uncaptioned", "mxc://example.org/uncaptioned.png");
            summaries.recordEventImage("!room:x", "$guessed", "mxc://example.org/guessed.png");
            RoomHistoryManager historyManager = new RoomHistoryManager(http, mapper, baseUrl, "token",
                    dir.resolve("matrix-export-room.jsonl"));
            historyManager.setSyncedExportRoomId("!room:x");
            historyManager.recordSyncedExportEvents("!room:x", mapper.readTree("["
                    + "{\"type\":\"m.room.message\",\"event_id\":\"$uncaptioned\",\"sender\":\"@author:x\",\"content\":{}},"
                    + "{\"type\":\"m.room.message\",\"event_id\":\"$guessed\",\"sender\":\"@author:x\",\"content\":{}}"
                    + "]"));
            MatrixImageCache cache = new MatrixImageCache(http, baseUrl, "token", images);
            cache.setSummaryService(summaries);

            MatrixRobobot.handleImageRedaction(historyManager, cache, "!room:x",
                    mapper.readTree("{\"type\":\"m.room.redaction\",\"sender\":\"@mod:x\","
                            + "\"redacts\":\"$uncaptioned\"}"));
            assertFalse(Files.exists(images.resolve("_room_x/_uncaptioned.png")));

            MatrixRobobot.handleImageRedaction(historyManager, cache, "!room:x",
                    mapper.readTree("{\"type\":\"m.room.redaction\",\"sender\":\"@mod:x\","
                            + "\"redacts\":\"$guessed\"}"));
            assertFalse(Files.exists(images.resolve("_room_x/_guessed.png")));
            assertNull(summaries.summaryFor("mxc://example.org/guessed.png"));
        } finally {
            summaries.shutdown();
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

    private static String noticeEventLine(ObjectMapper mapper, String eventId, long ts, String sender, String body)
            throws Exception {
        return mapper.writeValueAsString(java.util.Map.of(
                "type", "m.room.message",
                "event_id", eventId,
                "origin_server_ts", ts,
                "sender", sender,
                "content", java.util.Map.of("msgtype", "m.notice", "body", body)));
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
