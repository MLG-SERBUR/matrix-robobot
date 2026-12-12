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
    void persistsCommandStateAcrossRestarts() throws Exception {
        CapturingMatrixClient client = new CapturingMatrixClient();
        Path state = Files.createTempDirectory("caption-state-").resolve("enabled.json");
        ImageCaptionReplyService service = new ImageCaptionReplyService(client, state);

        assertEquals(ImageCaptionReplyService.Mode.OFF, service.mode());
        assertFalse(service.isEnabled());
        service.sendCaption("!export:example.org", "$image0", "A dog on a couch.");
        assertTrue(client.replies.isEmpty());

        service.handleCommand("!captions on", "!export:example.org", "@alice:example.org");
        assertTrue(service.isEnabled());
        assertEquals(ImageCaptionReplyService.Mode.ON, service.mode());
        assertEquals("{\"enabled\":true}", Files.readString(state));
        assertTrue(new ImageCaptionReplyService(client, state).isEnabled());
        assertEquals("@alice:example.org turned `!captions on`", client.notices.get(0));
        service.sendCaption("!export:example.org", "$image1", "A red car.");
        assertEquals(List.of("!export:example.org|$image1|A red car."), client.replies);

        service.handleCommand("!caption off", "!command:example.org", "@bob:example.org");
        assertFalse(service.isEnabled());
        assertEquals("{\"enabled\":false}", Files.readString(state));
        assertEquals("@bob:example.org turned `!captions off`", client.notices.get(1));
        service.sendCaption("!export:example.org", "$image2", "A cat.");
        assertEquals(1, client.replies.size());
        assertEquals(ImageCaptionReplyService.Mode.OFF, new ImageCaptionReplyService(client, state).mode());

        service.handleCommand("!caption status", "!command:example.org", "@bob:example.org");
        assertTrue(client.notices.get(client.notices.size() - 1).contains("disabled"));

    }

    private static final class CapturingMatrixClient extends MatrixClient {
        private final List<String> replies = new ArrayList<>();
        private final List<String> notices = new ArrayList<>();

        CapturingMatrixClient() {
            super(HttpClient.newHttpClient(), new ObjectMapper(), "https://example.org", "token");
        }

        @Override
        public String sendNoticeReply(String roomId, String eventId, String message) {
            replies.add(roomId + "|" + eventId + "|" + message);
            return "$reply";
        }

        @Override
        public void sendNotice(String roomId, String message) {
            notices.add(message);
        }
    }
}
