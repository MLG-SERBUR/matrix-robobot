package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ImageCaptionReplyServiceTest {

    @Test
    void usesConfigDefaultAndControlsRepliesAtRuntime() throws Exception {
        CapturingMatrixClient client = new CapturingMatrixClient();
        ObjectMapper mapper = new ObjectMapper();
        MatrixRobobot.Config defaults = mapper.readValue("{}", MatrixRobobot.Config.class);
        ImageCaptionReplyService service = new ImageCaptionReplyService(client, defaults.imageCaptionRepliesEnabled);

        assertEquals(ImageCaptionReplyService.Mode.OFF, service.mode());
        assertFalse(service.isEnabled());
        service.sendCaption("!export:example.org", "$image0", "A dog on a couch.");
        assertTrue(client.replies.isEmpty());

        service.handleCommand("!caption on", "!export:example.org");
        assertTrue(service.isEnabled());
        assertEquals(ImageCaptionReplyService.Mode.ON, service.mode());
        service.sendCaption("!export:example.org", "$image1", "A red car.");
        assertEquals(List.of("!export:example.org|$image1|A red car."), client.replies);

        service.handleCommand("!caption off", "!command:example.org");
        assertFalse(service.isEnabled());
        service.sendCaption("!export:example.org", "$image2", "A cat.");
        assertEquals(1, client.replies.size());
        assertEquals(ImageCaptionReplyService.Mode.OFF,
                new ImageCaptionReplyService(client, defaults.imageCaptionRepliesEnabled).mode());

        service.handleCommand("!caption status", "!command:example.org");
        assertTrue(client.messages.get(client.messages.size() - 1).contains("disabled"));

        MatrixRobobot.Config enabled = mapper.readValue("{\"imageCaptionRepliesEnabled\":true}",
                MatrixRobobot.Config.class);
        assertTrue(new ImageCaptionReplyService(client, enabled.imageCaptionRepliesEnabled).isEnabled());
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
