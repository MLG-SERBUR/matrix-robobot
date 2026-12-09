package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MatrixClientTest {

    @Test
    void noticeReplySuppressesMentionsAndIncludesReplyRelation() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AtomicReference<JsonNode> sent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_matrix/client/v3/rooms/", exchange -> {
            sent.set(mapper.readTree(exchange.getRequestBody()));
            byte[] body = "{\"event_id\":\"$reply\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        MatrixMessageQueue.resetInstance();
        try {
            MatrixClient client = new MatrixClient(HttpClient.newHttpClient(), mapper,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "token");

            assertEquals("$reply", client.sendNoticeReply("!room:example.org", "$image", "A caption."));
            assertEquals("m.notice", sent.get().path("msgtype").asText());
            assertEquals("$image", sent.get().path("m.relates_to").path("m.in_reply_to").path("event_id").asText());
            assertTrue(sent.get().path("m.mentions").isEmpty());
            assertEquals("A caption.", sent.get().path("body").asText());
        } finally {
            MatrixMessageQueue.resetInstance();
            server.stop(0);
        }
    }
}
