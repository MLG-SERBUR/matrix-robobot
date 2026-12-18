package com.robomwm.ai.matrixrobobot;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Background one-sentence image summaries via vision providers, persisted by
 * mxc URL outside the image cache so they survive cache pruning and later
 * refetch. Own single-thread queue: captioning must not block user requests.
 * Targets come from config (`provider:model` list); each photo tries targets
 * in order, falling through on failure.
 */
public final class ImageSummaryService {

    /** One provider+model endpoint. All registered providers speak OpenAI-compatible chat completions. */
    public record Target(String provider, String url, String apiKey, String model, Map<String, String> headers) {
        public Target(String provider, String url, String apiKey, String model) {
            this(provider, url, apiKey, model, Map.of());
        }

        public String label() {
            return provider + ":" + model;
        }
    }

    private static final Map<String, String> PROVIDER_URLS = Map.ofEntries(
            Map.entry("groq", "https://api.groq.com/openai/v1/chat/completions"),
            Map.entry("ollama-cloud", "https://ollama.com/v1/chat/completions"),
            Map.entry("openrouter", "https://openrouter.ai/api/v1/chat/completions"),
            Map.entry("gemini", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"),
            Map.entry("mistral", "https://api.mistral.ai/v1/chat/completions"),
            Map.entry("zai", "https://api.z.ai/api/paas/v4/chat/completions"),
            Map.entry("samba-nova", "https://api.sambanova.ai/v1/chat/completions"));

    /** Resolves a config provider name to an endpoint, or null when unknown or keyless. */
    public static Target resolveTarget(String provider, String model, String apiKey) {
        if (provider == null || model == null || model.isBlank() || apiKey == null || apiKey.isBlank()) return null;
        String name = provider.trim().toLowerCase(Locale.ROOT);
        String url = PROVIDER_URLS.get(name);
        if (url == null) return null;
        Map<String, String> headers = "openrouter".equals(name)
                ? Map.of("HTTP-Referer", "https://github.com/MLG-SERBUR/matrix-robobot", "X-Title", "Matrix Robobot")
                : Map.of();
        return new Target(name, url, apiKey, model.trim(), headers);
    }

    static final String SYSTEM_PROMPT =
            "Output only a short image caption answering 'what is this?'. "
                    + "Style: terse, fragments OK, short synonyms. "
                    + "Technical substance exact. Only fluff die. "
                    + "Drop articles, filler (just/really/basically), pleasantries, hedging.";
    static final String USER_PROMPT =
            "Caption this image as a short chat reply to 'what is this?'. "
                    + "One noun phrase, not a sentence. Main subject first. "
                    + "Add one detail only when the subject would be unclear without it. "
                    + "Photo: the object or action. Screenshot: app plus screen or key text. "
                    + "Visible content only; do not invent text or context. "
                    + "Stop after the subject.";
    static final int MAX_ATTEMPTS = 5;
    static final int MAX_SUMMARY_WORDS = 100;

    private static final Pattern TRY_AGAIN_PATTERN =
            Pattern.compile("try again in\\s*([0-9]+(?:\\.[0-9]+)?)\\s*s", Pattern.CASE_INSENSITIVE);
    private static final Pattern THINK_PATTERN = Pattern.compile("(?s)<think>.*?(?:</think>|$)");
    private static final List<String> RATE_LIMIT_HEADERS = List.of(
            "retry-after",
            "x-ratelimit-limit-requests",
            "x-ratelimit-remaining-requests",
            "x-ratelimit-reset-requests",
            "x-ratelimit-limit-tokens",
            "x-ratelimit-remaining-tokens",
            "x-ratelimit-reset-tokens");

    private final HttpClient client;
    private final ObjectMapper mapper;
    private final List<Target> targets;
    private final Path storeFile;
    private final Path eventIndexFile;
    private final Map<String, String> summaries = new ConcurrentHashMap<>();
    private final Map<String, String> eventImages = new ConcurrentHashMap<>();
    private final Map<String, String> labels = new ConcurrentHashMap<>();
    private final Map<String, Long> timestamps = new ConcurrentHashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final Map<String, List<Consumer<String>>> pendingCaptions = new LinkedHashMap<>();
    private final Object pendingCaptionsLock = new Object();
    private final Object summaryLock = new Object();
    private final Set<String> deletedMxc = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        private final AtomicInteger nextId = new AtomicInteger();

        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "image-summary-" + nextId.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    });

    public ImageSummaryService(HttpClient client, ObjectMapper mapper, List<Target> targets, Path storeFile) {
        this.client = client;
        this.mapper = mapper;
        this.targets = targets == null ? List.of() : List.copyOf(targets);
        this.storeFile = storeFile;
        this.eventIndexFile = storeFile == null ? null : storeFile.resolveSibling("image-event-index.json");
        loadStore();
        loadEventIndex();
    }

    void shutdown() {
        executor.shutdownNow();
    }

    public String summaryFor(String mxcUrl) {
        return mxcUrl == null ? null : summaries.get(mxcUrl);
    }

    boolean hasSummary(String mxcUrl) {
        return mxcUrl != null && summaries.containsKey(mxcUrl);
    }

    int storedCount() {
        return summaries.size();
    }

    public void recordEventImage(String roomId, String eventId, String mxcUrl) {
        if (roomId == null || roomId.isBlank() || eventId == null || eventId.isBlank()
                || mxcUrl == null || !mxcUrl.startsWith("mxc://")) return;
        if (eventImages.putIfAbsent(eventKey(roomId, eventId), mxcUrl) == null) saveEventIndex();
    }

    public String mxcUrlForEvent(String roomId, String eventId) {
        if (roomId == null || eventId == null) return null;
        return eventImages.get(eventKey(roomId, eventId));
    }

    public String guessForEvent(String roomId, String eventId) {
        String mxcUrl = mxcUrlForEvent(roomId, eventId);
        return mxcUrl == null ? null : summaryFor(mxcUrl);
    }

    private static String eventKey(String roomId, String eventId) {
        return roomId + "\0" + eventId;
    }

    /** Queues an image summary. Returns false when skipped or already queued. */
    public boolean enqueue(String mxcUrl, Path imageFile) {
        return enqueue(mxcUrl, imageFile, null);
    }

    public boolean enqueue(String mxcUrl, Path imageFile, Consumer<String> onCaption) {
        if (mxcUrl == null || mxcUrl.isBlank()) return false;
        synchronized (summaryLock) {
            if (deletedMxc.contains(mxcUrl)) return false;
            String existing = summaries.get(mxcUrl);
            if (existing != null) {
                notifyCaption(onCaption, existing);
                return false;
            }
            if (imageFile == null || targets.isEmpty()) return false;
            synchronized (pendingCaptionsLock) {
                if (onCaption != null) {
                    pendingCaptions.computeIfAbsent(mxcUrl, ignored -> new ArrayList<>()).add(onCaption);
                }
                if (!inFlight.add(mxcUrl)) return false;
                try {
                    executor.execute(() -> {
                        try {
                            describeAndStore(mxcUrl, imageFile);
                        } finally {
                            synchronized (pendingCaptionsLock) {
                                inFlight.remove(mxcUrl);
                                if (!summaries.containsKey(mxcUrl)) pendingCaptions.remove(mxcUrl);
                            }
                        }
                    });
                    return true;
                } catch (RejectedExecutionException e) {
                    inFlight.remove(mxcUrl);
                    pendingCaptions.remove(mxcUrl);
                    return false;
                }
            }
        }
    }

    private void describeAndStore(String mxcUrl, Path imageFile) {
        byte[] bytes;
        try {
            if (!Files.isRegularFile(imageFile)) return;
            bytes = Files.readAllBytes(imageFile);
        } catch (IOException e) {
            System.err.println("ImageGuess: could not read " + imageFile + ": " + e.getMessage());
            return;
        }
        if (bytes.length == 0) return;

        String dataUrl = "data:" + mimeFor(imageFile, bytes) + ";base64,"
                + Base64.getEncoder().encodeToString(bytes);
        for (Target target : targets) {
            String text = describeWithTarget(target, mxcUrl, dataUrl);
            if (text != null && !text.isEmpty()) {
                putSummary(mxcUrl, text, target.label());
                System.out.println("ImageGuess: described " + mxcUrl + " via " + target.label() + ": " + text);
                return;
            }
        }
        System.err.println("ImageGuess: all targets failed for " + mxcUrl);
    }

    private String describeWithTarget(Target target, String mxcUrl, String dataUrl) {
        String jsonPayload;
        try {
            jsonPayload = mapper.writeValueAsString(buildPayload(target, dataUrl));
        } catch (IOException e) {
            System.err.println("ImageGuess: could not build payload for " + target.label() + ": " + e.getMessage());
            return null;
        }

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            HttpResponse<String> response;
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder()
                        .uri(URI.create(target.url()))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + target.apiKey())
                        .timeout(Duration.ofSeconds(60))
                        .POST(HttpRequest.BodyPublishers.ofString(jsonPayload));
                target.headers().forEach(builder::header);
                response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (IOException e) {
                if (attempt >= MAX_ATTEMPTS || !sleep(defaultBackoff(attempt))) return null;
                continue;
            }

            if (response.statusCode() == 200) {
                String text = cleanSummary(extractContent(response.body()));
                if (text != null && !text.isEmpty()) return text;
                if (attempt >= MAX_ATTEMPTS || !sleep(defaultBackoff(attempt))) return null;
                continue;
            }

            if (!isRetryableStatus(response.statusCode())) {
                System.err.println("ImageGuess: " + target.label() + " dropping " + mxcUrl
                        + ", HTTP " + response.statusCode()
                        + failureDetails(response.headers().map(), response.body()));
                return null;
            }
            if (attempt >= MAX_ATTEMPTS) {
                System.err.println("ImageGuess: " + target.label() + " giving up on " + mxcUrl
                        + " after " + attempt + " attempts, HTTP " + response.statusCode()
                        + failureDetails(response.headers().map(), response.body()));
                return null;
            }
            String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
            Duration wait = retryWait(retryAfter, response.body(), attempt);
            System.out.println("ImageGuess: " + target.label() + " HTTP " + response.statusCode() + " for "
                    + mxcUrl + ", retrying in " + wait.getSeconds() + "s (attempt " + (attempt + 1) + ")"
                    + failureDetails(response.headers().map(), response.body()));
            if (!sleep(wait)) return null;
        }
        return null;
    }

    private String extractContent(String body) {
        try {
            JsonNode root = mapper.readTree(body);
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            return content.isTextual() ? content.asText(null) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean sleep(Duration duration) {
        if (duration == null || duration.isZero() || duration.isNegative()) return true;
        try {
            Thread.sleep(duration.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    void putSummary(String mxcUrl, String text, String label) {
        if (mxcUrl == null) return;
        synchronized (summaryLock) {
            if (deletedMxc.contains(mxcUrl)) return;
            summaries.put(mxcUrl, text);
            if (label != null) labels.put(mxcUrl, label);
            timestamps.putIfAbsent(mxcUrl, System.currentTimeMillis());
            saveStore();
            List<Consumer<String>> callbacks;
            synchronized (pendingCaptionsLock) {
                callbacks = pendingCaptions.remove(mxcUrl);
            }
            if (callbacks != null) callbacks.forEach(callback -> notifyCaption(callback, text));
        }
    }

    public boolean deleteSummary(String mxcUrl) {
        if (mxcUrl == null || mxcUrl.isBlank()) return false;
        synchronized (summaryLock) {
            deletedMxc.add(mxcUrl);
            boolean removed = summaries.remove(mxcUrl) != null;
            removed |= labels.remove(mxcUrl) != null;
            removed |= timestamps.remove(mxcUrl) != null;
            synchronized (pendingCaptionsLock) {
                removed |= pendingCaptions.remove(mxcUrl) != null;
            }
            if (removed) saveStore();
            return removed;
        }
    }

    private static void notifyCaption(Consumer<String> callback, String text) {
        if (callback == null) return;
        try {
            callback.accept(text);
        } catch (RuntimeException e) {
            System.err.println("ImageGuess: caption callback failed: " + e.getMessage());
        }
    }

    // --- Provider payload, retry policy, cleaning (pure helpers, unit-tested) ---

    static Map<String, Object> buildPayload(Target target, String dataUrl) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", target.model());
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("role", "user");
        user.put("content", List.of(
                Map.of("type", "text", "text", USER_PROMPT),
                Map.of("type", "image_url", "image_url", Map.of("url", dataUrl))));
        messages.add(user);
        payload.put("messages", messages);
        payload.put("stream", false);
        payload.put("temperature", 0.0);
        // Groq-specific thinking control; other providers may reject unknown fields.
        if ("groq".equals(target.provider()) && AIService.isGroqQwenModel(target.model())) {
            AIService.applyGroqQwenNonThinkingDefaults(payload);
        }
        return payload;
    }

    static boolean isRetryableStatus(int status) {
        return status == 429 || status >= 500;
    }

    /** Wait before the next attempt: the API's own delay when it gives one, else backoff. */
    static Duration retryWait(String retryAfterHeader, String body, int attempt) {
        long retryAfter = parseRetryAfterSeconds(retryAfterHeader, body);
        if (retryAfter >= 0) {
            return Duration.ofSeconds(Math.min(retryAfter, 300));
        }
        return defaultBackoff(attempt);
    }

    static Duration defaultBackoff(int attempt) {
        long seconds = 5;
        for (int i = 1; i < attempt; i++) seconds *= 3;
        return Duration.ofSeconds(Math.min(seconds, 120));
    }

    /** Seconds from a Retry-After header (delta-seconds or HTTP-date) or a Groq-style body, or -1. */
    static long parseRetryAfterSeconds(String retryAfterHeader, String body) {
        if (retryAfterHeader != null && !retryAfterHeader.isBlank()) {
            String value = retryAfterHeader.trim();
            try {
                return Math.max(0, Math.round(Double.parseDouble(value)));
            } catch (NumberFormatException ignored) {
                try {
                    Instant when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                    return Math.max(0, Duration.between(Instant.now(), when).getSeconds());
                } catch (Exception ignored2) {
                    // fall through to the body
                }
            }
        }
        if (body != null) {
            Matcher matcher = TRY_AGAIN_PATTERN.matcher(body);
            if (matcher.find()) {
                return Math.max(0, (long) Math.ceil(Double.parseDouble(matcher.group(1))));
            }
        }
        return -1;
    }

    static String cleanSummary(String raw) {
        if (raw == null) return null;
        String text = raw.strip();
        java.util.regex.Matcher think = THINK_PATTERN.matcher(text);
        if (think.find()) {
            System.out.println("ImageGuess: stripped thinking from image guess: " + truncate(text, 200));
            text = think.replaceAll(" ").replaceAll("\\s+", " ").trim();
        }
        String[] words = text.split("\\s+");
        if (words.length > MAX_SUMMARY_WORDS) {
            return String.join(" ", java.util.Arrays.copyOf(words, MAX_SUMMARY_WORDS));
        }
        return text;
    }

    static String mimeFor(Path path, byte[] bytes) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".gif")) return "image/gif";
        if (name.endsWith(".webp")) return "image/webp";
        if (bytes.length >= 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return "image/png";
        }
        if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8) return "image/jpeg";
        if (bytes.length >= 6 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F') return "image/gif";
        if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[8] == 'W' && bytes[9] == 'E') {
            return "image/webp";
        }
        return "image/png";
    }

    // --- Persistent store: data/image-summaries.json, outside the pruned image cache ---

    private void loadEventIndex() {
        if (eventIndexFile == null || !Files.isRegularFile(eventIndexFile)) return;
        try {
            JsonNode root = mapper.readTree(eventIndexFile.toFile());
            if (!root.isObject()) return;
            root.fields().forEachRemaining(entry -> {
                if (entry.getValue().isTextual()) eventImages.put(entry.getKey(), entry.getValue().asText());
            });
            System.out.println("ImageGuess: loaded " + eventImages.size() + " image event URLs from " + eventIndexFile);
        } catch (IOException e) {
            System.err.println("ImageGuess: could not load " + eventIndexFile + ", starting fresh: " + e.getMessage());
        }
    }

    private synchronized void saveEventIndex() {
        if (eventIndexFile == null) return;
        try {
            if (eventIndexFile.getParent() != null) Files.createDirectories(eventIndexFile.getParent());
            ObjectNode root = mapper.createObjectNode();
            eventImages.forEach(root::put);
            Path tmp = eventIndexFile.resolveSibling(eventIndexFile.getFileName() + ".tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
            try {
                Files.move(tmp, eventIndexFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, eventIndexFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("ImageGuess: could not save " + eventIndexFile + ": " + e.getMessage());
        }
    }

    private void loadStore() {
        if (storeFile == null || !Files.isRegularFile(storeFile)) return;
        try {
            JsonNode root = mapper.readTree(storeFile.toFile());
            if (!root.isObject()) return;
            root.fields().forEachRemaining(entry -> {
                JsonNode value = entry.getValue();
                String text = value.isTextual() ? value.asText(null) : value.path("text").asText(null);
                if (text != null && !text.isBlank()) {
                    summaries.put(entry.getKey(), text);
                    String label = value.isObject() ? value.path("model").asText(null) : null;
                    if (label != null && !label.isBlank()) labels.put(entry.getKey(), label);
                    long ts = value.isObject() ? value.path("ts").asLong(0L) : 0L;
                    timestamps.put(entry.getKey(), ts > 0 ? ts : System.currentTimeMillis());
                }
            });
            System.out.println("ImageGuess: loaded " + summaries.size() + " image guesses from " + storeFile);
        } catch (IOException e) {
            System.err.println("ImageGuess: could not load " + storeFile + ", starting fresh: " + e.getMessage());
        }
    }

    private synchronized void saveStore() {
        if (storeFile == null) return;
        try {
            if (storeFile.getParent() != null) Files.createDirectories(storeFile.getParent());
            ObjectNode root = mapper.createObjectNode();
            String fallbackLabel = targets.isEmpty() ? "unknown" : targets.get(0).label();
            for (Map.Entry<String, String> entry : summaries.entrySet()) {
                ObjectNode value = mapper.createObjectNode();
                value.put("text", entry.getValue());
                value.put("model", labels.getOrDefault(entry.getKey(), fallbackLabel));
                value.put("ts", timestamps.getOrDefault(entry.getKey(), System.currentTimeMillis()));
                root.set(entry.getKey(), value);
            }
            Path tmp = storeFile.resolveSibling(storeFile.getFileName() + ".tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
            try {
                Files.move(tmp, storeFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, storeFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("ImageGuess: could not save " + storeFile + ": " + e.getMessage());
        }
    }

    /** Rate-limit headers and the provider error body, for telling TPD from TPM in logs. */
    static String failureDetails(Map<String, List<String>> headers, String body) {
        StringBuilder rateLimits = new StringBuilder();
        if (headers != null) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                String name = entry.getKey() == null ? "" : entry.getKey().toLowerCase(Locale.ROOT);
                List<String> values = entry.getValue();
                if (!RATE_LIMIT_HEADERS.contains(name) || values == null || values.isEmpty()) continue;
                String value = String.join("|", values);
                if (value.isBlank()) continue;
                if (rateLimits.length() > 0) rateLimits.append(", ");
                rateLimits.append(name).append('=').append(value);
            }
        }
        String prefix = rateLimits.isEmpty() ? "" : " [rate-limit: " + rateLimits + "]";
        return prefix + " [body: " + truncate(body, 600) + "]";
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max);
    }
}
