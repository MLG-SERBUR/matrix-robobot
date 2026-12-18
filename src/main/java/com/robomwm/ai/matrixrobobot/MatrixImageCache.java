package com.robomwm.ai.matrixrobobot;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

public final class MatrixImageCache {
    @FunctionalInterface
    public interface CaptionListener {
        void onCaption(String roomId, String eventId, String caption);
    }

    // 25 MB: full-size download fallback (no thumbnail) legitimately exceeds thumbnail-sized caps.
    static final long MAX_IMAGE_SIZE = 25 * 1024 * 1024;
    static final String CACHE_ROOT = "data/matrix-images";

    private final HttpClient httpClient;
    private final String homeserverUrl;
    private final String accessToken;
    private final Path rootDir;
    private final ExecutorService prefetchExecutor = Executors.newFixedThreadPool(2, new ThreadFactory() {
        private int nextId;
        @Override
        public synchronized Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "matrix-image-prefetch-" + (++nextId));
            thread.setDaemon(true);
            return thread;
        }
    });
    private final ConcurrentHashMap<Path, CompletableFuture<Path>> pendingPrefetches = new ConcurrentHashMap<>();
    private final Set<String> redactedEvents = ConcurrentHashMap.newKeySet();
    private final ImageBurstGate burstGate = new ImageBurstGate();
    private volatile ImageSummaryService summaryService;
    private volatile CaptionListener captionListener;

    public MatrixImageCache(HttpClient httpClient, String homeserverUrl, String accessToken) {
        this(httpClient, homeserverUrl, accessToken, Path.of(CACHE_ROOT));
    }

    MatrixImageCache(HttpClient httpClient, String homeserverUrl, String accessToken, Path rootDir) {
        this.httpClient = httpClient;
        this.homeserverUrl = homeserverUrl;
        this.accessToken = accessToken;
        this.rootDir = rootDir;
    }

    public void setSummaryService(ImageSummaryService summaryService) {
        this.summaryService = summaryService;
    }

    public void setCaptionListener(CaptionListener captionListener) {
        this.captionListener = captionListener;
    }

    public String summaryFor(String imageUrl) {
        ImageSummaryService service = summaryService;
        return service == null ? null : service.summaryFor(imageUrl);
    }

    public void recordEventImage(String roomId, String eventId, String imageUrl) {
        ImageSummaryService service = summaryService;
        if (service != null) service.recordEventImage(roomId, eventId, imageUrl);
    }

    public String imageUrlForEvent(String roomId, String eventId) {
        ImageSummaryService service = summaryService;
        return service == null ? null : service.mxcUrlForEvent(roomId, eventId);
    }

    public String guessForEvent(String roomId, String eventId) {
        ImageSummaryService service = summaryService;
        return service == null ? null : service.guessForEvent(roomId, eventId);
    }

    private void enqueueSummary(String roomId, String eventId, String imageUrl, Path cachedFile,
            boolean allowCaptionReply) {
        ImageSummaryService service = summaryService;
        if (service == null) return;
        try {
            if (allowCaptionReply) {
                service.enqueue(imageUrl, cachedFile,
                        caption -> {
                            CaptionListener listener = captionListener;
                            if (listener != null) listener.onCaption(roomId, eventId, caption);
                        });
            } else {
                service.enqueue(imageUrl, cachedFile);
            }
        } catch (Exception e) {
            System.err.println("Could not queue image summary for " + imageUrl + ": " + e.getMessage());
        }
    }

    public String placeholder(String roomId, String eventId, String imageUrl) {
        try {
            Path cached = findCachedPath(roomId, eventId, imageUrl);
            if (cached == null) return null;
            Path rel = Path.of("").toAbsolutePath().relativize(cached.toAbsolutePath());
            return "[image file=" + rel.toString().replace('\\', '/') + "]";
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            System.err.println("Matrix image cache lookup failed for " + eventId + ": " + msg);
            return null;
        }
    }

    public boolean deleteCachedIfUnsummarized(String roomId, String eventId, String imageUrl) {
        ImageSummaryService service = summaryService;
        if (imageUrl != null && service != null && service.summaryFor(imageUrl) != null) return false;
        redactedEvents.add(eventKey(roomId, eventId));
        Path dir = rootDir.resolve(sanitize(roomId));
        String stem = sanitize(eventId) + ".";
        LinkedHashSet<String> extensions = new LinkedHashSet<>();
        if (imageUrl != null) extensions.add(extensionForUrl(imageUrl));
        extensions.addAll(List.of("png", "jpg", "jpeg", "gif", "webp", "img"));
        boolean deleted = false;
        for (String extension : extensions) {
            Path file = dir.resolve(stem + extension);
            deleted |= deleteFileAndTmp(file);
        }
        return deleted;
    }

    public boolean deleteRedactedImage(String roomId, String eventId, String imageUrl) {
        redactedEvents.add(eventKey(roomId, eventId));
        Path dir = rootDir.resolve(sanitize(roomId));
        String stem = sanitize(eventId) + ".";
        LinkedHashSet<String> extensions = new LinkedHashSet<>();
        if (imageUrl != null) extensions.add(extensionForUrl(imageUrl));
        extensions.addAll(List.of("png", "jpg", "jpeg", "gif", "webp", "img"));
        boolean deleted = false;
        for (String extension : extensions) {
            Path file = dir.resolve(stem + extension);
            deleted |= deleteFileAndTmp(file);
        }
        ImageSummaryService service = summaryService;
        if (imageUrl != null && service != null) {
            deleted |= service.deleteSummary(imageUrl);
        }
        return deleted;
    }

    private static boolean deleteFileAndTmp(Path file) {
        boolean deleted = false;
        try {
            deleted |= Files.deleteIfExists(file);
            Path name = file.getFileName();
            if (name != null) {
                deleted |= Files.deleteIfExists(file.resolveSibling(name + ".tmp"));
            }
        } catch (IOException e) {
            System.err.println("Could not delete cached image " + file + ": " + e.getMessage());
        }
        return deleted;
    }

    private static String eventKey(String roomId, String eventId) {
        return roomId + "\0" + eventId;
    }

    /** Starts downloading a timeline image without delaying the /sync loop. */
    public void prefetch(String roomId, String eventId, String imageUrl) {
        // History prefetches must not post replies.
        prefetch(roomId, eventId, null, 0L, imageUrl, false);
    }

    public void prefetch(String roomId, String eventId, String imageUrl, boolean allowCaptionReply) {
        prefetch(roomId, eventId, null, 0L, imageUrl, allowCaptionReply);
    }

    public void prefetch(String roomId, String eventId, String sender, long timestamp, String imageUrl,
            boolean allowCaptionReply) {
        if (roomId == null || eventId == null || imageUrl == null || !imageUrl.startsWith("mxc://")) return;
        if (redactedEvents.contains(eventKey(roomId, eventId))) return;
        recordEventImage(roomId, eventId, imageUrl);
        boolean allowSummary = burstGate.allow(roomId, eventId, sender, timestamp);
        if (!allowSummary) {
            System.out.println("ImageGuess: caching image " + eventId + " in " + roomId + " from " + sender
                    + ", skipping AI image guess: more than " + ImageBurstGate.MAX_CONSECUTIVE_IMAGES
                    + " consecutive images within 5 minutes");
        }
        try {
            Path cached = findCachedPath(roomId, eventId, imageUrl);
            if (cached != null) {
                afterImageCached(roomId, eventId, imageUrl, cached, allowSummary, allowCaptionReply);
                return;
            }
            Path key = expectedPath(roomId, eventId, imageUrl);
            CompletableFuture<Path> pending = new CompletableFuture<>();
            if (pendingPrefetches.putIfAbsent(key, pending) != null) return;
            try {
                prefetchExecutor.execute(() -> {
                    try {
                        Path downloaded = downloadAndCache(roomId, eventId, imageUrl);
                        if (redactedEvents.contains(eventKey(roomId, eventId))) {
                            Files.deleteIfExists(downloaded);
                            pending.complete(downloaded);
                            return;
                        }
                        pending.complete(downloaded);
                        afterImageCached(roomId, eventId, imageUrl, downloaded, allowSummary, allowCaptionReply);
                    } catch (Exception e) {
                        pending.completeExceptionally(e);
                    } finally {
                        pendingPrefetches.remove(key, pending);
                    }
                });
                pending.whenComplete((path, error) -> {
                    if (error != null) {
                        Throwable cause = error instanceof CompletionException ? error.getCause() : error;
                        System.err.println("Matrix image prefetch failed for " + eventId + ": " + cause.getMessage());
                    }
                });
            } catch (RuntimeException e) {
                pendingPrefetches.remove(key, pending);
                throw e;
            }
        } catch (Exception e) {
            System.err.println("Could not queue Matrix image prefetch for " + eventId + ": " + e.getMessage());
        }
    }

    private void afterImageCached(String roomId, String eventId, String imageUrl, Path cachedFile,
            boolean allowSummary, boolean allowCaptionReply) {
        if (!allowSummary) return;
        if (redactedEvents.contains(eventKey(roomId, eventId))) return;
        enqueueSummary(roomId, eventId, imageUrl, cachedFile, allowCaptionReply);
    }

    private Path downloadAndCache(String roomId, String eventId, String imageUrl) throws IOException, InterruptedException {
        String ext = extensionForUrl(imageUrl);
        Path path = expectedPath(roomId, eventId, imageUrl);

        byte[] data = downloadThumbnail(imageUrl);
        String detectedExt = extensionForBytes(data, ext);
        if (!detectedExt.equals(ext)) {
            path = rootDir.resolve(sanitize(roomId)).resolve(sanitize(eventId) + "." + detectedExt);
            if (Files.exists(path) && Files.size(path) > 0) return path;
        }
        Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.write(tmp, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        return path;
    }

    private Path findCachedPath(String roomId, String eventId, String imageUrl) throws IOException {
        Path expected = expectedPath(roomId, eventId, imageUrl);
        if (Files.exists(expected) && Files.size(expected) > 0) return expected;
        String stem = sanitize(eventId) + ".";
        for (String ext : new String[] { "png", "jpg", "gif", "webp" }) {
            Path candidate = expected.getParent().resolve(stem + ext);
            if (Files.exists(candidate) && Files.size(candidate) > 0) return candidate;
        }
        return null;
    }

    private Path expectedPath(String roomId, String eventId, String imageUrl) {
        return rootDir.resolve(sanitize(roomId)).resolve(sanitize(eventId) + "." + extensionForUrl(imageUrl));
    }

    /** Deletes cached files not modified within maxAge. Startup-only; on-demand misses re-download. */
    public void pruneOlderThan(java.time.Duration maxAge) {
        if (!Files.isDirectory(rootDir)) return;
        long cutoff = System.currentTimeMillis() - maxAge.toMillis();
        try (var stream = Files.walk(rootDir)) {
            stream.filter(Files::isRegularFile).forEach(path -> {
                try {
                    if (Files.getLastModifiedTime(path).toMillis() < cutoff) Files.deleteIfExists(path);
                } catch (IOException e) {
                    System.err.println("Could not prune cached image " + path + ": " + e.getMessage());
                }
            });
        } catch (IOException e) {
            System.err.println("Could not prune old cached images: " + e.getMessage());
        }
    }

    private byte[] downloadThumbnail(String matrixUrl) throws IOException, InterruptedException {
        if (matrixUrl == null || !matrixUrl.startsWith("mxc://")) throw new IOException("Unsupported Matrix media URL");
        String[] parts = matrixUrl.substring(6).split("/", 2);
        if (parts.length != 2) throw new IOException("Invalid mxc URL");
        String base = homeserverUrl.endsWith("/") ? homeserverUrl.substring(0, homeserverUrl.length() - 1) : homeserverUrl;
        // ponytail: thumbnail first (small); servers without one (400/404) fall back to full download.
        String[] paths = {
                "/_matrix/client/v1/media/thumbnail/" + parts[0] + "/" + parts[1] + "?width=640&height=480&method=scale",
                "/_matrix/client/v1/media/download/" + parts[0] + "/" + parts[1] };
        java.util.List<String> failures = new java.util.ArrayList<>();
        for (String path : paths) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(base + path))
                    .header("Authorization", "Bearer " + accessToken)
                    .timeout(java.time.Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                String body = response.body() == null ? "" : new String(response.body(), StandardCharsets.UTF_8).trim();
                if (body.length() > 500) body = body.substring(0, 500);
                failures.add("Matrix media returned HTTP " + response.statusCode()
                        + (body.isEmpty() ? "" : ": " + body));
                continue;
            }
            byte[] data = response.body();
            if (data == null || data.length == 0 || data.length > MAX_IMAGE_SIZE) {
                failures.add("Matrix image is empty or exceeds the size limit");
                continue;
            }
            return data;
        }
        throw new IOException(String.join("; download fallback also failed: ", failures));
    }

    static String sanitize(String value) {
        if (value == null || value.isBlank()) return "unknown";
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_') {
                out.append(c);
            } else {
                out.append('_');
            }
        }
        return out.toString();
    }

    private static String extensionForUrl(String imageUrl) {
        String lower = imageUrl == null ? "" : imageUrl.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "jpg";
        if (lower.endsWith(".gif")) return "gif";
        if (lower.endsWith(".webp")) return "webp";
        return "img";
    }

    private static String extensionForBytes(byte[] data, String fallback) {
        if (data.length >= 8 && data[0] == (byte) 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') return "png";
        if (data.length >= 3 && data[0] == (byte) 0xff && data[1] == (byte) 0xd8 && data[2] == (byte) 0xff) return "jpg";
        if (data.length >= 6 && data[0] == 'G' && data[1] == 'I' && data[2] == 'F') return "gif";
        if (data.length >= 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') return "webp";
        return "img".equals(fallback) ? "png" : fallback;
    }
}
