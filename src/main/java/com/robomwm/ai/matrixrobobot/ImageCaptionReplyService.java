package com.robomwm.ai.matrixrobobot;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ImageCaptionReplyService {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum Mode {
        ON,
        OFF
    }

    private final MatrixClient matrixClient;
    private final Path persistenceFile;
    private volatile Mode mode = Mode.OFF;

    public ImageCaptionReplyService(MatrixClient matrixClient, Path persistenceFile) {
        this.matrixClient = matrixClient;
        this.persistenceFile = persistenceFile;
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
        String argument = command.replaceFirst("^!captions?", "").trim();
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
            matrixClient.sendText(responseRoomId, "Usage: !caption or !captions [on|off|status]");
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

    private void setMode(Mode mode) {
        this.mode = mode;
        try {
            if (persistenceFile.getParent() != null) Files.createDirectories(persistenceFile.getParent());
            Files.writeString(persistenceFile, MAPPER.writeValueAsString(
                    MAPPER.createObjectNode().put("enabled", mode == Mode.ON)));
        } catch (IOException e) {
            System.err.println("Could not save image caption reply setting: " + e.getMessage());
        }
    }

    private void loadState() {
        Path legacyFile = persistenceFile.getFileName().toString().endsWith(".json")
                ? persistenceFile.resolveSibling(persistenceFile.getFileName().toString().replaceFirst("\\.json$", ".txt"))
                : null;
        Path stateFile = Files.exists(persistenceFile) ? persistenceFile
                : legacyFile != null && Files.exists(legacyFile) ? legacyFile : null;
        if (stateFile == null) return;
        try {
            boolean enabled = stateFile.equals(legacyFile)
                    ? "true".equalsIgnoreCase(Files.readString(stateFile).trim())
                    : MAPPER.readTree(Files.readString(stateFile)).path("enabled").asBoolean(false);
            mode = enabled ? Mode.ON : Mode.OFF;
            if (stateFile.equals(legacyFile)) setMode(mode);
        } catch (IOException e) {
            System.err.println("Could not load image caption reply setting: " + e.getMessage());
        }
    }
}
