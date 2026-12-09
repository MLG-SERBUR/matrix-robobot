package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ImageCaptionReplyServiceTest {

    @Test
    void defaultsOffAndControlsRepliesWithPersistence() throws Exception {
        Path dir = Files.createTempDirectory("caption-replies-");
        Path state = dir.resolve("enabled.txt");
        CapturingMatrixClient client = new CapturingMatrixClient();
        ImageCaptionReplyService service = new ImageCaptionReplyService(client, state);

        assertEquals(ImageCaptionReplyService.Mode.OFF, service.mode());
        assertFalse(service.isEnabled());
        service.sendCaption("!export:example.org", "$image0", "A dog on a couch.");
        assertTrue(client.replies.isEmpty());
        assertFalse(Files.exists(dir.resolve("captions.log")));

        service.handleCommand("!caption on", "!export:example.org");
        assertTrue(service.isEnabled());
        assertEquals(ImageCaptionReplyService.Mode.ON, service.mode());
        assertEquals("true", Files.readString(state));
        service.sendCaption("!export:example.org", "$image1", "A red car.");
        assertEquals(List.of("!export:example.org|$image1|A red car."), client.replies);

        service.handleCommand("!caption off", "!command:example.org");
        assertFalse(service.isEnabled());
        service.sendCaption("!export:example.org", "$image2", "A cat.");
        assertEquals(1, client.replies.size());
        assertEquals(ImageCaptionReplyService.Mode.OFF, new ImageCaptionReplyService(client, state).mode());

        Files.writeString(state, "log");
        assertEquals(ImageCaptionReplyService.Mode.OFF, new ImageCaptionReplyService(client, state).mode());

        service.handleCommand("!caption status", "!command:example.org");
        assertTrue(client.messages.get(client.messages.size() - 1).contains("disabled"));
    }

    private static final class CapturingMatrixClient extends MatrixClient {
        private final List<String> replies = new ArrayList<>();
        private final List<String> messages = new ArrayList<>();

        CapturingMatrixClient() {
            super(HttpClient.newHttpClient(), new ObjectMapper(), "https://example.org", "token");
        }

        @Override
        public String sendTextReply(String roomId, String eventId, String message) {
            replies.add(roomId + "|" + eventId + "|" + message);
            return "$reply";
        }

        @Override
        public void sendText(String roomId, String message) {
            messages.add(roomId + "|" + message);
        }
    }
}
