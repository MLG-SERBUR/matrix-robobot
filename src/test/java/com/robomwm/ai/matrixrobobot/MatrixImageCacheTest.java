package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

import org.junit.jupiter.api.Test;

class MatrixImageCacheTest {

    @Test
    void fallsBackToDownloadWhenThumbnailMissing() throws Exception {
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

            String placeholder = cache.placeholder("!room:x", "$ev1", "mxc://example.org/media1");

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
