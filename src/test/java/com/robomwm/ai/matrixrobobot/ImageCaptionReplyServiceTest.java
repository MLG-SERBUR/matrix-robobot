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
    void commandControlsCaptionRepliesAndPersistsState() throws Exception {
        Path state = Files.createTempDirectory("caption-replies-").resolve("enabled.txt");
        CapturingMatrixClient client = new CapturingMatrixClient();
        ImageCaptionReplyService service = new ImageCaptionReplyService(client, state);

        assertTrue(service.isEnabled());
        service.sendCaption("!export:example.org", "$image", "A dog on a couch.");
        assertEquals(List.of("!export:example.org|$image|A dog on a couch."), client.replies);

        service.handleCommand("!caption off", "!command:example.org");
        assertFalse(service.isEnabled());
        service.sendCaption("!export:example.org", "$image2", "A cat.");
        assertEquals(1, client.replies.size());
        assertFalse(new ImageCaptionReplyService(client, state).isEnabled());

        service.handleCommand("!caption on", "!export:example.org");
        assertTrue(service.isEnabled());
        assertEquals("true", Files.readString(state));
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
