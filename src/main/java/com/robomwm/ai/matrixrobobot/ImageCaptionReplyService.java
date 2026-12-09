package com.robomwm.ai.matrixrobobot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Locale;

public final class ImageCaptionReplyService {
    public enum Mode {
        ON,
        LOG,
        OFF
    }

    private final MatrixClient matrixClient;
    private final Path stateFile;
    private final Path logFile;
    private final Object logLock = new Object();
    // shortcut: default to log-only until verified safe against export-room spam; switch to Mode.ON later.
    private volatile Mode mode = Mode.LOG;

    public ImageCaptionReplyService(MatrixClient matrixClient, Path stateFile) {
        this(matrixClient, stateFile, null);
    }

    public ImageCaptionReplyService(MatrixClient matrixClient, Path stateFile, Path logFile) {
        this.matrixClient = matrixClient;
        this.stateFile = stateFile;
        this.logFile = logFile;
        loadState();
        System.out.println("ImageCaptionReply: mode=" + mode.name().toLowerCase(Locale.ROOT));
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
        } else if (current == Mode.LOG) {
            logCaption(roomId, eventId, caption);
        }
    }

    public void handleCommand(String command, String responseRoomId) {
        String argument = command.substring("!caption".length()).trim();
        if (argument.isEmpty()) {
            // Bare !caption from LOG mode disables instead of unexpectedly turning live posting ON.
            setMode(mode == Mode.OFF ? Mode.ON : Mode.OFF);
        } else if ("on".equalsIgnoreCase(argument)) {
            setMode(Mode.ON);
        } else if ("off".equalsIgnoreCase(argument)) {
            setMode(Mode.OFF);
        } else if ("log".equalsIgnoreCase(argument)) {
            setMode(Mode.LOG);
        } else if ("status".equalsIgnoreCase(argument)) {
            matrixClient.sendText(responseRoomId, status());
            return;
        } else {
            matrixClient.sendText(responseRoomId, "Usage: !caption [on|off|log|status]");
            return;
        }
        matrixClient.sendText(responseRoomId, status());
    }

    private String status() {
        return switch (mode) {
            case ON -> "Image caption replies enabled.";
            case LOG -> "Image caption replies in log-only mode (logging instead of posting).";
            case OFF -> "Image caption replies disabled.";
        };
    }

    private void logCaption(String roomId, String eventId, String caption) {
        String flatCaption = caption.replaceAll("\\s+", " ").trim();
        String line = "[" + Instant.now() + "] ImageCaptionReply [log-only] room=" + roomId
                + " event=" + eventId + " caption=" + flatCaption;
        System.out.println(line);
        if (logFile == null) return;
        synchronized (logLock) {
            try {
                if (logFile.getParent() != null) Files.createDirectories(logFile.getParent());
                Files.writeString(logFile, line + System.lineSeparator(),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                System.err.println("Could not write image caption reply log: " + e.getMessage());
            }
        }
    }

    private synchronized void setMode(Mode mode) {
        this.mode = mode;
        String serialized = switch (mode) {
            case ON -> "true";
            case OFF -> "false";
            case LOG -> "log";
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
            } else if ("log".equalsIgnoreCase(value)) {
                mode = Mode.LOG;
            } else {
                System.err.println("Invalid image caption reply setting in " + stateFile + "; defaulting to log-only.");
            }
        } catch (IOException e) {
            System.err.println("Could not load image caption reply setting: " + e.getMessage());
        }
    }
}
