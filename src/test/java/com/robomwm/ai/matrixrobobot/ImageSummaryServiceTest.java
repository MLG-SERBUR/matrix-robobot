package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

class ImageSummaryServiceTest {

    @Test
    void cleanSummaryStripsThinkingAndCapsWordCount() {
        assertEquals("A cat sleeps on a sofa. It is grey.",
                ImageSummaryService.cleanSummary("<think>weighing</think>  A cat sleeps on a sofa. It is grey."));
        assertEquals("\"A red car on a road.\"",
                ImageSummaryService.cleanSummary("\"A red car on a road.\""));
        assertEquals("Line one\n  line   two",
                ImageSummaryService.cleanSummary("Line one\n  line   two"));
    }

    @Test
    void cleanSummaryCapsWordCount() {
        String longText = "word ".repeat(105).trim();
        String cleaned = ImageSummaryService.cleanSummary(longText);
        assertEquals(ImageSummaryService.MAX_SUMMARY_WORDS, cleaned.split("\\s+").length);
        assertFalse(cleaned.endsWith(" "));
    }

    @Test
    void retryAfterPrefersApiDelayOverBackoff() {
        assertEquals(0, ImageSummaryService.parseRetryAfterSeconds("0", null));
        assertEquals(42, ImageSummaryService.parseRetryAfterSeconds("42", null));
        assertEquals(27, ImageSummaryService.parseRetryAfterSeconds(null,
                "{\"error\":{\"message\":\"Rate limit reached. Please try again in 26.42s.\"}}"));
        assertEquals(-1, ImageSummaryService.parseRetryAfterSeconds(null, "nope"));

        assertEquals(Duration.ZERO, ImageSummaryService.retryWait("0", null, 1));
        assertEquals(Duration.ofSeconds(27), ImageSummaryService.retryWait(null, "try again in 26.42s", 1));
        assertEquals(Duration.ofSeconds(5), ImageSummaryService.retryWait(null, null, 1));
        assertEquals(Duration.ofSeconds(15), ImageSummaryService.retryWait(null, null, 2));
        assertEquals(Duration.ofSeconds(120), ImageSummaryService.retryWait(null, null, 9));
    }

    @Test
    void failureDetailsCaptureRateLimitHeadersAndBody() {
        String details = ImageSummaryService.failureDetails(Map.of(
                "X-RateLimit-Remaining-Tokens", List.of("0"),
                "x-ratelimit-limit-tokens", List.of("200000"),
                "retry-after", List.of("300")),
                "{\"error\":{\"message\":\"Rate limit reached on tokens per day (TPD): Limit 200000\"}}");
        assertTrue(details.contains("retry-after=300"), details);
        assertTrue(details.contains("x-ratelimit-remaining-tokens=0"), details);
        assertTrue(details.contains("x-ratelimit-limit-tokens=200000"), details);
        assertTrue(details.contains("tokens per day (TPD)"), details);
        assertFalse(details.contains("Authorization"), details);
    }

    @Test
    void failureDetailsTruncateLongBodies() {
        String details = ImageSummaryService.failureDetails(Map.of(), "x".repeat(10_000));
        assertTrue(details.length() < 700, String.valueOf(details.length()));
    }

    @Test
    void retryableStatuses() {
        assertTrue(ImageSummaryService.isRetryableStatus(429));
        assertTrue(ImageSummaryService.isRetryableStatus(500));
        assertTrue(ImageSummaryService.isRetryableStatus(503));
        assertFalse(ImageSummaryService.isRetryableStatus(200));
        assertFalse(ImageSummaryService.isRetryableStatus(400));
        assertFalse(ImageSummaryService.isRetryableStatus(404));
    }

    @Test
    void payloadIsGroqVisionWithThinkingOff() {
        ImageSummaryService.Target groqQwen = new ImageSummaryService.Target(
                "groq", "https://api.groq.com/openai/v1/chat/completions", "k", "qwen/qwen3.8-27b");
        Map<String, Object> payload = ImageSummaryService.buildPayload(groqQwen,
                "data:image/png;base64,iVBORw0KGgo=");
        assertEquals("qwen/qwen3.8-27b", payload.get("model"));
        assertEquals("none", payload.get("reasoning_effort"));
        assertEquals(AIService.GROQ_QWEN_MAX_TOKENS, payload.get("max_tokens"));
        assertEquals(0.0, payload.get("temperature"));
        assertEquals(false, payload.get("stream"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) payload.get("messages");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) messages.get(1).get("content");
        assertEquals("text", content.get(0).get("type"));
        assertFalse(((String) content.get(0).get("text")).isBlank());
        @SuppressWarnings("unchecked")
        Map<String, Object> imageUrl = (Map<String, Object>) content.get(1).get("image_url");
        assertEquals("data:image/png;base64,iVBORw0KGgo=", imageUrl.get("url"));

        // Non-Groq targets must not receive Groq-only fields.
        Map<String, Object> ollamaPayload = ImageSummaryService.buildPayload(
                new ImageSummaryService.Target("ollama-cloud", "https://ollama.com/v1/chat/completions",
                        "k", "qwen3-vl:4b"),
                "data:image/png;base64,iVBORw0KGgo=");
        assertEquals("qwen3-vl:4b", ollamaPayload.get("model"));
        assertFalse(ollamaPayload.containsKey("max_tokens"));
        assertEquals(0.0, ollamaPayload.get("temperature"));
        assertFalse(ollamaPayload.containsKey("reasoning_effort"));
    }

    @Test
    void resolveTargetKnowsProvidersAndRejectsKeylessUnknown() {
        ImageSummaryService.Target groq = ImageSummaryService.resolveTarget("Groq", "qwen/qwen3.8-27b", "k");
        assertEquals("https://api.groq.com/openai/v1/chat/completions", groq.url());
        assertEquals("groq:qwen/qwen3.8-27b", groq.label());

        ImageSummaryService.Target openrouter = ImageSummaryService.resolveTarget("openrouter", "some/vision", "k");
        assertTrue(openrouter.headers().containsKey("HTTP-Referer"));

        assertTrue(ImageSummaryService.resolveTarget("nope", "m", "k") == null);
        assertTrue(ImageSummaryService.resolveTarget("groq", "m", "") == null);
        assertTrue(ImageSummaryService.resolveTarget("groq", "m", null) == null);
    }

    @Test
    void storeRoundTripsAcrossInstances() throws Exception {
        Path store = Files.createTempDirectory("image-summaries-").resolve("image-summaries.json");
        List<ImageSummaryService.Target> targets = List.of(new ImageSummaryService.Target(
                "groq", "https://api.groq.com/openai/v1/chat/completions", "key", "qwen/qwen3.8-27b"));
        ImageSummaryService first = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                targets, store);
        try {
            first.putSummary("mxc://example.org/abc", "A dog runs in a park.", "groq:qwen/qwen3.8-27b");
        } finally {
            first.shutdown();
        }

        ImageSummaryService second = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                targets, store);
        try {
            assertEquals("A dog runs in a park.", second.summaryFor("mxc://example.org/abc"));
            assertEquals(1, second.storedCount());
        } finally {
            second.shutdown();
        }
    }

    @Test
    void eventIndexRoundTripsAcrossInstances() throws Exception {
        Path store = Files.createTempDirectory("image-index-").resolve("image-summaries.json");
        List<ImageSummaryService.Target> targets = List.of();
        ImageSummaryService first = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                targets, store);
        try {
            first.recordEventImage("!room:x", "$img", "mxc://example.org/img.png");
        } finally {
            first.shutdown();
        }

        ImageSummaryService second = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                targets, store);
        try {
            assertEquals("mxc://example.org/img.png", second.mxcUrlForEvent("!room:x", "$img"));
            assertNull(second.mxcUrlForEvent("!room:other", "$img"));
        } finally {
            second.shutdown();
        }
    }

    @Test
    void deleteSummaryRemovesGuessAndPersists() throws Exception {
        Path store = Files.createTempDirectory("image-summary-delete-").resolve("image-summaries.json");
        ImageSummaryService first = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(), List.of(), store);
        try {
            first.putSummary("mxc://example.org/abc", "A dog runs in a park.", "test:m");
            assertTrue(first.deleteSummary("mxc://example.org/abc"));
            assertNull(first.summaryFor("mxc://example.org/abc"));
            first.putSummary("mxc://example.org/abc", "Should not resurrect.", "test:m");
            assertNull(first.summaryFor("mxc://example.org/abc"));
        } finally {
            first.shutdown();
        }

        ImageSummaryService second = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(), List.of(), store);
        try {
            assertNull(second.summaryFor("mxc://example.org/abc"));
            assertEquals(0, second.storedCount());
        } finally {
            second.shutdown();
        }
    }

    @Test
    void enqueueRetriesAfter429ThenStoresSummary() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        List<String> requestBodies = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/summary", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int status;
            byte[] body;
            if (hits.incrementAndGet() == 1) {
                status = 429;
                exchange.getResponseHeaders().set("Retry-After", "0");
                body = "{\"error\":{\"message\":\"Rate limit reached. Please try again in 26.42s.\"}}"
                        .getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                body = ("{\"choices\":[{\"message\":{\"content\":"
                        + "\"<think>hmm</think>A cat sleeps on a sofa. Extra sentence.\"}}]}")
                        .getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        Path dir = Files.createTempDirectory("image-summary-");
        Path image = dir.resolve("pic.png");
        Files.write(image, new byte[] { (byte) 0x89, 'P', 'N', 'G', 1, 2, 3 });
        ImageSummaryService service = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                List.of(new ImageSummaryService.Target("test",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/summary", "key", "m")),
                dir.resolve("image-summaries.json"));
        List<String> captions = new CopyOnWriteArrayList<>();
        try {
            assertTrue(service.enqueue("mxc://example.org/abc", image, captions::add));
            assertFalse(service.enqueue("mxc://example.org/abc", image, captions::add));
            String summary = awaitSummary(service, "mxc://example.org/abc");
            assertEquals("A cat sleeps on a sofa. Extra sentence.", summary);
            assertEquals(List.of(summary, summary), captions);
            assertEquals(2, hits.get());
            assertTrue(requestBodies.get(1).contains("data:image/png;base64,"), requestBodies.get(1));
            assertFalse(service.enqueue("mxc://example.org/abc", image));
        } finally {
            service.shutdown();
            server.stop(0);
        }
    }

    @Test
    void enqueueFallsThroughToNextTargetOnFailure() throws Exception {
        AtomicInteger badHits = new AtomicInteger();
        AtomicInteger goodHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bad", exchange -> {
            badHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":\"model not found\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/good", exchange -> {
            goodHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"A boat on a lake.\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        Path dir = Files.createTempDirectory("image-summary-fallback-");
        Path image = dir.resolve("pic.png");
        Files.write(image, new byte[] { (byte) 0x89, 'P', 'N', 'G', 1 });
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        ImageSummaryService service = new ImageSummaryService(HttpClient.newHttpClient(), new ObjectMapper(),
                List.of(new ImageSummaryService.Target("bad", base + "/bad", "key", "m1"),
                        new ImageSummaryService.Target("good", base + "/good", "key", "m2")),
                dir.resolve("image-summaries.json"));
        try {
            assertTrue(service.enqueue("mxc://example.org/xyz", image));
            assertEquals("A boat on a lake.", awaitSummary(service, "mxc://example.org/xyz"));
            assertEquals(1, badHits.get());
            assertEquals(1, goodHits.get());
        } finally {
            service.shutdown();
            server.stop(0);
        }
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
