package com.robomwm.ai.matrixrobobot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ImageCaptionReplyService {
    public enum Mode {
        ON,
        OFF
    }

    private final MatrixClient matrixClient;
    private final Path stateFile;
    private volatile Mode mode = Mode.OFF;

    public ImageCaptionReplyService(MatrixClient matrixClient, Path stateFile) {
        this.matrixClient = matrixClient;
        this.stateFile = stateFile;
        loadState();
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
            setMode(mode == Mode.OFF ? Mode.ON : Mode.OFF);
        } else if ("on".equalsIgnoreCase(argument)) {
            setMode(Mode.ON);
        } else if ("off".equalsIgnoreCase(argument)) {
            setMode(Mode.OFF);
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

    private synchronized void setMode(Mode mode) {
        this.mode = mode;
        String serialized = switch (mode) {
            case ON -> "true";
            case OFF -> "false";
        };
        try {
            if (stateFile.getParent() != null) Files.createDirectories(stateFile.getParent());
            Files.writeString(stateFile, serialized);
        } catch (IOException e) {
            System.err.println("Could not save image caption reply setting: " + e.getMessage());
        }
    }

    private void loadState() {
        if (!Files.isRegularFile(stateFile)) return;
        try {
            String value = Files.readString(stateFile).trim();
            if ("true".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value)) {
                mode = Mode.ON;
            } else if ("false".equalsIgnoreCase(value) || "off".equalsIgnoreCase(value)) {
                mode = Mode.OFF;
            } else {
                mode = Mode.OFF;
                if (!"log".equalsIgnoreCase(value)) {
                    System.err.println("Invalid image caption reply setting in " + stateFile + "; defaulting to off.");
                }
            }
        } catch (IOException e) {
            System.err.println("Could not load image caption reply setting: " + e.getMessage());
        }
    }
}
