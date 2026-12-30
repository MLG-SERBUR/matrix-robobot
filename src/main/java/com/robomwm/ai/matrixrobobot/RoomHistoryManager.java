package com.robomwm.ai.matrixrobobot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.LinkedHashMap;
import java.util.Iterator;

/**
 * Manages fetching and processing room chat history from the Matrix server.
 */
public class RoomHistoryManager {
    private static final DateTimeFormatter LEGACY_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter AI_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter AI_TIME_FORMATTER = DateTimeFormatter.ofPattern("H:mm");
    private static final int MAX_REPLY_SNIPPET_CHARS = 100;
    private static final Duration REPLY_PARENT_REQUEST_TIMEOUT = Duration.ofSeconds(10);

    @FunctionalInterface
    public interface ProgressCallback {
        void onProgress(int messageCount, int estimatedTokens);
    }

    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final String homeserverUrl;
    private final String accessToken;
    private MatrixImageCache imageCache;
    private final Path syncedExportLogPath;
    private final Map<String, JsonNode> syncedExportEvents = new LinkedHashMap<>();
    private String syncedExportRoomId;

    public static class ChatLogsResult {
        public List<String> logs;
        public String firstEventId;
        public String errorMessage;
        public List<String> eventIds;
        public List<String> imageUrls;
        public List<String> imageCaptions;
        public List<String> imageEventIds;
        public List<String> paseoLogs;
        public List<String> paseoEventIds;
        public boolean antispamApplied = false;

        public ChatLogsResult(List<String> logs, String firstEventId) {
            this(logs, firstEventId, null, null, null, null, null, false);
        }

        public ChatLogsResult(List<String> logs, String firstEventId, String errorMessage) {
            this(logs, firstEventId, errorMessage, null, null, null, null, false);
        }

        public ChatLogsResult(List<String> logs, String firstEventId, String errorMessage, List<String> eventIds) {
            this(logs, firstEventId, errorMessage, null, null, null, eventIds, false);
        }

        public ChatLogsResult(List<String> logs, String firstEventId, String errorMessage,
                            List<String> imageUrls, List<String> imageCaptions, List<String> imageEventIds,
                            List<String> eventIds) {
            this(logs, firstEventId, errorMessage, imageUrls, imageCaptions, imageEventIds, eventIds, false);
        }

        public ChatLogsResult(List<String> logs, String firstEventId, String errorMessage, boolean antispamApplied) {
            this(logs, firstEventId, errorMessage, null, null, null, null, antispamApplied);
        }

        public ChatLogsResult(List<String> logs, String firstEventId, String errorMessage,
                            List<String> imageUrls, List<String> imageCaptions, List<String> imageEventIds,
                            List<String> eventIds, boolean antispamApplied) {
            this(logs, firstEventId, errorMessage, imageUrls, imageCaptions, imageEventIds, eventIds, null, null, antispamApplied);
        }

        public ChatLogsResult(List<String> logs, String firstEventId, String errorMessage,
                            List<String> imageUrls, List<String> imageCaptions, List<String> imageEventIds,
                            List<String> eventIds, List<String> paseoLogs, List<String> paseoEventIds, boolean antispamApplied) {
            this.logs = logs;
            this.firstEventId = firstEventId;
            this.errorMessage = errorMessage;
            this.eventIds = eventIds;
            this.imageUrls = imageUrls;
            this.imageCaptions = imageCaptions;
            this.imageEventIds = imageEventIds;
            this.paseoLogs = paseoLogs;
            this.paseoEventIds = paseoEventIds;
            this.antispamApplied = antispamApplied;
        }
    }

    public static class ChatLogsWithIds {
        public List<String> logs;
        public List<String> eventIds;

        public ChatLogsWithIds(List<String> logs, List<String> eventIds) {
            this.logs = logs;
            this.eventIds = eventIds;
        }
    }

    public static class EventInfo {
        public String eventId;
        public long timestamp;

        public EventInfo() {}

        public EventInfo(String eventId, long timestamp) {
            this.eventId = eventId;
            this.timestamp = timestamp;
        }
    }

    public static class TokenResult {
        public String token;
        public long timestamp;
        public String errorMessage;

        public TokenResult(String token, long timestamp) {
            this(token, timestamp, null);
        }

        public TokenResult(String token, long timestamp, String errorMessage) {
            this.token = token;
            this.timestamp = timestamp;
            this.errorMessage = errorMessage;
        }

        public static TokenResult error(String message) {
            return new TokenResult(null, 0, message);
        }
    }

    public RoomHistoryManager(HttpClient httpClient, ObjectMapper mapper, String homeserverUrl, String accessToken) {
        this(httpClient, mapper, homeserverUrl, accessToken, Path.of("data", "matrix-export-room.jsonl"));
    }

    RoomHistoryManager(HttpClient httpClient, ObjectMapper mapper, String homeserverUrl, String accessToken,
            Path syncedExportLogPath) {
        this.httpClient = httpClient;
        this.mapper = mapper;
        this.homeserverUrl = homeserverUrl;
        this.accessToken = accessToken;
        this.syncedExportLogPath = syncedExportLogPath;
        loadSyncedExportEvents();
    }

    /** Records the export room timeline delivered by /sync without making another history request. */
    public synchronized void setSyncedExportRoomId(String roomId) {
        this.syncedExportRoomId = roomId;
    }

    public synchronized void recordSyncedExportEvents(String roomId, JsonNode events) {
        if (syncedExportRoomId == null || !syncedExportRoomId.equals(roomId)) return;
        if (events == null || !events.isArray()) return;
        for (JsonNode event : events) {
            String eventId = event.path("event_id").asText(null);
            if (eventId == null || eventId.isEmpty() || syncedExportEvents.containsKey(eventId)) continue;
            try {
                Files.createDirectories(syncedExportLogPath.getParent());
                Files.writeString(syncedExportLogPath, mapper.writeValueAsString(event) + "\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to persist synced export event " + eventId, e);
            }
            syncedExportEvents.put(eventId, event.deepCopy());
        }
    }

    /** Clears a log whose continuity can no longer be guaranteed by the sync cursor. */
    public synchronized void clearSyncedExportEvents() {
        syncedExportEvents.clear();
        try {
            Files.deleteIfExists(syncedExportLogPath);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to clear synced export log", e);
        }
    }

    private void loadSyncedExportEvents() {
        if (!Files.exists(syncedExportLogPath)) return;
        try {
            for (String line : Files.readAllLines(syncedExportLogPath)) {
                if (line.isBlank()) continue;
                JsonNode event = mapper.readTree(line);
                String eventId = event.path("event_id").asText(null);
                if (eventId != null && !eventId.isEmpty()) syncedExportEvents.put(eventId, event);
            }
        } catch (Exception e) {
            System.err.println("Failed to load synced export log " + syncedExportLogPath
                    + "; deleting existing file: " + e.getMessage());
            clearSyncedExportEvents();
        }
    }

    public synchronized JsonNode getSyncedExportEvent(String eventId) {
        JsonNode event = syncedExportEvents.get(eventId);
        return event == null ? null : event.deepCopy();
    }

    public JsonNode getRoomEvent(String roomId, String eventId) {
        if (roomId != null && roomId.equals(syncedExportRoomId)) {
            JsonNode local = getSyncedExportEvent(eventId);
            if (local != null) return local;
        }
        return fetchRoomEventFromServer(roomId, eventId, Duration.ofSeconds(10));
    }

    private JsonNode fetchRoomEventFromServer(String roomId, String eventId, Duration timeout) {
        try {
            String url = homeserverUrl + "/_matrix/client/v3/rooms/"
                    + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                    + "/event/" + URLEncoder.encode(eventId, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + accessToken)
                    .timeout(timeout)
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) return mapper.readTree(response.body());
        } catch (Exception e) {
            System.err.println("Error fetching event " + eventId + ": " + e.getMessage());
        }
        return null;
    }

    private ChatLogsResult fetchUnreadMessagesFromSyncedLog(String roomId, String lastReadEventId, ZoneId zoneId,
            boolean collectImages, boolean aiFriendlyTimestamps, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            ProgressCallback progressCallback) {
        List<JsonNode> events;
        synchronized (this) {
            if (!roomId.equals(syncedExportRoomId)) return null;
            events = new ArrayList<>(syncedExportEvents.values());
        }
        int anchor = -1;
        for (int i = 0; i < events.size(); i++) {
            if (lastReadEventId.equals(events.get(i).path("event_id").asText())) {
                anchor = i;
                break;
            }
        }
        if (anchor < 0) return null;

        List<RawLogLine> rawLines = new ArrayList<>();
        List<RawLogLine> paseoRawLines = collectImages ? new ArrayList<>() : null;
        List<String> imageUrls = collectImages ? new ArrayList<>() : null;
        List<String> imageCaptions = collectImages ? new ArrayList<>() : null;
        List<String> imageEventIds = collectImages ? new ArrayList<>() : null;
        for (int i = anchor + 1; i < events.size(); i++) {
            if (abortFlag != null && abortFlag.get()) break;
            JsonNode event = events.get(i);
            if (!"m.room.message".equals(event.path("type").asText(null)) || isNoticeMessage(event)) continue;
            JsonNode content = event.path("content");
            String body = content.path("body").asText(null);
            String sender = event.path("sender").asText(null);
            if (sender == null) continue;
            String eventId = event.path("event_id").asText("");
            String imageUrl = "m.image".equals(content.path("msgtype").asText(null))
                    ? content.path("url").asText(null) : null;
            if (body == null) {
                if (collectImages) {
                    String indexedUrl = imageCache == null ? null : imageCache.imageUrlForEvent(roomId, eventId);
                    if (indexedUrl != null && !indexedUrl.isBlank()) {
                        String paseoBody = formatImagePlaceholder(roomId, eventId, indexedUrl, "[image removed]");
                        imageUrls.add(indexedUrl);
                        imageCaptions.add(paseoBody);
                        imageEventIds.add(eventId);
                        paseoRawLines.add(createRawLogLine(event, paseoBody, indexedUrl, "[image removed]"));
                    }
                }
                continue;
            }
            long ts = event.path("origin_server_ts").asLong(0);
            rawLines.add(createRawLogLine(event, body));
            if (collectImages) {
                String paseoBody = body;
                if (imageUrl != null && !imageUrl.isEmpty()) {
                    paseoBody = formatImagePlaceholder(roomId, eventId, imageUrl, body);
                    imageUrls.add(imageUrl);
                    imageCaptions.add(paseoBody);
                    imageEventIds.add(eventId);
                }
                paseoRawLines.add(createRawLogLine(event, paseoBody, imageUrl, body));
            }
            if (progressCallback != null && rawLines.size() % 100 == 0) {
                progressCallback.onProgress(rawLines.size(), estimateFormattedTokens(rawLines, zoneId, aiFriendlyTimestamps));
            }
        }
        if (progressCallback != null && !rawLines.isEmpty()) {
            progressCallback.onProgress(rawLines.size(), estimateFormattedTokens(rawLines, zoneId, aiFriendlyTimestamps));
        }
        String firstEventId = rawLines.isEmpty() ? null : rawLines.get(0).eventId;
        ReplyFormattedLogs formatted = formatReplyLogs(rawLines, paseoRawLines, roomId, zoneId,
                aiFriendlyTimestamps, abortFlag);
        return new ChatLogsResult(formatted.logs, firstEventId, null,
                imageUrls, imageCaptions, imageEventIds, extractEventIds(rawLines), formatted.paseoLogs,
                paseoRawLines == null ? null : extractEventIds(paseoRawLines), false);
    }

    public void setImageCache(MatrixImageCache imageCache) {
        this.imageCache = imageCache;
    }

    static boolean isNoticeMessage(JsonNode event) {
        return "m.notice".equals(event.path("content").path("msgtype").asText(null));
    }

    String formatImagePlaceholder(String roomId, String eventId, String imageUrl, String caption) {
        if (imageCache != null) {
            String placeholder = imageCache.placeholder(roomId, eventId, imageUrl);
            if (placeholder != null) {
                if (caption != null && !caption.isBlank() && !caption.equals(placeholder)) {
                    return placeholder + " " + caption;
                }
                return placeholder;
            }
        }
        return caption == null ? "" : caption;
    }

    private static ZoneId normalizeZoneId(ZoneId zoneId) {
        return zoneId != null ? zoneId : ZoneId.of("UTC");
    }

    private static String formatLogLine(RawLogLine line, ZoneId zoneId, LocalDate previousDate, boolean aiFriendlyTimestamps) {
        ZoneId effectiveZoneId = normalizeZoneId(zoneId);
        var zonedTimestamp = Instant.ofEpochMilli(line.timestamp).atZone(effectiveZoneId);
        String timestamp;
        if (aiFriendlyTimestamps) {
            String timePart = zonedTimestamp.format(AI_TIME_FORMATTER);
            LocalDate currentDate = zonedTimestamp.toLocalDate();
            timestamp = (previousDate == null || !previousDate.equals(currentDate))
                    ? zonedTimestamp.format(AI_DATE_FORMATTER) + " " + timePart
                    : timePart;
        } else {
            timestamp = zonedTimestamp.format(LEGACY_TIMESTAMP_FORMATTER);
        }
        return "[" + timestamp + "] <" + line.sender + "> " + line.body;
    }

    private List<String> formatLogLines(List<RawLogLine> rawLines, ZoneId zoneId, boolean aiFriendlyTimestamps) {
        List<String> formatted = new ArrayList<>(rawLines.size());
        LocalDate previousDate = null;
        ZoneId effectiveZoneId = normalizeZoneId(zoneId);
        for (RawLogLine line : rawLines) {
            var zonedTimestamp = Instant.ofEpochMilli(line.timestamp).atZone(effectiveZoneId);
            formatted.add(formatLogLine(line, effectiveZoneId, previousDate, aiFriendlyTimestamps));
            previousDate = zonedTimestamp.toLocalDate();
        }
        return formatted;
    }

    private static String extractReplyToEventId(JsonNode event) {
        String eventId = event.path("content").path("m.relates_to").path("m.in_reply_to").path("event_id").asText(null);
        return eventId == null || eventId.isBlank() ? null : eventId;
    }

    private RawLogLine createRawLogLine(JsonNode event, String body) {
        JsonNode content = event.path("content");
        String msgType = content.path("msgtype").asText(null);
        String imageUrl = "m.image".equals(msgType) ? content.path("url").asText(null) : null;
        String imageCaption = "m.image".equals(msgType) ? content.path("body").asText(null) : null;
        return createRawLogLine(event, body, imageUrl, imageCaption);
    }

    private RawLogLine createRawLogLine(JsonNode event, String body, String imageUrl, String imageCaption) {
        return new RawLogLine(event.path("origin_server_ts").asLong(0), event.path("sender").asText(null), body,
                event.path("event_id").asText(null), extractReplyToEventId(event),
                event.path("content").path("msgtype").asText(null), imageUrl, imageCaption);
    }

    private static final class ReplyLookupState {
        final Map<String, RawLogLine> fetchedParents = new HashMap<>();
    }

    private static final class ReplyFormattedLogs {
        final List<String> logs;
        final List<String> paseoLogs;

        ReplyFormattedLogs(List<String> logs, List<String> paseoLogs) {
            this.logs = logs;
            this.paseoLogs = paseoLogs;
        }
    }

    private ReplyFormattedLogs formatReplyLogs(List<RawLogLine> rawLines, List<RawLogLine> paseoRawLines,
            String roomId, ZoneId zoneId, boolean aiFriendlyTimestamps,
            java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        ReplyLookupState lookupState = new ReplyLookupState();
        List<String> logs = formatLogLinesWithReplies(rawLines, indexRawLines(rawLines), roomId, zoneId,
                aiFriendlyTimestamps, false, lookupState, abortFlag);
        List<String> paseoLogs = paseoRawLines == null ? null
                : formatLogLinesWithReplies(paseoRawLines, indexRawLines(paseoRawLines), roomId, zoneId,
                        aiFriendlyTimestamps, true, lookupState, abortFlag);
        return new ReplyFormattedLogs(logs, paseoLogs);
    }

    private static Map<String, RawLogLine> indexRawLines(List<RawLogLine> rawLines) {
        Map<String, RawLogLine> byEventId = new HashMap<>();
        for (RawLogLine line : rawLines) {
            if (line.eventId != null && !line.eventId.isBlank()) byEventId.put(line.eventId, line);
        }
        return byEventId;
    }

    private List<String> formatLogLinesWithReplies(List<RawLogLine> rawLines, Map<String, RawLogLine> parentsById,
            String roomId, ZoneId zoneId, boolean aiFriendlyTimestamps, boolean paseoMode,
            ReplyLookupState lookupState, java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        List<String> formatted = new ArrayList<>(rawLines.size());
        LocalDate previousDate = null;
        ZoneId effectiveZoneId = normalizeZoneId(zoneId);
        for (RawLogLine line : rawLines) {
            var zonedTimestamp = Instant.ofEpochMilli(line.timestamp).atZone(effectiveZoneId);
            String body = line.body;
            String replyPrefix = "";
            if (line.replyToEventId != null) {
                RawLogLine parent = parentsById.get(line.replyToEventId);
                if (parent == null) {
                    parent = resolveReplyParent(roomId, line.replyToEventId, parentsById, lookupState, abortFlag);
                }
                if (parent != null) {
                    replyPrefix = formatReplyPrefix(parent, roomId, effectiveZoneId, zonedTimestamp.toLocalDate(),
                            aiFriendlyTimestamps, paseoMode);
                    body = stripRichReplyFallback(body);
                } else if (!hasRichReplyFallback(body)) {
                    replyPrefix = "(reply to earlier message: [message unavailable]) ";
                }
            }
            RawLogLine formattedLine = new RawLogLine(line.timestamp, line.sender, replyPrefix + body,
                    line.eventId, line.replyToEventId, line.msgType, line.imageUrl, line.imageCaption);
            formatted.add(formatLogLine(formattedLine, effectiveZoneId, previousDate, aiFriendlyTimestamps));
            previousDate = zonedTimestamp.toLocalDate();
        }
        return formatted;
    }

    private RawLogLine resolveReplyParent(String roomId, String eventId, Map<String, RawLogLine> parentsById,
            ReplyLookupState lookupState, java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        RawLogLine parent = parentsById.get(eventId);
        if (parent != null) return parent;
        if (lookupState.fetchedParents.containsKey(eventId)) return lookupState.fetchedParents.get(eventId);

        JsonNode event = null;
        if (roomId != null && roomId.equals(syncedExportRoomId)) {
            event = getSyncedExportEvent(eventId);
        }
        if (event == null && (abortFlag == null || !abortFlag.get())) {
            event = fetchRoomEventFromServer(roomId, eventId, REPLY_PARENT_REQUEST_TIMEOUT);
        }
        parent = event == null ? null : createReplyParentLine(roomId, eventId, event);
        lookupState.fetchedParents.put(eventId, parent);
        return parent;
    }

    private RawLogLine createReplyParentLine(String roomId, String eventId, JsonNode event) {
        if (!"m.room.message".equals(event.path("type").asText(null)) || isNoticeMessage(event)) return null;
        String sender = event.path("sender").asText(null);
        if (sender == null) return null;
        JsonNode content = event.path("content");
        String msgType = content.path("msgtype").asText(null);
        String body = content.path("body").asText(null);
        String imageUrl = "m.image".equals(msgType) ? content.path("url").asText(null) : null;
        String imageCaption = "m.image".equals(msgType) ? body : null;
        if (body == null && "m.image".equals(msgType)) {
            String indexedUrl = imageCache == null ? null : imageCache.imageUrlForEvent(roomId, eventId);
            if (indexedUrl != null && !indexedUrl.isBlank()) imageUrl = indexedUrl;
            body = "[image removed]";
            imageCaption = body;
        }
        if (body == null) return null;
        return new RawLogLine(event.path("origin_server_ts").asLong(0), sender, body,
                event.path("event_id").asText(eventId), extractReplyToEventId(event), msgType, imageUrl, imageCaption);
    }

    private String formatReplyPrefix(RawLogLine parent, String roomId, ZoneId zoneId, LocalDate replyDate,
            boolean aiFriendlyTimestamps, boolean paseoMode) {
        String snippet = parent.body;
        if (parent.replyToEventId != null) snippet = stripRichReplyFallback(snippet);
        if ("m.image".equals(parent.msgType)) {
            String imageCaption = parent.imageCaption;
            if (parent.replyToEventId != null) imageCaption = stripRichReplyFallback(imageCaption);
            if (paseoMode && parent.imageUrl != null && !parent.imageUrl.isBlank()) {
                snippet = formatImagePlaceholder(roomId, parent.eventId, parent.imageUrl,
                        imageCaption == null ? "[image]" : imageCaption);
            } else if (!paseoMode) {
                String caption = imageCaption == null ? "" : imageCaption.trim();
                snippet = "[image]" + (caption.isEmpty() ? "" : " " + caption);
            } else if (snippet == null || snippet.isBlank()) {
                snippet = "[image]";
            }
        } else if ("m.video".equals(parent.msgType)) {
            snippet = "[video]" + (snippet == null || snippet.isBlank() ? "" : " " + snippet.trim());
        }
        if (snippet == null || snippet.isBlank()) snippet = "[message unavailable]";
        snippet = snippet.replaceAll("\\s+", " ").trim();
        if (snippet.length() > MAX_REPLY_SNIPPET_CHARS) {
            snippet = snippet.substring(0, MAX_REPLY_SNIPPET_CHARS - 3) + "...";
        }
        String timestamp = formatReplyTimestamp(parent.timestamp, zoneId, replyDate, aiFriendlyTimestamps);
        return "(reply to " + parent.sender + " " + timestamp + ": \"" + snippet + "\") ";
    }

    private static String formatReplyTimestamp(long timestamp, ZoneId zoneId, LocalDate replyDate,
            boolean aiFriendlyTimestamps) {
        var parentTimestamp = Instant.ofEpochMilli(timestamp).atZone(normalizeZoneId(zoneId));
        if (!aiFriendlyTimestamps) return parentTimestamp.format(LEGACY_TIMESTAMP_FORMATTER);
        String time = parentTimestamp.format(AI_TIME_FORMATTER);
        return parentTimestamp.toLocalDate().equals(replyDate)
                ? time : parentTimestamp.format(AI_DATE_FORMATTER) + " " + time;
    }

    private static boolean hasRichReplyFallback(String body) {
        return body != null && body.startsWith("> <@") && body.indexOf("\n\n") >= 0;
    }

    private static String stripRichReplyFallback(String body) {
        if (!hasRichReplyFallback(body)) return body;
        String replyBody = body.substring(body.indexOf("\n\n") + 2).trim();
        return replyBody.isEmpty() ? body : replyBody;
    }

    private int estimateFormattedTokens(List<RawLogLine> rawLines, ZoneId zoneId, boolean aiFriendlyTimestamps) {
        int tokens = 0;
        LocalDate previousDate = null;
        ZoneId effectiveZoneId = normalizeZoneId(zoneId);
        for (RawLogLine line : rawLines) {
            var zonedTimestamp = Instant.ofEpochMilli(line.timestamp).atZone(effectiveZoneId);
            tokens += estimateLogLineTokens(formatLogLine(line, effectiveZoneId, previousDate, aiFriendlyTimestamps));
            previousDate = zonedTimestamp.toLocalDate();
        }
        return tokens;
    }

    /**
     * Estimates tokens for rawLines stored newest-first (reverse chronological) as used during
     * fetchRoomHistoryUntilLimit pagination. Computes exactly as final chronological formatting will,
     * including grouped timestamps, so estimator includes entire body and timestamp.
     */
    private int estimateTokensForReverseRawLines(List<RawLogLine> rawLinesReverse, ZoneId zoneId, boolean aiFriendlyTimestamps) {
        return estimateTokensForReverseRawLines(rawLinesReverse, zoneId, aiFriendlyTimestamps, null);
    }

    /**
     * Chronological total for newest-first lines. The gather loop accumulates
     * incrementally instead of calling this per line; the two are equivalent
     * because each line's cost depends only on itself and whether the previous
     * line shares its date, and both accumulate unrounded and round once.
     * See {@link #estimateTokensIncremental}.
     */
    static int estimateTokensForReverseRawLines(List<RawLogLine> rawLinesReverse, ZoneId zoneId, boolean aiFriendlyTimestamps, String estimateModel) {
        double tokens = 0;
        LocalDate previousDate = null;
        ZoneId effectiveZoneId = zoneId == null ? ZoneId.of("UTC") : zoneId;
        for (int i = rawLinesReverse.size() - 1; i >= 0; i--) {
            RawLogLine line = rawLinesReverse.get(i);
            var zonedTimestamp = Instant.ofEpochMilli(line.timestamp).atZone(effectiveZoneId);
            tokens += rawLogLineTokens(formatLogLine(line, effectiveZoneId, previousDate, aiFriendlyTimestamps), estimateModel);
            previousDate = zonedTimestamp.toLocalDate();
        }
        return (int) Math.ceil(tokens);
    }

    /**
     * Running-total equivalent of {@link #estimateTokensForReverseRawLines} for
     * newest-first lines: accumulate in append order, carrying the previous
     * line's date. The gather loop uses this shape; both are covered by a
     * randomized equivalence test so the per-line total cannot silently drift.
     */
    static int estimateTokensIncremental(List<RawLogLine> rawLinesReverse, ZoneId zoneId, boolean aiFriendlyTimestamps, String estimateModel) {
        double tokens = 0;
        LocalDate previousDate = null;
        ZoneId effectiveZoneId = zoneId == null ? ZoneId.of("UTC") : zoneId;
        for (RawLogLine line : rawLinesReverse) {
            tokens += rawLogLineTokens(formatLogLine(line, effectiveZoneId, previousDate, aiFriendlyTimestamps), estimateModel);
            previousDate = Instant.ofEpochMilli(line.timestamp).atZone(effectiveZoneId).toLocalDate();
        }
        return (int) Math.ceil(tokens);
    }

    static int estimateTokensIncrementalConservative(List<RawLogLine> rawLinesReverse, ZoneId zoneId,
            boolean aiFriendlyTimestamps, java.util.Collection<String> estimateModels) {
        int best = 0;
        if (estimateModels == null || estimateModels.isEmpty()) {
            return estimateTokensIncremental(rawLinesReverse, zoneId, aiFriendlyTimestamps, null);
        }
        for (String model : estimateModels) {
            best = Math.max(best, estimateTokensIncremental(rawLinesReverse, zoneId, aiFriendlyTimestamps, model));
        }
        return best;
    }

    /**
     * Token cost of one gathered line, with grouped timestamps: the date is
     * printed only when it differs from the previous line's, matching
     * {@link #formatLogLine}. Lines arrive newest-first, so the caller's
     * "previous" line is the one appended just before this one.
     */
    private static double formatLogLineRawTokens(RawLogLine line, LocalDate previousDate, ZoneId zoneId,
                                                boolean aiFriendlyTimestamps, String estimateModel) {
        ZoneId effectiveZoneId = zoneId == null ? ZoneId.of("UTC") : zoneId;
        return rawLogLineTokens(
                formatLogLine(line, effectiveZoneId, previousDate, aiFriendlyTimestamps), estimateModel);
    }

    private List<String> extractEventIds(List<RawLogLine> rawLines) {
        List<String> ids = new ArrayList<>(rawLines.size());
        for (RawLogLine line : rawLines) {
            ids.add(line.eventId);
        }
        return ids;
    }

    /**
     * Fetch room history as simple log strings
     */
    public List<String> fetchRoomHistory(String roomId, int hours, String fromToken) {
        return fetchRoomHistory(roomId, hours, fromToken, null);
    }

    public List<String> fetchRoomHistory(String roomId, int hours, String fromToken, java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        ChatLogsResult result = fetchRoomHistoryDetailed(roomId, hours, fromToken, -1, -1,
                ZoneId.of("UTC"), -1, abortFlag);
        return result.logs;
    }

    /**
     * Fetch room history with event IDs
     */
    public ChatLogsWithIds fetchRoomHistoryWithIds(String roomId, int hours, String fromToken, long startTimestamp,
            long endTime, ZoneId zoneId) {
        return fetchRoomHistoryWithIds(roomId, hours, fromToken, startTimestamp, endTime, zoneId, false, null, null);
    }

    public ChatLogsWithIds fetchRoomHistoryWithIds(String roomId, int hours, String fromToken, long startTimestamp,
            long endTime, ZoneId zoneId, java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        return fetchRoomHistoryWithIds(roomId, hours, fromToken, startTimestamp, endTime, zoneId, false, abortFlag, null);
    }

    public ChatLogsWithIds fetchRoomHistoryWithIds(String roomId, int hours, String fromToken, long startTimestamp,
            long endTime, ZoneId zoneId, java.util.concurrent.atomic.AtomicBoolean abortFlag, ProgressCallback progressCallback) {
        return fetchRoomHistoryWithIds(roomId, hours, fromToken, startTimestamp, endTime, zoneId, false, abortFlag, progressCallback);
    }

    public ChatLogsWithIds fetchRoomHistoryWithIds(String roomId, int hours, String fromToken, long startTimestamp,
            long endTime, ZoneId zoneId, boolean aiFriendlyTimestamps, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            ProgressCallback progressCallback) {
        List<RawLogLine> rawLines = new ArrayList<>();
        List<String> eventIds = new ArrayList<>();

        long startTime = (startTimestamp > 0) ? startTimestamp
                : (hours > 0 ? System.currentTimeMillis() - (long) hours * 3600L * 1000L : -1);
        long calculatedEndTime = (endTime > 0) ? endTime : System.currentTimeMillis();

        String token = getPaginationToken(roomId, fromToken);

        while (token != null) {
            if (abortFlag != null && abortFlag.get()) {
                System.out.println("fetchRoomHistoryWithIds aborted.");
                break;
            }
            try {
                String messagesUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                        + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                        + "/messages?from=" + URLEncoder.encode(token, StandardCharsets.UTF_8) + "&dir=b&limit=1000";
                HttpRequest msgReq = HttpRequest.newBuilder()
                        .uri(URI.create(messagesUrl))
                        .header("Authorization", "Bearer " + accessToken)
                        .timeout(Duration.ofSeconds(120))
                        .GET()
                        .build();
                HttpResponse<String> msgResp = httpClient.send(msgReq, HttpResponse.BodyHandlers.ofString());
                if (msgResp.statusCode() != 200) {
                    System.out.println("Failed to fetch messages: " + msgResp.statusCode() + " - " + msgResp.body());
                    break;
                }
                JsonNode root = mapper.readTree(msgResp.body());
                JsonNode chunk = root.path("chunk");
                if (!chunk.isArray() || chunk.size() == 0)
                    break;

                boolean reachedStart = false;
                for (JsonNode ev : chunk) {
                    if (!"m.room.message".equals(ev.path("type").asText(null)) || isNoticeMessage(ev))
                        continue;
                    long originServerTs = ev.path("origin_server_ts").asLong(0);

                    if (originServerTs > calculatedEndTime) {
                        continue;
                    }

                    if (originServerTs < startTime) {
                        reachedStart = true;
                        break;
                    }

                    String body = ev.path("content").path("body").asText(null);
                    String sender = ev.path("sender").asText(null);
                    String eventId = ev.path("event_id").asText(null);
                    if (body != null && sender != null && eventId != null) {
                        rawLines.add(new RawLogLine(originServerTs, sender, body, eventId));
                        eventIds.add(eventId);
                    }
                }

                // Report progress after each batch - skip token estimation to avoid O(n^2) CPU usage
                // Token estimation is expensive and was being recalculated for all messages after each batch
                if (progressCallback != null && !rawLines.isEmpty()) {
                    progressCallback.onProgress(rawLines.size(), 0);
                }

                if (reachedStart) {
                    break;
                }

                token = root.path("end").asText(null);

            } catch (Exception e) {
                System.out.println("Error fetching room history: " + e.getMessage());
                break;
            }
        }
        Collections.reverse(rawLines);
        Collections.reverse(eventIds);
        return new ChatLogsWithIds(formatLogLines(rawLines, zoneId, aiFriendlyTimestamps), eventIds);
    }

    /**
     * Fetch room history starting from a specific event ID or latest if null.
     */
    public ChatLogsResult fetchRoomHistoryRelative(String roomId, int hours, String fromToken, String startEventId,
            boolean forward, ZoneId zoneId, int maxMessages) {
        return fetchRoomHistoryRelative(roomId, hours, fromToken, startEventId, null, forward, zoneId, maxMessages, false, false, null, null);
    }

    public ChatLogsResult fetchRoomHistoryRelative(String roomId, int hours, String fromToken, String startEventId,
            boolean forward, ZoneId zoneId, int maxMessages, java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        return fetchRoomHistoryRelative(roomId, hours, fromToken, startEventId, null, forward, zoneId, maxMessages, false, false, abortFlag, null);
    }

    public ChatLogsResult fetchRoomHistoryRelative(String roomId, int hours, String fromToken, String startEventId,
            boolean forward, ZoneId zoneId, int maxMessages, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            ProgressCallback progressCallback) {
        return fetchRoomHistoryRelative(roomId, hours, fromToken, startEventId, null, forward, zoneId, maxMessages, false, false, abortFlag, progressCallback);
    }

    public ChatLogsResult fetchRoomHistoryRelative(String roomId, int hours, String fromToken, String startEventId,
            String endEventId, boolean forward, ZoneId zoneId, int maxMessages,
            java.util.concurrent.atomic.AtomicBoolean abortFlag, ProgressCallback progressCallback) {
        return fetchRoomHistoryRelative(roomId, hours, fromToken, startEventId, endEventId, forward, zoneId, maxMessages, false, false, abortFlag, progressCallback);
    }

    // New method with image collection
    public ChatLogsResult fetchRoomHistoryRelative(String roomId, int hours, String fromToken, String startEventId,
            String endEventId, boolean forward, ZoneId zoneId, int maxMessages, boolean collectImages, boolean aiFriendlyTimestamps, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            ProgressCallback progressCallback) {
        if (startEventId == null) {
            int historyHours = maxMessages > 0 && hours <= 0 ? Integer.MAX_VALUE : hours;
            return fetchRoomHistoryDetailed(roomId, historyHours, fromToken, -1, -1, zoneId,
                    maxMessages, collectImages, aiFriendlyTimestamps, abortFlag, progressCallback);
        }

        List<RawLogLine> rawLines = new ArrayList<>();
        List<RawLogLine> paseoRawLines = collectImages ? new ArrayList<>() : null;
        List<String> imageUrls = collectImages ? new ArrayList<>() : null;
        List<String> imageCaptions = collectImages ? new ArrayList<>() : null;
        List<String> imageEventIds = collectImages ? new ArrayList<>() : null;
        String firstEventId = null;

        // When endEventId is set, direction is implicit: always go forward from start to end
        if (endEventId != null) {
            forward = true;
        }

        TokenResult tokenRes = getTokenForEvent(roomId, startEventId, forward);
        if (tokenRes == null || tokenRes.errorMessage != null) {
            return new ChatLogsResult(
                    formatLogLines(rawLines, zoneId, aiFriendlyTimestamps),
                    null,
                    tokenRes != null ? tokenRes.errorMessage : "Failed to get token for event " + startEventId,
                    extractEventIds(rawLines));
        }

        String token = tokenRes.token;
        long eventTs = tokenRes.timestamp;

        // If forward: end time = eventTs + hours
        // If backward: start time = eventTs - hours
        long searchFloor = eventTs - (long) hours * 3600L * 1000L;
        long searchCeiling = eventTs + (long) hours * 3600L * 1000L;

        String dir = forward ? "f" : "b";

        while (token != null) {
            if (abortFlag != null && abortFlag.get()) {
                System.out.println("fetchRoomHistoryRelative aborted.");
                break;
            }
            try {
                String messagesUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                        + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                        + "/messages?from=" + URLEncoder.encode(token, StandardCharsets.UTF_8)
                        + "&dir=" + dir + "&limit=1000";
                HttpRequest msgReq = HttpRequest.newBuilder()
                        .uri(URI.create(messagesUrl))
                        .header("Authorization", "Bearer " + accessToken)
                        .timeout(Duration.ofSeconds(120))
                        .GET()
                        .build();
                HttpResponse<String> msgResp = httpClient.send(msgReq, HttpResponse.BodyHandlers.ofString());
                if (msgResp.statusCode() != 200) {
                    System.out.println("Failed to fetch messages: " + msgResp.statusCode() + " - " + msgResp.body());
                    break;
                }
                JsonNode root = mapper.readTree(msgResp.body());
                JsonNode chunk = root.path("chunk");
                if (!chunk.isArray() || chunk.size() == 0)
                    break;

                boolean stop = false;
                for (JsonNode ev : chunk) {
                    String eventId = ev.path("event_id").asText(null);
                    if (endEventId != null && eventId != null && eventId.equals(endEventId)) {
                        stop = true;
                        break;
                    }
                    if (!"m.room.message".equals(ev.path("type").asText(null)) || isNoticeMessage(ev))
                        continue;
                    long originServerTs = ev.path("origin_server_ts").asLong(0);

                    if (!forward && originServerTs < searchFloor) {
                        stop = true;
                        break;
                    }
                    if (forward && originServerTs > searchCeiling) {
                        stop = true;
                        break;
                    }

                    String body = ev.path("content").path("body").asText(null);
                    String sender = ev.path("sender").asText(null);
                    String msgtype = ev.path("content").path("msgtype").asText(null);
                    if (sender != null) {
                        String imageUrl = "m.image".equals(msgtype) ? ev.path("content").path("url").asText(null) : null;
                        if (body == null) {
                            if (collectImages) {
                                String indexedUrl = imageCache == null ? null : imageCache.imageUrlForEvent(roomId, eventId);
                                if (indexedUrl != null && !indexedUrl.isBlank()) {
                                    String paseoBody = formatImagePlaceholder(roomId, eventId, indexedUrl, "[image removed]");
                                    imageUrls.add(indexedUrl);
                                    imageCaptions.add(paseoBody);
                                    imageEventIds.add(eventId);
                                    paseoRawLines.add(createRawLogLine(ev, paseoBody, indexedUrl, "[image removed]"));
                                }
                            }
                        } else {
                            rawLines.add(createRawLogLine(ev, body));
                            if (collectImages) {
                                String paseoBody = body;
                                if (imageUrl != null && !imageUrl.isEmpty()) {
                                    paseoBody = formatImagePlaceholder(roomId, eventId, imageUrl, body);
                                    imageUrls.add(imageUrl);
                                    imageCaptions.add(paseoBody);
                                    imageEventIds.add(eventId);
                                }
                                paseoRawLines.add(createRawLogLine(ev, paseoBody, imageUrl, body));
                            }

                            if (firstEventId == null)
                                firstEventId = eventId;

                            if (maxMessages > 0 && rawLines.size() >= maxMessages) {
                                stop = true;
                                break;
                            }
                        }
                    }
                }

                // Report progress after each batch - skip token estimation to avoid O(n^2) CPU usage
                // Token estimation is expensive and was being recalculated for all messages after each batch
                if (progressCallback != null && !rawLines.isEmpty()) {
                    progressCallback.onProgress(rawLines.size(), 0);
                }

                if (stop) {
                    break;
                }

                token = root.path("end").asText(null);

            } catch (Exception e) {
                System.out.println("Error fetching room history relative: " + e.getMessage());
                break;
            }
        }
        
        if (!forward) {
            Collections.reverse(rawLines);
            if (collectImages) {
                Collections.reverse(paseoRawLines);
                Collections.reverse(imageUrls);
                Collections.reverse(imageCaptions);
                Collections.reverse(imageEventIds);
            }
        }

        ReplyFormattedLogs formatted = formatReplyLogs(rawLines, paseoRawLines, roomId, zoneId,
                aiFriendlyTimestamps, abortFlag);
        return new ChatLogsResult(
                formatted.logs,
                firstEventId,
                null,
                imageUrls,
                imageCaptions,
                imageEventIds,
                extractEventIds(rawLines),
                formatted.paseoLogs,
                collectImages ? extractEventIds(paseoRawLines) : null,
                false);
    }

    private TokenResult getTokenForEvent(String roomId, String eventId, boolean forward) {
        try {
            String url = homeserverUrl + "/_matrix/client/v3/rooms/"
                    + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                    + "/context/" + URLEncoder.encode(eventId, StandardCharsets.UTF_8) + "?limit=0";
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Authorization", "Bearer " + accessToken)
                        .timeout(Duration.ofMinutes(30))
                        .GET()
                        .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode root = mapper.readTree(resp.body());
                String token = root.path(forward ? "end" : "start").asText(null);
                long ts = root.path("event").path("origin_server_ts").asLong(0);
                return new TokenResult(token, ts);
            }
            String errorMsg = "Failed to get token for event " + eventId + ": " + resp.statusCode();
            System.out.println(errorMsg);
            return TokenResult.error(errorMsg);
        } catch (Exception e) {
            String errorMsg = "Error getting token for event " + eventId + ": " + e.getMessage();
            System.out.println(errorMsg);
            return TokenResult.error(errorMsg);
        }
    }

    /**
     * Fetch room history with first event ID tracking
     */
    public ChatLogsResult fetchRoomHistoryDetailed(String roomId, int hours, String fromToken, long startTimestamp,
            long endTime, ZoneId zoneId, int maxMessages) {
        return fetchRoomHistoryDetailed(roomId, hours, fromToken, startTimestamp, endTime, zoneId, maxMessages, false, false, null, null);
    }

    public ChatLogsResult fetchRoomHistoryDetailed(String roomId, int hours, String fromToken, long startTimestamp,
            long endTime, ZoneId zoneId, int maxMessages, java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        return fetchRoomHistoryDetailed(roomId, hours, fromToken, startTimestamp, endTime, zoneId, maxMessages, false, false, abortFlag, null);
    }

    public ChatLogsResult fetchRoomHistoryDetailed(String roomId, int hours, String fromToken, long startTimestamp,
            long endTime, ZoneId zoneId, int maxMessages, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            ProgressCallback progressCallback) {
        return fetchRoomHistoryDetailed(roomId, hours, fromToken, startTimestamp, endTime, zoneId, maxMessages, false, false, abortFlag, progressCallback);
    }

    // New method with image collection
    public ChatLogsResult fetchRoomHistoryDetailed(String roomId, int hours, String fromToken, long startTimestamp,
            long endTime, ZoneId zoneId, int maxMessages, boolean collectImages, boolean aiFriendlyTimestamps, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            ProgressCallback progressCallback) {
        List<RawLogLine> rawLines = new ArrayList<>();
        List<RawLogLine> paseoRawLines = collectImages ? new ArrayList<>() : null;
        List<String> imageUrls = collectImages ? new ArrayList<>() : null;
        List<String> imageCaptions = collectImages ? new ArrayList<>() : null;
        List<String> imageEventIds = collectImages ? new ArrayList<>() : null;
        String firstEventId = null;

        long startTime = (startTimestamp >= 0) ? startTimestamp
                : (System.currentTimeMillis() - (long) hours * 3600L * 1000L);
        long calculatedEndTime = (endTime > 0) ? endTime : System.currentTimeMillis();

        String token = getPaginationToken(roomId, fromToken);

        while (token != null) {
            if (abortFlag != null && abortFlag.get()) {
                System.out.println("fetchRoomHistoryDetailed aborted.");
                break;
            }
            try {
                String messagesUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                        + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                        + "/messages?from=" + URLEncoder.encode(token, StandardCharsets.UTF_8) + "&dir=b&limit=1000";
                HttpRequest msgReq = HttpRequest.newBuilder()
                        .uri(URI.create(messagesUrl))
                        .header("Authorization", "Bearer " + accessToken)
                        .timeout(Duration.ofSeconds(120))
                        .GET()
                        .build();
                HttpResponse<String> msgResp = httpClient.send(msgReq, HttpResponse.BodyHandlers.ofString());
                if (msgResp.statusCode() != 200) {
                    System.out.println("Failed to fetch messages: " + msgResp.statusCode() + " - " + msgResp.body());
                    break;
                }
                JsonNode root = mapper.readTree(msgResp.body());
                JsonNode chunk = root.path("chunk");
                if (!chunk.isArray() || chunk.size() == 0)
                    break;

                boolean reachedStart = false;
                for (JsonNode ev : chunk) {
                    if (!"m.room.message".equals(ev.path("type").asText(null)) || isNoticeMessage(ev))
                        continue;
                    long originServerTs = ev.path("origin_server_ts").asLong(0);

                    if (originServerTs > calculatedEndTime) {
                        continue;
                    }
                    if (originServerTs < startTime) {
                        reachedStart = true;
                        break;
                    }

                    String body = ev.path("content").path("body").asText(null);
                    String sender = ev.path("sender").asText(null);
                    String eventId = ev.path("event_id").asText(null);
                    String msgtype = ev.path("content").path("msgtype").asText(null);

                    if (sender != null) {
                        String imageUrl = "m.image".equals(msgtype) ? ev.path("content").path("url").asText(null) : null;
                        if (body == null) {
                            if (collectImages) {
                                String indexedUrl = imageCache == null ? null : imageCache.imageUrlForEvent(roomId, eventId);
                                if (indexedUrl != null && !indexedUrl.isBlank()) {
                                    String paseoBody = formatImagePlaceholder(roomId, eventId, indexedUrl, "[image removed]");
                                    imageUrls.add(indexedUrl);
                                    imageCaptions.add(paseoBody);
                                    imageEventIds.add(eventId);
                                    paseoRawLines.add(createRawLogLine(ev, paseoBody, indexedUrl, "[image removed]"));
                                }
                            }
                        } else {
                            rawLines.add(createRawLogLine(ev, body));
                            if (collectImages) {
                                String paseoBody = body;
                                if (imageUrl != null && !imageUrl.isEmpty()) {
                                    paseoBody = formatImagePlaceholder(roomId, eventId, imageUrl, body);
                                    imageUrls.add(imageUrl);
                                    imageCaptions.add(paseoBody);
                                    imageEventIds.add(eventId);
                                }
                                paseoRawLines.add(createRawLogLine(ev, paseoBody, imageUrl, body));
                            }

                            firstEventId = eventId;

                            // Check if we've reached the requested message count
                            if (maxMessages > 0 && rawLines.size() >= maxMessages) {
                                reachedStart = true;
                                break;
                            }
                        }
                    }
                }

                // Report progress after each batch - skip token estimation to avoid O(n^2) CPU usage
                // Token estimation is expensive and was being recalculated for all messages after each batch
                if (progressCallback != null && !rawLines.isEmpty()) {
                    progressCallback.onProgress(rawLines.size(), 0);
                }

                if (reachedStart) {
                    break;
                }

                token = root.path("end").asText(null);

            } catch (Exception e) {
                System.out.println("Error fetching room history: " + e.getMessage());
                break;
            }
        }
        Collections.reverse(rawLines);
        if (collectImages) {
            Collections.reverse(paseoRawLines);
            Collections.reverse(imageUrls);
            Collections.reverse(imageCaptions);
            Collections.reverse(imageEventIds);
        }
        ReplyFormattedLogs formatted = formatReplyLogs(rawLines, paseoRawLines, roomId, zoneId,
                aiFriendlyTimestamps, abortFlag);
        return new ChatLogsResult(
                formatted.logs,
                firstEventId,
                null,
                imageUrls,
                imageCaptions,
                imageEventIds,
                extractEventIds(rawLines),
                formatted.paseoLogs,
                collectImages ? extractEventIds(paseoRawLines) : null,
                false);
    }

    /**
     * Get the last message sent by a user in a room
     */
    public EventInfo getLastMessageFromSender(String roomId, String sender) {
        List<JsonNode> cachedEvents = snapshotSyncedExportEvents(roomId);
        if (cachedEvents != null) {
            for (int i = cachedEvents.size() - 1; i >= 0; i--) {
                JsonNode event = cachedEvents.get(i);
                if ("m.room.message".equals(event.path("type").asText(null)) && !isNoticeMessage(event)
                        && (sender == null || sender.equals(event.path("sender").asText(null)))) {
                    return new EventInfo(event.path("event_id").asText(null),
                            event.path("origin_server_ts").asLong(0));
                }
            }
        }
        try {
            String token = getPaginationToken(roomId, null);
            if (token == null) {
                return null;
            }

            String messagesUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                    + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                    + "/messages?from=" + URLEncoder.encode(token, StandardCharsets.UTF_8) + "&dir=b&limit=1000";
            HttpRequest msgReq = HttpRequest.newBuilder()
                    .uri(URI.create(messagesUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> msgResp = httpClient.send(msgReq, HttpResponse.BodyHandlers.ofString());

            if (msgResp.statusCode() != 200) {
                System.out.println("Failed to fetch messages for last message: " + msgResp.statusCode());
                return null;
            }

            JsonNode msgRoot = mapper.readTree(msgResp.body());
            JsonNode chunk = msgRoot.path("chunk");
            if (!chunk.isArray()) {
                return null;
            }

            for (JsonNode ev : chunk) {
                if (!"m.room.message".equals(ev.path("type").asText(null)) || isNoticeMessage(ev))
                    continue;
                String msgSender = ev.path("sender").asText(null);
                if (sender == null || sender.equals(msgSender)) {
                    return new EventInfo(ev.path("event_id").asText(null), ev.path("origin_server_ts").asLong(0));
                }
            }

            // Try next page if not found
            String endToken = msgRoot.path("end").asText(null);
            if (endToken != null) {
                String messagesUrl2 = homeserverUrl + "/_matrix/client/v3/rooms/"
                        + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                        + "/messages?from=" + URLEncoder.encode(endToken, StandardCharsets.UTF_8) + "&dir=b&limit=1000";
                HttpRequest msgReq2 = HttpRequest.newBuilder()
                        .uri(URI.create(messagesUrl2))
                        .header("Authorization", "Bearer " + accessToken)
                        .timeout(Duration.ofSeconds(120))
                        .GET()
                        .build();
                HttpResponse<String> msgResp2 = httpClient.send(msgReq2, HttpResponse.BodyHandlers.ofString());

                if (msgResp2.statusCode() == 200) {
                    JsonNode msgRoot2 = mapper.readTree(msgResp2.body());
                    JsonNode chunk2 = msgRoot2.path("chunk");
                    if (chunk2.isArray()) {
                        for (JsonNode ev : chunk2) {
                            if (!"m.room.message".equals(ev.path("type").asText(null)) || isNoticeMessage(ev))
                                continue;
                            String msgSender = ev.path("sender").asText(null);
                            if (sender == null || sender.equals(msgSender)) {
                                return new EventInfo(ev.path("event_id").asText(null),
                                        ev.path("origin_server_ts").asLong(0));
                            }
                        }
                    }
                }
            }

            return null;

        } catch (Exception e) {
            System.out.println("Error getting last message from sender: " + e.getMessage());
            return null;
        }
    }

    /**
     * Get the most recent message in a room.
     */
    public EventInfo getLatestMessage(String roomId) {
        return getLastMessageFromSender(roomId, null);
    }

    /**
     * Find unread messages that mention the target user or are replies to the target user.
     * Checks m.mentions.user_ids and body fallback for mentions, and m.relates_to.m.in_reply_to
     * for replies (verifying parent sender via /event fetch). No room-mention handling.
     * Returns list of EventInfo sorted oldest-first (chronological).
     */
    public List<EventInfo> findUnreadMentionsAndReplies(String roomId, String lastReadEventId, String targetUserId) {
        List<EventInfo> result = new ArrayList<>();
        if (lastReadEventId == null || targetUserId == null) return result;
        try {
            String token = getPaginationToken(roomId, null);
            if (token == null) return result;

            boolean foundLastRead = false;
            Map<String, Boolean> replyCache = new HashMap<>();
            int scanned = 0;

            while (token != null && !foundLastRead) {
                String url = homeserverUrl + "/_matrix/client/v3/rooms/"
                        + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                        + "/messages?from=" + URLEncoder.encode(token, StandardCharsets.UTF_8) + "&dir=b&limit=100";
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Authorization", "Bearer " + accessToken)
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) break;

                JsonNode root = mapper.readTree(resp.body());
                JsonNode chunk = root.path("chunk");
                if (!chunk.isArray() || chunk.size() == 0) break;

                for (JsonNode ev : chunk) {
                    String eventId = ev.path("event_id").asText("");
                    if (eventId.equals(lastReadEventId)) {
                        foundLastRead = true;
                        break;
                    }
                    if (!"m.room.message".equals(ev.path("type").asText(null)) || isNoticeMessage(ev)) continue;
                    String sender = ev.path("sender").asText(null);
                    // Ignore messages by the sender (don't count self-mentions/replies)
                    if (targetUserId.equals(sender)) continue;

                    long originServerTs = ev.path("origin_server_ts").asLong(0);
                    JsonNode content = ev.path("content");
                    boolean isMentionOrReply = false;

                    // 1) Check intentional mentions: m.mentions.user_ids contains target
                    JsonNode mentionsNode = content.path("m.mentions");
                    JsonNode userIdsNode = mentionsNode.path("user_ids");
                    if (userIdsNode.isArray()) {
                        for (JsonNode uid : userIdsNode) {
                            if (targetUserId.equals(uid.asText())) {
                                isMentionOrReply = true;
                                break;
                            }
                        }
                    }
                    // 2) Body fallback: legacy mentions or clients not setting m.mentions
                    if (!isMentionOrReply) {
                        String body = content.path("body").asText(null);
                        if (body != null && body.contains(targetUserId)) {
                            isMentionOrReply = true;
                        } else {
                            String formatted = content.path("formatted_body").asText(null);
                            if (formatted != null && formatted.contains(targetUserId)) {
                                isMentionOrReply = true;
                            }
                        }
                    }

                    // 3) Check reply: m.relates_to.m.in_reply_to.event_id -> fetch parent sender
                    // Only fetch if not already a mention (mentions already cover most replies per MSC3952 SHOULD)
                    if (!isMentionOrReply) {
                        JsonNode inReplyTo = content.path("m.relates_to").path("m.in_reply_to").path("event_id");
                        String replyToEventId = inReplyTo.isMissingNode() ? null : inReplyTo.asText(null);
                        if (replyToEventId != null && !replyToEventId.isEmpty()) {
                            Boolean cached = replyCache.get(replyToEventId);
                            if (cached == null) {
                                cached = isReplyToUser(roomId, replyToEventId, targetUserId);
                                replyCache.put(replyToEventId, cached);
                            }
                            if (Boolean.TRUE.equals(cached)) {
                                isMentionOrReply = true;
                            }
                        }
                    }

                    if (isMentionOrReply) {
                        result.add(new EventInfo(eventId, originServerTs));
                    }
                    scanned++;
                    // Safety limits: stop scanning after 5000 messages, or collecting >2000 (mirrors other methods)
                    if (scanned > 5000 || result.size() > 2000) {
                        foundLastRead = true; // break outer too
                        break;
                    }
                }

                if (foundLastRead) break;
                token = root.path("end").asText(null);
            }

            Collections.reverse(result);
            return result;
        } catch (Exception e) {
            System.err.println("Error finding unread mentions/replies: " + e.getMessage());
            return result;
        }
    }

    private boolean isReplyToUser(String roomId, String parentEventId, String targetUserId) {
        try {
            String encodedRoom = URLEncoder.encode(roomId, StandardCharsets.UTF_8);
            String encodedEvent = URLEncoder.encode(parentEventId, StandardCharsets.UTF_8);
            String eventUrl = homeserverUrl + "/_matrix/client/v3/rooms/" + encodedRoom + "/event/" + encodedEvent;
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(eventUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode root = mapper.readTree(response.body());
                String parentSender = root.path("sender").asText(null);
                return targetUserId.equals(parentSender);
            }
        } catch (Exception e) {
            // ignore, treat as not a reply to user
        }
        return false;
    }

    /**
     * Count unread messages in a room from lastReadEventId to the latest message.
     */
    public int countUnreadMessages(String roomId, String lastReadEventId) {
        if (lastReadEventId == null)
            return -1;
        List<JsonNode> cachedEvents = snapshotSyncedExportEvents(roomId);
        if (cachedEvents != null) {
            for (int i = 0; i < cachedEvents.size(); i++) {
                if (!lastReadEventId.equals(cachedEvents.get(i).path("event_id").asText())) continue;
                int count = 0;
                for (int j = i + 1; j < cachedEvents.size(); j++) {
                    if ("m.room.message".equals(cachedEvents.get(j).path("type").asText(null))
                            && !isNoticeMessage(cachedEvents.get(j))) count++;
                }
                return count;
            }
        }
        try {
            String token = getPaginationToken(roomId, null);
            if (token == null)
                return -1;

            int count = 0;
            boolean foundLastRead = false;

            while (token != null && !foundLastRead) {
                String url = homeserverUrl + "/_matrix/client/v3/rooms/"
                        + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                        + "/messages?from=" + URLEncoder.encode(token, StandardCharsets.UTF_8) + "&dir=b&limit=100";
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Authorization", "Bearer " + accessToken)
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200)
                    break;

                JsonNode root = mapper.readTree(resp.body());
                JsonNode chunk = root.path("chunk");
                if (!chunk.isArray() || chunk.size() == 0)
                    break;

                for (JsonNode ev : chunk) {
                    String eventId = ev.path("event_id").asText("");
                    if (eventId.equals(lastReadEventId)) {
                        foundLastRead = true;
                        break;
                    }
                    if ("m.room.message".equals(ev.path("type").asText(null)) && !isNoticeMessage(ev)) {
                        count++;
                    }
                }

                if (foundLastRead || count > 5000)
                    break; // Limit search
                token = root.path("end").asText(null);
            }

            return foundLastRead ? count : -1;
        } catch (Exception e) {
            System.err.println("Error counting unread messages: " + e.getMessage());
            return -1;
        }
    }

    private List<JsonNode> snapshotSyncedExportEvents(String roomId) {
        synchronized (this) {
            if (!roomId.equals(syncedExportRoomId) || syncedExportEvents.isEmpty()) return null;
            return new ArrayList<>(syncedExportEvents.values());
        }
    }

    /**
     * Fetch all messages in a room from lastReadEventId to the latest message.
     */
    public ChatLogsResult fetchUnreadMessages(String roomId, String lastReadEventId, ZoneId zoneId) {
        return fetchUnreadMessages(roomId, lastReadEventId, zoneId, false, null, null);
    }

    public ChatLogsResult fetchUnreadMessages(String roomId, String lastReadEventId, ZoneId zoneId, java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        return fetchUnreadMessages(roomId, lastReadEventId, zoneId, false, abortFlag, null);
    }

    public ChatLogsResult fetchUnreadMessages(String roomId, String lastReadEventId, ZoneId zoneId,
            java.util.concurrent.atomic.AtomicBoolean abortFlag, ProgressCallback progressCallback) {
        return fetchUnreadMessages(roomId, lastReadEventId, zoneId, false, abortFlag, progressCallback);
    }

    public ChatLogsResult fetchUnreadMessages(String roomId, String lastReadEventId, ZoneId zoneId,
            boolean aiFriendlyTimestamps, java.util.concurrent.atomic.AtomicBoolean abortFlag, ProgressCallback progressCallback) {
        return fetchUnreadMessages(roomId, lastReadEventId, zoneId, false, aiFriendlyTimestamps, abortFlag,
                progressCallback);
    }

    public ChatLogsResult fetchUnreadMessages(String roomId, String lastReadEventId, ZoneId zoneId,
            boolean collectImages, boolean aiFriendlyTimestamps, java.util.concurrent.atomic.AtomicBoolean abortFlag,
            ProgressCallback progressCallback) {
        if (lastReadEventId == null)
            return new ChatLogsResult(new ArrayList<>(), null);

        ChatLogsResult cachedResult = fetchUnreadMessagesFromSyncedLog(roomId, lastReadEventId, zoneId,
                collectImages, aiFriendlyTimestamps, abortFlag, progressCallback);
        if (cachedResult != null) return cachedResult;

        List<RawLogLine> rawLines = new ArrayList<>();
        List<RawLogLine> paseoRawLines = collectImages ? new ArrayList<>() : null;
        List<String> imageUrls = collectImages ? new ArrayList<>() : null;
        List<String> imageCaptions = collectImages ? new ArrayList<>() : null;
        List<String> imageEventIds = collectImages ? new ArrayList<>() : null;
        String firstEventId = null;

        try {
            String token = getPaginationToken(roomId, null);
            if (token == null)
                return new ChatLogsResult(formatLogLines(rawLines, zoneId, aiFriendlyTimestamps), null, null, extractEventIds(rawLines));

            boolean foundLastRead = false;

            while (token != null && !foundLastRead) {
                if (abortFlag != null && abortFlag.get()) {
                    System.out.println("fetchUnreadMessages aborted.");
                    break;
                }
                String url = homeserverUrl + "/_matrix/client/v3/rooms/"
                        + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                        + "/messages?from=" + URLEncoder.encode(token, StandardCharsets.UTF_8) + "&dir=b&limit=100";
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Authorization", "Bearer " + accessToken)
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200)
                    break;

                JsonNode root = mapper.readTree(resp.body());
                JsonNode chunk = root.path("chunk");
                if (!chunk.isArray() || chunk.size() == 0)
                    break;

                for (JsonNode ev : chunk) {
                    String eventId = ev.path("event_id").asText("");
                    if (eventId.equals(lastReadEventId)) {
                        foundLastRead = true;
                        break;
                    }
                    if ("m.room.message".equals(ev.path("type").asText(null)) && !isNoticeMessage(ev)) {
                        String body = ev.path("content").path("body").asText(null);
                        String sender = ev.path("sender").asText(null);
                        long originServerTs = ev.path("origin_server_ts").asLong(0);

                        if (sender != null) {
                            String msgtype = ev.path("content").path("msgtype").asText(null);
                            String imageUrl = "m.image".equals(msgtype) ? ev.path("content").path("url").asText(null) : null;
                            if (body == null) {
                                if (collectImages) {
                                    String indexedUrl = imageCache == null ? null : imageCache.imageUrlForEvent(roomId, eventId);
                                    if (indexedUrl != null && !indexedUrl.isBlank()) {
                                        String paseoBody = formatImagePlaceholder(roomId, eventId, indexedUrl, "[image removed]");
                                        imageUrls.add(indexedUrl);
                                        imageCaptions.add(paseoBody);
                                        imageEventIds.add(eventId);
                                        paseoRawLines.add(createRawLogLine(ev, paseoBody, indexedUrl, "[image removed]"));
                                    }
                                }
                                continue;
                            }
                            rawLines.add(createRawLogLine(ev, body));
                            if (collectImages) {
                                String paseoBody = body;
                                if (imageUrl != null && !imageUrl.isEmpty()) {
                                    paseoBody = formatImagePlaceholder(roomId, eventId, imageUrl, body);
                                    imageUrls.add(imageUrl);
                                    imageCaptions.add(paseoBody);
                                    imageEventIds.add(eventId);
                                }
                                paseoRawLines.add(createRawLogLine(ev, paseoBody, imageUrl, body));
                            }
                            firstEventId = eventId;
                        }
                    }
                }

                // Report progress after each batch
                if (progressCallback != null && !rawLines.isEmpty()) {
                    progressCallback.onProgress(rawLines.size(), estimateFormattedTokens(rawLines, zoneId, aiFriendlyTimestamps));
                }

                if (foundLastRead || rawLines.size() > 2000)
                    break; // Safety limit
                token = root.path("end").asText(null);
            }

            Collections.reverse(rawLines);
            if (collectImages) {
                Collections.reverse(paseoRawLines);
                Collections.reverse(imageUrls);
                Collections.reverse(imageCaptions);
                Collections.reverse(imageEventIds);
            }
            ReplyFormattedLogs formatted = formatReplyLogs(rawLines, paseoRawLines, roomId, zoneId,
                    aiFriendlyTimestamps, abortFlag);
            return new ChatLogsResult(formatted.logs, firstEventId, null,
                    imageUrls, imageCaptions, imageEventIds, extractEventIds(rawLines),
                    formatted.paseoLogs,
                    collectImages ? extractEventIds(paseoRawLines) : null,
                    false);
        } catch (Exception e) {
            System.err.println("Error fetching unread messages: " + e.getMessage());
            ReplyFormattedLogs formatted = formatReplyLogs(rawLines, paseoRawLines, roomId, zoneId,
                    aiFriendlyTimestamps, abortFlag);
            return new ChatLogsResult(formatted.logs, null, null,
                    imageUrls, imageCaptions, imageEventIds, extractEventIds(rawLines),
                    formatted.paseoLogs,
                    collectImages ? extractEventIds(paseoRawLines) : null,
                    false);
        }
    }

    /**
     * Estimates prompt tokens using heuristic + self-calibration.
     */
    public static int estimateTokens(String text) {
        return estimateTokens(text, (String) null);
    }

    /** Per-model estimate using that model's tokenizer-family calibration factor. */
    public static int estimateTokens(String text, String model) {
        if (text == null || text.isEmpty()) return 0;
        return TokenCalibrationManager.getInstance().estimateTokens(text, model);
    }

    /**
     * Conservative estimate across candidate models (max calibrated estimate),
     * so gathered history fits the most restrictive tokenizer family.
     */
    public static int estimateTokensConservative(String text, java.util.Collection<String> models) {
        if (text == null || text.isEmpty()) return 0;
        int best = estimateTokens(text);
        if (models != null) {
            for (String m : models) {
                best = Math.max(best, estimateTokens(text, m));
            }
        }
        return best;
    }

    private static int estimateLogLineTokens(String line) {
        return estimateTokens(line + "\n");
    }

    private static int estimateLogLineTokens(String line, String model) {
        return estimateTokens(line + "\n", model);
    }

    /**
     * Unrounded token cost of one formatted line, including the newline joiner.
     * Gather accumulates these into a fractional running total and rounds once at
     * the end: rounding per line would make the total depend on which line happens
     * to carry the date prefix.
     */
    private static double rawLogLineTokens(String line, String model) {
        return TokenCalibrationManager.estimateRawDouble(line + "\n", model)
                * TokenCalibrationManager.getInstance().getFactor(model);
    }

    /**
     * Fetch room history backwards until a token limit is reached.
     */
    public ChatLogsResult fetchRoomHistoryUntilLimit(String roomId, String fromToken, int tokenLimit, boolean includeTimestamp, ZoneId zoneId) {
        return fetchRoomHistoryUntilLimit(roomId, fromToken, tokenLimit, includeTimestamp, zoneId, false, null, null);
    }

    public ChatLogsResult fetchRoomHistoryUntilLimit(String roomId, String fromToken, int tokenLimit, boolean includeTimestamp, ZoneId zoneId, java.util.concurrent.atomic.AtomicBoolean abortFlag) {
        return fetchRoomHistoryUntilLimit(roomId, fromToken, tokenLimit, includeTimestamp, zoneId, false, abortFlag, null);
    }

    public ChatLogsResult fetchRoomHistoryUntilLimit(String roomId, String fromToken, int tokenLimit, boolean includeTimestamp, ZoneId zoneId,
            java.util.concurrent.atomic.AtomicBoolean abortFlag, ProgressCallback progressCallback) {
        return fetchRoomHistoryUntilLimit(roomId, fromToken, tokenLimit, includeTimestamp, zoneId, false, abortFlag, progressCallback);
    }

    public ChatLogsResult fetchRoomHistoryUntilLimit(String roomId, String fromToken, int tokenLimit, boolean includeTimestamp, ZoneId zoneId,
            boolean aiFriendlyTimestamps, java.util.concurrent.atomic.AtomicBoolean abortFlag, ProgressCallback progressCallback) {
        return fetchRoomHistoryUntilLimit(roomId, fromToken, tokenLimit, includeTimestamp, zoneId, aiFriendlyTimestamps, abortFlag, progressCallback, null);
    }

    /**
     * Variant that estimates with a representative model (per-family calibration), so the
     * gathered history fits a specific tokenizer family. Null model = default estimate.
     */
    public ChatLogsResult fetchRoomHistoryUntilLimit(String roomId, String fromToken, int tokenLimit, boolean includeTimestamp, ZoneId zoneId,
            boolean aiFriendlyTimestamps, java.util.concurrent.atomic.AtomicBoolean abortFlag, ProgressCallback progressCallback, String estimateModel) {
        return fetchRoomHistoryUntilLimitForModels(roomId, fromToken, tokenLimit, includeTimestamp, zoneId,
                aiFriendlyTimestamps, abortFlag, progressCallback, java.util.Collections.singletonList(estimateModel));
    }

    /**
     * Variant that caps gathered history against the largest estimate across candidate tokenizer families.
     */
    public ChatLogsResult fetchRoomHistoryUntilLimitForModels(String roomId, String fromToken, int tokenLimit,
            boolean includeTimestamp, ZoneId zoneId, boolean aiFriendlyTimestamps,
            java.util.concurrent.atomic.AtomicBoolean abortFlag, ProgressCallback progressCallback,
            java.util.Collection<String> estimateModels) {
        List<String> logs = new ArrayList<>();
        List<RawLogLine> rawLines = includeTimestamp ? new ArrayList<>() : null;
        String firstEventId = null;
        int currentTokens = 0;
        List<String> models = estimateModels == null || estimateModels.isEmpty()
                ? java.util.Collections.singletonList(null)
                : new ArrayList<>(estimateModels);
        double[] rawTokenTotals = new double[models.size()];
        int[] plainTokenTotals = new int[models.size()];
        // Date of the previously appended line, for grouped timestamp rendering.
        LocalDate appendedPrevDate = null;

        String token = getPaginationToken(roomId, fromToken);

        while (token != null && currentTokens < tokenLimit) {
            if (abortFlag != null && abortFlag.get()) {
                System.out.println("fetchRoomHistoryUntilLimit aborted.");
                break;
            }
            try {
                String messagesUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                        + URLEncoder.encode(roomId, StandardCharsets.UTF_8)
                        + "/messages?from=" + URLEncoder.encode(token, StandardCharsets.UTF_8) + "&dir=b&limit=100";
                HttpRequest msgReq = HttpRequest.newBuilder()
                        .uri(URI.create(messagesUrl))
                        .header("Authorization", "Bearer " + accessToken)
                        .timeout(Duration.ofSeconds(120))
                        .GET()
                        .build();
                HttpResponse<String> msgResp = httpClient.send(msgReq, HttpResponse.BodyHandlers.ofString());
                if (msgResp.statusCode() != 200) {
                    System.out.println("Failed to fetch messages: " + msgResp.statusCode() + " - " + msgResp.body());
                    break;
                }
                JsonNode root = mapper.readTree(msgResp.body());
                JsonNode chunk = root.path("chunk");
                if (!chunk.isArray() || chunk.size() == 0)
                    break;

                boolean reachedLimit = false;
                for (JsonNode ev : chunk) {
                    if (!"m.room.message".equals(ev.path("type").asText(null)) || isNoticeMessage(ev))
                        continue;

                    String body = ev.path("content").path("body").asText(null);
                    String sender = ev.path("sender").asText(null);
                    String eventId = ev.path("event_id").asText(null);
                    if (body != null && sender != null) {
                        if (includeTimestamp) {
                            long originServerTs = ev.path("origin_server_ts").asLong(0);
                            RawLogLine rawLine = createRawLogLine(ev, body);
                            rawLines.add(rawLine);
                            // Running total over appended (newest-first) lines. Each line's
                            // cost depends only on itself and whether it shares a date with
                            // the previously appended line, so accumulating is equivalent to
                            // re-summing the whole prompt every line (covered by
                            // incrementalRunningTotalMatchesFullRecompute). Accumulate
                            // unrounded and round once, otherwise the total would depend on
                            // which line carries the date prefix.
                            double[] lineTokens = new double[models.size()];
                            for (int i = 0; i < models.size(); i++) {
                                lineTokens[i] = formatLogLineRawTokens(rawLine, appendedPrevDate, zoneId,
                                        aiFriendlyTimestamps, models.get(i));
                                rawTokenTotals[i] += lineTokens[i];
                            }
                            appendedPrevDate = Instant.ofEpochMilli(originServerTs).atZone(normalizeZoneId(zoneId)).toLocalDate();
                            int maxTokens = maximumRoundedTotal(rawTokenTotals);
                            if (maxTokens > tokenLimit) {
                                for (int i = 0; i < models.size(); i++) {
                                    rawTokenTotals[i] -= lineTokens[i];
                                }
                                rawLines.remove(rawLines.size() - 1);
                                reachedLimit = true;
                                break;
                            }
                            currentTokens = maxTokens;
                            firstEventId = eventId;
                        } else {
                            String line = "<" + sender + "> " + body;
                            int[] lineTokens = new int[models.size()];
                            int maxTokens = 0;
                            for (int i = 0; i < models.size(); i++) {
                                lineTokens[i] = estimateLogLineTokens(line, models.get(i));
                                maxTokens = Math.max(maxTokens, plainTokenTotals[i] + lineTokens[i]);
                            }
                            if (maxTokens > tokenLimit) {
                                reachedLimit = true;
                                break;
                            }
                            logs.add(line);
                            for (int i = 0; i < models.size(); i++) {
                                plainTokenTotals[i] += lineTokens[i];
                            }
                            currentTokens = maxTokens;
                            firstEventId = eventId;
                        }
                    }
                }

                // Report progress after each batch
                int gatheredCount = includeTimestamp ? rawLines.size() : logs.size();
                if (progressCallback != null && gatheredCount > 0) {
                    progressCallback.onProgress(gatheredCount, currentTokens);
                }

                if (reachedLimit) {
                    break;
                }

                token = root.path("end").asText(null);

            } catch (Exception e) {
                System.out.println("Error fetching room history until limit: " + e.getMessage());
                break;
            }
        }
        if (includeTimestamp) {
            Collections.reverse(rawLines);
            ReplyFormattedLogs formatted = formatReplyLogs(rawLines, null, roomId, zoneId,
                    aiFriendlyTimestamps, abortFlag);
            return trimFormattedLogsToTokenLimit(rawLines, formatted.logs, zoneId,
                    aiFriendlyTimestamps, models, tokenLimit);
        }

        Collections.reverse(logs);
        return new ChatLogsResult(logs, firstEventId);
    }

    private static int maximumRoundedTotal(double[] totals) {
        int best = 0;
        for (double total : totals) {
            best = Math.max(best, (int) Math.ceil(total));
        }
        return best;
    }

    private ChatLogsResult trimFormattedLogsToTokenLimit(List<RawLogLine> rawLines, List<String> formattedLogs,
            ZoneId zoneId, boolean aiFriendlyTimestamps, List<String> models, int tokenLimit) {
        int n = formattedLogs.size();
        if (n == 0 || tokenLimit <= 0) {
            return new ChatLogsResult(formattedLogs, rawLines.isEmpty() ? null : rawLines.get(0).eventId,
                    null, extractEventIds(rawLines));
        }

        List<String> keptLogs = new ArrayList<>(formattedLogs);
        double[] totals = new double[models.size()];
        for (String line : keptLogs) {
            for (int i = 0; i < models.size(); i++) totals[i] += rawLogLineTokens(line, models.get(i));
        }

        int start = 0;
        while (true) {
            if (start > 0 && aiFriendlyTimestamps
                    && keptLogs.get(start).matches("^\\[\\d{1,2}:\\d{2}\\].*")) {
                String line = keptLogs.get(start);
                String date = Instant.ofEpochMilli(rawLines.get(start).timestamp)
                        .atZone(normalizeZoneId(zoneId)).format(AI_DATE_FORMATTER);
                String datedLine = "[" + date + " " + line.substring(1);
                for (int i = 0; i < models.size(); i++) {
                    totals[i] += rawLogLineTokens(datedLine, models.get(i))
                            - rawLogLineTokens(line, models.get(i));
                }
                keptLogs.set(start, datedLine);
            }
            if (maximumRoundedTotal(totals) <= tokenLimit || start >= n - 1) break;
            String dropped = keptLogs.get(start++);
            for (int i = 0; i < models.size(); i++) totals[i] -= rawLogLineTokens(dropped, models.get(i));
        }

        List<RawLogLine> keptRaw = rawLines.subList(start, n);
        return new ChatLogsResult(new ArrayList<>(keptLogs.subList(start, n)), keptRaw.get(0).eventId,
                null, extractEventIds(keptRaw));
    }

    /**
     * Get read receipt for a user in a room
     */
    public EventInfo getReadReceipt(String roomId, String userId) {
        try {
            Map<Long, List<String>> receiptsWithTimestamps = new TreeMap<>(Collections.reverseOrder());

            // Try to get the read receipt from the sync response first
            // Use lightweight filter to avoid 504 timeouts
            String filter = "{\"room\":{\"rooms\":[\"" + roomId + "\"],\"timeline\":{\"limit\":1},\"state\":{\"lazy_load_members\":true},\"ephemeral\":{\"limit\":1}},\"presence\":{\"not_types\":[\"m.presence\"]}}";
            String syncUrl = homeserverUrl + "/_matrix/client/v3/sync?timeout=0&filter=" + URLEncoder.encode(filter, StandardCharsets.UTF_8);
            HttpRequest syncReq = HttpRequest.newBuilder()
                    .uri(URI.create(syncUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> syncResp = httpClient.send(syncReq, HttpResponse.BodyHandlers.ofString());

            if (syncResp.statusCode() == 200) {
                JsonNode root = mapper.readTree(syncResp.body());
                JsonNode roomNode = root.path("rooms").path("join").path(roomId);
                if (!roomNode.isMissingNode()) {
                    JsonNode ephemeral = roomNode.path("ephemeral").path("events");
                    if (ephemeral.isArray()) {
                        for (JsonNode ev : ephemeral) {
                            if ("m.receipt".equals(ev.path("type").asText(null))) {
                                JsonNode content = ev.path("content");
                                Iterator<String> eventIds = content.fieldNames();
                                while (eventIds.hasNext()) {
                                    String eventId = eventIds.next();
                                    JsonNode receiptData = content.path(eventId).path("m.read");
                                    if (receiptData.has(userId)) {
                                        JsonNode timestampNode = receiptData.path(userId);
                                        long timestamp = 0;

                                        if (timestampNode.isObject() && timestampNode.has("ts")) {
                                            timestamp = timestampNode.path("ts").asLong(0);
                                        } else {
                                            timestamp = timestampNode.asLong(0);
                                        }

                                        if (timestamp == 0) {
                                            timestamp = eventId.hashCode();
                                        }

                                        receiptsWithTimestamps
                                                .computeIfAbsent(timestamp, k -> new ArrayList<>())
                                                .add(eventId);
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Also check room account data for the most recent read receipt
            String encodedRoom = URLEncoder.encode(roomId, StandardCharsets.UTF_8);
            String encodedUser = URLEncoder.encode(userId, StandardCharsets.UTF_8);
            String accountDataUrl = homeserverUrl + "/_matrix/client/v3/user/" + encodedUser + "/rooms/" + encodedRoom
                    + "/account_data/m.read";
            HttpRequest accountReq = HttpRequest.newBuilder()
                    .uri(URI.create(accountDataUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> accountResp = httpClient.send(accountReq, HttpResponse.BodyHandlers.ofString());

            if (accountResp.statusCode() == 200) {
                JsonNode accountData = mapper.readTree(accountResp.body());
                String lastRead = accountData.path("event_id").asText(null);
                if (lastRead != null && !lastRead.isEmpty()) {
                    long accountDataTimestamp = Long.MAX_VALUE - 1;
                    receiptsWithTimestamps.computeIfAbsent(accountDataTimestamp, k -> new ArrayList<>())
                            .add(lastRead);
                }
            }

            if (!receiptsWithTimestamps.isEmpty()) {
                Map.Entry<Long, List<String>> firstEntry = receiptsWithTimestamps.entrySet().iterator()
                        .next();
                long ts = firstEntry.getKey();
                if (ts == Long.MAX_VALUE - 1 || ts < 1000000000000L)
                    ts = 0; // Ignore fake hash-based or sentinel timestamps
                return new EventInfo(firstEntry.getValue().get(firstEntry.getValue().size() - 1),
                        ts);
            }

            return null;

        } catch (Exception e) {
            System.out.println("Error getting read receipt: " + e.getMessage());
            return null;
        }
    }

    /**
     * Check if a message is the latest in the room
     */
    public boolean isLatestMessage(String roomId, String eventId) {
        List<JsonNode> cachedEvents = snapshotSyncedExportEvents(roomId);
        if (cachedEvents != null) {
            for (int i = cachedEvents.size() - 1; i >= 0; i--) {
                JsonNode event = cachedEvents.get(i);
                if ("m.room.message".equals(event.path("type").asText(null)) && !isNoticeMessage(event)) {
                    return eventId.equals(event.path("event_id").asText(null));
                }
            }
        }
        try {
            // Use lightweight filter to avoid 504 timeouts
            String filter = "{\"room\":{\"rooms\":[\"" + roomId + "\"],\"timeline\":{\"limit\":1},\"state\":{\"lazy_load_members\":true}},\"presence\":{\"not_types\":[\"m.presence\"]}}";
            String syncUrl = homeserverUrl + "/_matrix/client/v3/sync?timeout=0&filter=" + URLEncoder.encode(filter, StandardCharsets.UTF_8);
            HttpRequest syncReq = HttpRequest.newBuilder()
                    .uri(URI.create(syncUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> syncResp = httpClient.send(syncReq, HttpResponse.BodyHandlers.ofString());

            if (syncResp.statusCode() != 200) {
                return false;
            }

            JsonNode root = mapper.readTree(syncResp.body());
            JsonNode roomNode = root.path("rooms").path("join").path(roomId);
            if (roomNode.isMissingNode()) {
                return false;
            }

            JsonNode timeline = roomNode.path("timeline").path("events");
            if (timeline.isArray() && timeline.size() > 0) {
                for (int i = timeline.size() - 1; i >= 0; i--) {
                    JsonNode ev = timeline.get(i);
                    if ("m.room.message".equals(ev.path("type").asText(null)) && !isNoticeMessage(ev)) {
                        String latestEventId = ev.path("event_id").asText(null);
                        return eventId.equals(latestEventId);
                    }
                }
            }

            return false;

        } catch (Exception e) {
            System.out.println("Error checking if message is latest: " + e.getMessage());
            return false;
        }
    }

    /**
     * Get pagination token from sync response
     */
    private String getPaginationToken(String roomId, String providedToken) {
        if (providedToken != null) {
            return providedToken;
        }

        try {
            // Use lightweight filter to avoid 504 timeouts
            String filter = "{\"room\":{\"rooms\":[\"" + roomId + "\"],\"timeline\":{\"limit\":1},\"state\":{\"lazy_load_members\":true}},\"presence\":{\"not_types\":[\"m.presence\"]}}";
            String syncUrl = homeserverUrl + "/_matrix/client/v3/sync?timeout=0&filter=" + URLEncoder.encode(filter, StandardCharsets.UTF_8);
            HttpRequest syncReq = HttpRequest.newBuilder()
                    .uri(URI.create(syncUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> syncResp = httpClient.send(syncReq, HttpResponse.BodyHandlers.ofString());
            if (syncResp.statusCode() == 200) {
                JsonNode root = mapper.readTree(syncResp.body());
                return root.path("next_batch").asText(null);
            }
        } catch (Exception ignore) {
            // ignore
        }
        return null;
    }
}

final class RawLogLine {
    final long timestamp;
    final String sender;
    final String body;
    final String eventId;
    final String replyToEventId;
    final String msgType;
    final String imageUrl;
    final String imageCaption;

    RawLogLine(long timestamp, String sender, String body, String eventId) {
        this(timestamp, sender, body, eventId, null, null, null, null);
    }

    RawLogLine(long timestamp, String sender, String body, String eventId, String replyToEventId,
            String msgType, String imageUrl, String imageCaption) {
        this.timestamp = timestamp;
        this.sender = sender;
        this.body = body;
        this.eventId = eventId;
        this.replyToEventId = replyToEventId;
        this.msgType = msgType;
        this.imageUrl = imageUrl;
        this.imageCaption = imageCaption;
    }
}
