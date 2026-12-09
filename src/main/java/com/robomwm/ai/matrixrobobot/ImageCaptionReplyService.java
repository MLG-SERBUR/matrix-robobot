package com.robomwm.ai.matrixrobobot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ImageCaptionReplyService {
    private final MatrixClient matrixClient;
    private final Path stateFile;
    private volatile boolean enabled = true;

    public ImageCaptionReplyService(MatrixClient matrixClient, Path stateFile) {
        this.matrixClient = matrixClient;
        this.stateFile = stateFile;
        loadState();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void sendCaption(String roomId, String eventId, String caption) {
        if (enabled && roomId != null && eventId != null && caption != null && !caption.isBlank()) {
            matrixClient.sendTextReply(roomId, eventId, caption);
        }
    }

    public void handleCommand(String command, String responseRoomId) {
        String argument = command.substring("!caption".length()).trim();
        if (argument.isEmpty()) {
            setEnabled(!enabled);
        } else if ("on".equalsIgnoreCase(argument)) {
            setEnabled(true);
        } else if ("off".equalsIgnoreCase(argument)) {
            setEnabled(false);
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
        return "Image caption replies " + (enabled ? "enabled." : "disabled.");
    }

    private synchronized void setEnabled(boolean enabled) {
        this.enabled = enabled;
        try {
            if (stateFile.getParent() != null) Files.createDirectories(stateFile.getParent());
            Files.writeString(stateFile, Boolean.toString(enabled));
        } catch (IOException e) {
            System.err.println("Could not save image caption reply setting: " + e.getMessage());
        }
    }

    private void loadState() {
        if (!Files.isRegularFile(stateFile)) return;
        try {
            String value = Files.readString(stateFile).trim();
            if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
                enabled = Boolean.parseBoolean(value);
            } else {
                System.err.println("Invalid image caption reply setting in " + stateFile + "; defaulting to enabled.");
            }
        } catch (IOException e) {
            System.err.println("Could not load image caption reply setting: " + e.getMessage());
        }
    }
}
