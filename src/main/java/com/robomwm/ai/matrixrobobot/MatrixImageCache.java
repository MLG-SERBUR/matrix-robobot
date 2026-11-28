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
import java.util.Locale;

public final class MatrixImageCache {
    static final long MAX_IMAGE_SIZE = 5 * 1024 * 1024;
    static final String CACHE_ROOT = "data/matrix-images";

    private final HttpClient httpClient;
    private final String homeserverUrl;
    private final String accessToken;
    private final Path rootDir;

    public MatrixImageCache(HttpClient httpClient, String homeserverUrl, String accessToken) {
        this(httpClient, homeserverUrl, accessToken, Path.of(CACHE_ROOT));
    }

    MatrixImageCache(HttpClient httpClient, String homeserverUrl, String accessToken, Path rootDir) {
        this.httpClient = httpClient;
        this.homeserverUrl = homeserverUrl;
        this.accessToken = accessToken;
        this.rootDir = rootDir;
    }

    public String placeholder(String roomId, String eventId, String imageUrl) {
        try {
            Path cached = ensureCached(roomId, eventId, imageUrl);
            Path rel = Path.of("").toAbsolutePath().relativize(cached.toAbsolutePath());
            return "[image file=" + rel.toString().replace('\\', '/') + "]";
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            System.err.println("Matrix image cache failed for " + eventId + ": " + msg);
            return "[image unavailable id=" + sanitize(eventId) + "]";
        }
    }

    Path ensureCached(String roomId, String eventId, String imageUrl) throws IOException, InterruptedException {
        String ext = extensionForUrl(imageUrl);
        Path path = rootDir.resolve(sanitize(roomId)).resolve(sanitize(eventId) + "." + ext);
        if (Files.exists(path) && Files.size(path) > 0) return path;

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

    private byte[] downloadThumbnail(String matrixUrl) throws IOException, InterruptedException {
        if (matrixUrl == null || !matrixUrl.startsWith("mxc://")) throw new IOException("Unsupported Matrix media URL");
        String[] parts = matrixUrl.substring(6).split("/", 2);
        if (parts.length != 2) throw new IOException("Invalid mxc URL");
        String base = homeserverUrl.endsWith("/") ? homeserverUrl.substring(0, homeserverUrl.length() - 1) : homeserverUrl;
        String url = base + "/_matrix/client/v1/media/thumbnail/" + parts[0] + "/" + parts[1]
                + "?width=640&height=480&method=scale";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Authorization", "Bearer " + accessToken)
                .timeout(java.time.Duration.ofSeconds(30))
                .GET()
                .build();
        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new IOException("Matrix media returned HTTP " + response.statusCode());
        }
        byte[] data = response.body();
        if (data == null || data.length == 0 || data.length > MAX_IMAGE_SIZE) {
            throw new IOException("Matrix image is empty or exceeds the 5 MB limit");
        }
        return data;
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
