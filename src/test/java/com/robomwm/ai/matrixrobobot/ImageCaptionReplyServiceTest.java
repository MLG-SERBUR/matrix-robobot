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
    void defaultsToLogOnlyAndControlsModesWithPersistence() throws Exception {
        Path dir = Files.createTempDirectory("caption-replies-");
        Path state = dir.resolve("enabled.txt");
        Path logFile = dir.resolve("captions.log");
        CapturingMatrixClient client = new CapturingMatrixClient();
        ImageCaptionReplyService service = new ImageCaptionReplyService(client, state, logFile);

        assertEquals(ImageCaptionReplyService.Mode.LOG, service.mode());
        assertFalse(service.isEnabled());
        service.sendCaption("!export:example.org", "$image0", "A dog on a couch.");
        assertTrue(client.replies.isEmpty());
        List<String> logged = Files.readAllLines(logFile);
        assertEquals(1, logged.size());
        assertTrue(logged.get(0).contains("room=!export:example.org event=$image0 caption=A dog on a couch."),
                logged.get(0));

        // Bare !caption from LOG mode disables rather than turning live export-room posting on.
        service.handleCommand("!caption", "!command:example.org");
        assertEquals(ImageCaptionReplyService.Mode.OFF, service.mode());
        assertEquals("false", Files.readString(state));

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
        assertEquals(1, Files.readAllLines(logFile).size());
        assertEquals(ImageCaptionReplyService.Mode.OFF, new ImageCaptionReplyService(client, state, logFile).mode());

        service.handleCommand("!caption log", "!command:example.org");
        assertEquals(ImageCaptionReplyService.Mode.LOG, service.mode());
        assertEquals("log", Files.readString(state));
        assertEquals(ImageCaptionReplyService.Mode.LOG, new ImageCaptionReplyService(client, state, logFile).mode());
        service.sendCaption("!export:example.org", "$image3", "A blue bird.");
        assertEquals(1, client.replies.size());
        assertEquals(2, Files.readAllLines(logFile).size());

        service.handleCommand("!caption status", "!command:example.org");
        assertTrue(client.messages.get(client.messages.size() - 1).contains("log-only"));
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
