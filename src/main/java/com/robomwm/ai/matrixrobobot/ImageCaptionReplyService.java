package com.robomwm.ai.matrixrobobot;

public final class ImageCaptionReplyService {
    public enum Mode {
        ON,
        OFF
    }

    private final MatrixClient matrixClient;
    private volatile Mode mode;

    public ImageCaptionReplyService(MatrixClient matrixClient, boolean enabled) {
        this.matrixClient = matrixClient;
        mode = enabled ? Mode.ON : Mode.OFF;
    }

    public boolean isEnabled() {
        return mode == Mode.ON;
    }

    public Mode mode() {
        return mode;
    }

    public void sendCaption(String roomId, String eventId, String caption) {
        if (roomId == null || eventId == null || caption == null || caption.isBlank()) return;
        Mode current = mode;
        if (current == Mode.ON) {
            matrixClient.sendTextReply(roomId, eventId, caption);
        }
    }

    public void handleCommand(String command, String responseRoomId) {
        String argument = command.substring("!caption".length()).trim();
        if (argument.isEmpty()) {
            mode = mode == Mode.OFF ? Mode.ON : Mode.OFF;
        } else if ("on".equalsIgnoreCase(argument)) {
            mode = Mode.ON;
        } else if ("off".equalsIgnoreCase(argument)) {
            mode = Mode.OFF;
        } else if ("status".equalsIgnoreCase(argument)) {
            matrixClient.sendText(responseRoomId, status());
            return;
        } else {
            matrixClient.sendText(responseRoomId, "Usage: !caption [on|off|status]");
            return;
        }
        matrixClient.sendText(responseRoomId, status());
    }

    private String status() {
        return switch (mode) {
            case ON -> "Image caption replies enabled.";
            case OFF -> "Image caption replies disabled.";
        };
    }
}
