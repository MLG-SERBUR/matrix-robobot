package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class MatrixImageCacheTest {

    @Test
    void prefetchFallsBackToDownloadWhenThumbnailMissing() throws Exception {
        // >5 MB on purpose: full-size downloads legitimately exceed old thumbnail cap.
        byte[] png = new byte[6 * 1024 * 1024];
        byte[] magic = new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n' };
        System.arraycopy(magic, 0, png, 0, magic.length);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_matrix/client/v1/media/", exchange -> {
            byte[] body;
            int status;
            if (exchange.getRequestURI().getPath().contains("/thumbnail/")) {
                status = 400;
                body = "{\"errcode\":\"M_UNKNOWN\",\"error\":\"Cannot find any thumbnails\"}"
                        .getBytes(StandardCharsets.UTF_8);
            } else if (exchange.getRequestURI().getPath().contains("/download/")) {
                status = 200;
                body = png;
            } else {
                status = 404;
                body = new byte[0];
            }
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            Path root = Files.createTempDirectory("image-cache-");
            MatrixImageCache cache = new MatrixImageCache(HttpClient.newHttpClient(),
                    "http://127.0.0.1:" + server.getAddress().getPort(), "token", root);

            cache.prefetch("!room:x", "$ev1", "mxc://example.org/media1", false);
            String placeholder = awaitCached(cache, "!room:x", "$ev1", "mxc://example.org/media1");

            assertTrue(placeholder.startsWith("[image file="), placeholder);
            try (var stream = Files.walk(root)) {
                List<Path> files = stream.filter(Files::isRegularFile).toList();
                assertEquals(1, files.size());
                assertEquals((byte) 0x89, Files.readAllBytes(files.get(0))[0]);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void placeholderDoesNotDownloadWhenUncached() throws Exception {
        Path root = Files.createTempDirectory("image-cache-miss-");
        MatrixImageCache cache = new MatrixImageCache(HttpClient.newHttpClient(),
                "http://127.0.0.1:1", "token", root);

        assertNull(cache.placeholder("!room:x", "$ev1", "mxc://example.org/media1"));
        try (var stream = Files.walk(root)) {
            assertEquals(0, stream.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void prefetchRecordsEventImageMapping() throws Exception {
        byte[] png = new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2, 3 };
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_matrix/client/v1/media/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
        server.start();
        Path dir = Files.createTempDirectory("image-event-index-");
        ImageSummaryService summaries = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                List.of(), dir.resolve("image-summaries.json"));
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            MatrixImageCache cache = new MatrixImageCache(HttpClient.newHttpClient(), baseUrl, "token",
                    dir.resolve("images"));
            cache.setSummaryService(summaries);
            cache.prefetch("!room:x", "$img", "@user:x", System.currentTimeMillis(),
                    "mxc://example.org/img.png", false);
            assertEquals("mxc://example.org/img.png", cache.imageUrlForEvent("!room:x", "$img"));
        } finally {
            summaries.shutdown();
            server.stop(0);
        }
    }

    @Test
    void prefetchCanSummarizeWithoutPostingAndReplyForEligibleImages() throws Exception {
        byte[] png = new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2, 3 };
        AtomicInteger summaryHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_matrix/client/v1/media/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
        server.createContext("/summary", exchange -> {
            summaryHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"A test image.\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        Path dir = Files.createTempDirectory("image-summary-cache-");
        ImageSummaryService summaries = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                List.of(new ImageSummaryService.Target("test",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/summary", "key", "m")),
                dir.resolve("image-summaries.json"));
        try {
            MatrixImageCache cache = new MatrixImageCache(HttpClient.newHttpClient(),
                    "http://127.0.0.1:" + server.getAddress().getPort(), "token", dir.resolve("images"));
            cache.setSummaryService(summaries);
            List<String> replies = new CopyOnWriteArrayList<>();
            cache.setCaptionListener((roomId, eventId, caption) ->
                    replies.add(roomId + "|" + eventId + "|" + caption));

            cache.prefetch("!room:x", "$ev1", "mxc://example.org/media1", false);
            String summary = null;
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && summary == null) {
                summary = cache.summaryFor("mxc://example.org/media1");
                if (summary == null) Thread.sleep(50);
            }
            assertEquals("A test image.", summary);
            assertTrue(replies.isEmpty());
            assertEquals(1, summaryHits.get());

            cache.prefetch("!room:x", "$ev2", "mxc://example.org/media1", true);
            awaitCondition(() -> replies.size() == 1, "caption reply not delivered");
            assertEquals(List.of("!room:x|$ev2|A test image."), replies);
            cache.prefetch("!room:x", "$ev3", "mxc://example.org/media1");
            assertEquals(List.of("!room:x|$ev2|A test image."), replies);
            cache.placeholder("!room:x", "$ev1", "mxc://example.org/media1");
            Thread.sleep(300);
            assertEquals(1, summaryHits.get());
        } finally {
            summaries.shutdown();
            server.stop(0);
        }
    }

    @Test
    void prefetchSkipsBurstAfterThreeImagesFromSameSender() throws Exception {
        byte[] png = new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2, 3 };
        AtomicInteger summaryHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_matrix/client/v1/media/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
        server.createContext("/summary", exchange -> {
            summaryHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"A burst image.\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        Path dir = Files.createTempDirectory("image-burst-cache-");
        ImageSummaryService summaries = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                List.of(new ImageSummaryService.Target("test",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/summary", "key", "m")),
                dir.resolve("image-summaries.json"));
        try {
            MatrixImageCache cache = new MatrixImageCache(HttpClient.newHttpClient(),
                    "http://127.0.0.1:" + server.getAddress().getPort(), "token", dir.resolve("images"));
            cache.setSummaryService(summaries);
            long start = 1_000_000L;
            for (int i = 0; i < 5; i++) {
                cache.prefetch("!room:x", "$burst" + i, "@alice:x", start + i,
                        "mxc://example.org/burst" + i, false);
            }
            for (int i = 0; i < 3; i++) {
                awaitSummary(cache, "mxc://example.org/burst" + i);
            }
            awaitCached(cache, "!room:x", "$burst3", "mxc://example.org/burst3");
            awaitCached(cache, "!room:x", "$burst4", "mxc://example.org/burst4");
            Thread.sleep(300);
            assertEquals(null, cache.summaryFor("mxc://example.org/burst3"));
            assertEquals(null, cache.summaryFor("mxc://example.org/burst4"));
            assertEquals(3, summaryHits.get());

            cache.prefetch("!room:x", "$other", "@bob:x", start + 10, "mxc://example.org/other", false);
            awaitSummary(cache, "mxc://example.org/other");
            assertEquals(4, summaryHits.get());
        } finally {
            summaries.shutdown();
            server.stop(0);
        }
    }

    @Test
    void deleteCachedIfUnsummarizedDeletesOnlyUncaptionedImages() throws Exception {
        byte[] png = new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2, 3 };
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_matrix/client/v1/media/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
        server.createContext("/summary", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"A test image.\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        Path dir = Files.createTempDirectory("image-redaction-");
        ImageSummaryService summaries = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                List.of(new ImageSummaryService.Target("test",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/summary", "key", "m")),
                dir.resolve("image-summaries.json"));
        try {
            MatrixImageCache uncaptioned = new MatrixImageCache(HttpClient.newHttpClient(),
                    "http://127.0.0.1:" + server.getAddress().getPort(), "token", dir.resolve("uncaptioned"));
            uncaptioned.prefetch("!room:x", "$uncaptioned", "mxc://example.org/uncaptioned", false);
            awaitCached(uncaptioned, "!room:x", "$uncaptioned", "mxc://example.org/uncaptioned");
            assertTrue(uncaptioned.deleteCachedIfUnsummarized("!room:x", "$uncaptioned",
                    "mxc://example.org/uncaptioned"));
            assertNull(uncaptioned.placeholder("!room:x", "$uncaptioned", "mxc://example.org/uncaptioned"));

            MatrixImageCache captioned = new MatrixImageCache(HttpClient.newHttpClient(),
                    "http://127.0.0.1:" + server.getAddress().getPort(), "token", dir.resolve("captioned"));
            captioned.setSummaryService(summaries);
            captioned.prefetch("!room:x", "$captioned", "mxc://example.org/captioned", false);
            awaitSummary(captioned, "mxc://example.org/captioned");
            assertFalse(captioned.deleteCachedIfUnsummarized("!room:x", "$captioned",
                    "mxc://example.org/captioned"));
            assertTrue(awaitCached(captioned, "!room:x", "$captioned", "mxc://example.org/captioned")
                    .startsWith("[image file="));
        } finally {
            summaries.shutdown();
            server.stop(0);
        }
    }

    @Test
    void deleteRedactedImageDeletesGuessAndCachedFile() throws Exception {
        byte[] png = new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2, 3 };
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_matrix/client/v1/media/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
        server.createContext("/summary", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"A test image.\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        Path dir = Files.createTempDirectory("image-redaction-delete-");
        ImageSummaryService summaries = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                List.of(new ImageSummaryService.Target("test",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/summary", "key", "m")),
                dir.resolve("image-summaries.json"));
        try {
            MatrixImageCache cache = new MatrixImageCache(HttpClient.newHttpClient(),
                    "http://127.0.0.1:" + server.getAddress().getPort(), "token", dir.resolve("cache"));
            cache.setSummaryService(summaries);
            cache.prefetch("!room:x", "$redacted", "mxc://example.org/redacted", false);
            awaitSummary(cache, "mxc://example.org/redacted");
            assertTrue(awaitCached(cache, "!room:x", "$redacted", "mxc://example.org/redacted").startsWith("[image file="));

            assertTrue(cache.deleteRedactedImage("!room:x", "$redacted", "mxc://example.org/redacted"));
            assertNull(cache.placeholder("!room:x", "$redacted", "mxc://example.org/redacted"));
            assertNull(cache.summaryFor("mxc://example.org/redacted"));
        } finally {
            summaries.shutdown();
            server.stop(0);
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, String failureMessage)
            throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(25);
        }
        throw new AssertionError(failureMessage);
    }

    private static void awaitSummary(MatrixImageCache cache, String mxcUrl) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (cache.summaryFor(mxcUrl) != null) return;
            Thread.sleep(50);
        }
        throw new AssertionError("summary never stored for " + mxcUrl);
    }

    private static String awaitCached(MatrixImageCache cache, String roomId, String eventId, String mxcUrl)
            throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            String placeholder = cache.placeholder(roomId, eventId, mxcUrl);
            if (placeholder != null) return placeholder;
            Thread.sleep(25);
        }
        throw new AssertionError("image never cached for " + eventId);
    }

    @Test
    void pruneOlderThanDeletesOnlyOldFiles() throws Exception {
        Path root = Files.createTempDirectory("image-cache-");
        Path room = Files.createDirectories(root.resolve("room"));
        Path old = Files.write(room.resolve("old.png"), new byte[] { 1 });
        Path recent = Files.write(room.resolve("new.png"), new byte[] { 2 });
        long oldTime = System.currentTimeMillis() - Duration.ofDays(15).toMillis();
        Files.setLastModifiedTime(old, FileTime.fromMillis(oldTime));

        MatrixImageCache cache = new MatrixImageCache(HttpClient.newHttpClient(), "https://x", "token", root);
        cache.pruneOlderThan(Duration.ofDays(14));

        assertFalse(Files.exists(old));
        assertTrue(Files.exists(recent));
    }

    @Test
    void pruneOlderThanToleratesMissingRoot() throws IOException {
        Path root = Path.of("no-such-image-cache-dir").toAbsolutePath();
        MatrixImageCache cache = new MatrixImageCache(HttpClient.newHttpClient(), "https://x", "token", root);
        cache.pruneOlderThan(Duration.ofDays(14)); // must not throw
    }
}
