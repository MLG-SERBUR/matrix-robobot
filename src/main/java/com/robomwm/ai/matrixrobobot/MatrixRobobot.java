package com.robomwm.ai.matrixrobobot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Architecture:
 * - MatrixRobobot: Sync loop, !last command, room management
 * - MatrixClient: Matrix protocol HTTP interactions
 * - RoomHistoryManager: Chat history fetching and pagination
 * - LastMessageService: !last command implementation
 * - RoomManagementService: Join/leave/cleanup logic
 * - CommandDispatcher: Routing for other commands (export, search, etc.)
 */

public class MatrixRobobot {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Config {
        public String homeserver;
        public String accessToken;
        public String commandRoomId;
        public String exportRoomId;
        public String cerebrasApiKey;
        public String groqApiKey;
        public String openrouterApiKey;
        public String freeLlmApiKey;
        public String ollamaProxyApiKey;
        public String ollamaProxyUrl;
        public java.util.List<String> cerebrasModels;
        public java.util.List<String> groqModels;
        public java.util.List<String> openrouterModels;
        public java.util.List<String> freeLlmModels;
        public java.util.List<String> ollamaProxyModels;
        public String geminiApiKey;
        public String mistralApiKey;
        public String zaiApiKey;
        public String cloudflareApiKey;
        public String cloudflareAccountId;
        public String ollamaApiKey;
        public String sambaNovaApiKey;
        public java.util.List<String> geminiModels;
        public java.util.List<String> mistralModels;
        public java.util.List<String> zaiModels;
        public java.util.List<String> cloudflareModels;
        public java.util.List<String> ollamaModels;
        public java.util.List<String> sambaNovaModels;
        public String paseoProvider;
        public java.util.List<String> paseoFallbackProviders;
        // Each entry: "provider:model", e.g. "groq:qwen/qwen3.8-27b". Tried in order.
        public java.util.List<String> imageSummaryModels;
        public java.util.List<ScheduledDmService.ScheduledDm> scheduledDms;
    }

    private static final String DEFAULT_PASEO_PROVIDER = "opencode/hy4-flash-free";
    private static final java.util.List<String> DEFAULT_PASEO_FALLBACK_PROVIDERS = java.util.List.of(
            "opencode/deepseek-v4.1-flash-free", "opencode/iceman-free", "opencode/muse-ember-1.1-free");
    private static final String DEFAULT_IMAGE_SUMMARY_TARGET = "groq:qwen/qwen3.8-27b";
    private static final Map<String, AtomicBoolean> runningOperations = new ConcurrentHashMap<>();

    public static void main(String[] args) {
        try {
            runBot(args);
        } catch (Throwable t) {
            // An unhandled startup failure (e.g. DNS not yet available at boot)
            // must not leave the JVM lingering after main dies, or the service
            // manager would never see an exit and Restart=always would not fire.
            t.printStackTrace();
            System.err.println("Matrix Robobot failed to start. Exiting so the service manager can restart us.");
            System.exit(1);
        }
    }

    private static void runBot(String[] args) throws Exception {
        String configPath = args.length > 0 ? args[0] : "config.json";
        Config config = loadConfig(configPath);

        if (config == null) {
            System.err.println("Failed to load configuration from: " + configPath);
            System.exit(2);
        }

        String url = config.homeserver.endsWith("/")
                ? config.homeserver.substring(0, config.homeserver.length() - 1)
                : config.homeserver;

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1200))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        ObjectMapper mapper = new ObjectMapper();

        AIService.ExtraProviders extraProviders = new AIService.ExtraProviders(
                config.geminiApiKey, config.mistralApiKey, config.zaiApiKey,
                config.cloudflareApiKey, config.cloudflareAccountId, config.ollamaApiKey, config.sambaNovaApiKey,
                config.geminiModels, config.mistralModels, config.zaiModels,
                config.cloudflareModels, config.ollamaModels, config.sambaNovaModels);

        // Initialize services
        MatrixClient matrixClient = new MatrixClient(client, mapper, url, config.accessToken);
        RoomHistoryManager historyManager = new RoomHistoryManager(client, mapper, url, config.accessToken);
        historyManager.setSyncedExportRoomId(config.exportRoomId);
        TimezoneService timezoneService = new TimezoneService(mapper);
        LastMessageService lastMessageService = new LastMessageService(matrixClient, historyManager, timezoneService);
        RoomManagementService roomMgmt = new RoomManagementService(matrixClient, client, mapper, url,
                config.accessToken);
        TextSearchService textSearchService = new TextSearchService(matrixClient, historyManager, client, mapper, url,
                config, runningOperations);
        String paseoProvider = config.paseoProvider == null || config.paseoProvider.isBlank()
                ? DEFAULT_PASEO_PROVIDER : config.paseoProvider;
        java.util.List<String> paseoFallbackProviders = config.paseoFallbackProviders == null
                || config.paseoFallbackProviders.isEmpty()
                        ? DEFAULT_PASEO_FALLBACK_PROVIDERS : config.paseoFallbackProviders;
        MatrixImageCache matrixImageCache = new MatrixImageCache(client, url, config.accessToken);
        Map<String, String> imageSummaryKeys = new HashMap<>();
        imageSummaryKeys.put("groq", config.groqApiKey);
        imageSummaryKeys.put("ollama-cloud", config.ollamaApiKey);
        imageSummaryKeys.put("openrouter", config.openrouterApiKey);
        imageSummaryKeys.put("gemini", config.geminiApiKey);
        imageSummaryKeys.put("mistral", config.mistralApiKey);
        imageSummaryKeys.put("zai", config.zaiApiKey);
        imageSummaryKeys.put("samba-nova", config.sambaNovaApiKey);
        java.util.List<String> summarySpecs = config.imageSummaryModels == null || config.imageSummaryModels.isEmpty()
                ? java.util.List.of(DEFAULT_IMAGE_SUMMARY_TARGET) : config.imageSummaryModels;
        java.util.List<ImageSummaryService.Target> imageSummaryTargets = new java.util.ArrayList<>();
        for (String spec : summarySpecs) {
            int sep = spec == null ? -1 : spec.indexOf(':');
            ImageSummaryService.Target target = sep > 0
                    ? ImageSummaryService.resolveTarget(spec.substring(0, sep), spec.substring(sep + 1),
                            imageSummaryKeys.get(spec.substring(0, sep).trim().toLowerCase(java.util.Locale.ROOT)))
                    : null;
            if (target == null) {
                System.err.println("ImageGuess: skipped invalid or keyless target \"" + spec + "\"");
            } else {
                imageSummaryTargets.add(target);
            }
        }
        ImageSummaryService imageSummaryService = new ImageSummaryService(client, mapper, imageSummaryTargets,
                Paths.get("data", "image-summaries.json"));
        matrixImageCache.setSummaryService(imageSummaryService);
        ImageCaptionReplyService imageCaptionReplyService = new ImageCaptionReplyService(matrixClient,
                Paths.get("data", "image-caption-replies-enabled.json"));
        ExecutorService captionReplyExecutor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "image-caption-reply");
            thread.setDaemon(true);
            return thread;
        });
        matrixImageCache.setCaptionListener((roomId, eventId, caption) ->
                captionReplyExecutor.execute(() -> imageCaptionReplyService.sendCaption(roomId, eventId, caption)));
        historyManager.setImageCache(matrixImageCache);
        PaseoDaemonClient paseoClient = new PaseoDaemonClient(
                java.util.List.of("node", "paseo-bridge/paseo-bridge.mjs"), paseoProvider,
                paseoFallbackProviders,
                System.getProperty("user.dir"));
        AIService aiService = new AIService(client, mapper, url, config.accessToken,
                config.cerebrasApiKey, config.groqApiKey, config.openrouterApiKey, config.freeLlmApiKey,
                config.ollamaProxyApiKey, config.ollamaProxyUrl,
                config.cerebrasModels, config.groqModels, config.openrouterModels,
                config.freeLlmModels, config.ollamaProxyModels, extraProviders, paseoClient, matrixImageCache,
                historyManager);
        SemanticSearchService semanticSearchService = new SemanticSearchService(client, mapper, url,
                config.accessToken);
        CommandDispatcher dispatcher = new CommandDispatcher(client, mapper, url, config.accessToken,
                config.commandRoomId, config.exportRoomId, historyManager, runningOperations, textSearchService,
                aiService, semanticSearchService, timezoneService, imageCaptionReplyService);

        // NEW: AutoLastService with explicit HttpClient passed
        AutoLastService autoLastService = new AutoLastService(matrixClient, lastMessageService, aiService,
                timezoneService, historyManager, client, mapper, url, config.accessToken, config.commandRoomId);
        
        // NEW: PleadService for 🥺 reactions
        PleadService pleadService = new PleadService(matrixClient);
        pleadService.setLifeReactService(new LifeReactService(matrixClient));
        
        // NEW: OkReactionService for consecutive "ok" reactions
        OkReactionService okReactionService = new OkReactionService(matrixClient);
        // NEW: ShushReactionService for consecutive "Shush" reactions
        ShushReactionService shushReactionService = new ShushReactionService(matrixClient);
        // NEW: DowntimeVerificationService for @autoplayerbot:matrix.org reports
        DowntimeVerificationService downtimeService = new DowntimeVerificationService(matrixClient);

        ScheduledDmService scheduledDmService = new ScheduledDmService(matrixClient);
        scheduledDmService.start(config.scheduledDms);

        String userId = matrixClient.getUserId();

        Path syncCheckpoint = Paths.get("data", "matrix-sync-checkpoint.json");
        String since = loadSyncCheckpoint(syncCheckpoint, mapper, url, config.exportRoomId);
        if (since == null) historyManager.clearSyncedExportEvents();
        matrixImageCache.pruneOlderThan(Duration.ofDays(14));
        System.out.println(since == null
                ? "Starting /sync loop (deleted existing data/matrix-export-room.jsonl;"
                        + " establishing export log from current timeline)"
                : "Starting /sync loop (resuming saved sync position)");
        System.out.println("Command room: " + config.commandRoomId);
        System.out.println("Export room: " + config.exportRoomId);

        roomMgmt.cleanupAbandonedDMs(config.commandRoomId, config.exportRoomId);

        long currentSleepMs = 2000;
        final long initialBackoffMs = 60000;
        final long maxBackoffMs = 300000;
        long botStartedAt = System.currentTimeMillis();
        Set<String> handledCaptionEventIds = newBoundedEventIdSet(4096);

        while (true) {
            try {
                boolean initialBootstrapSync = (since == null);
                // Use a lightweight filter to minimize sync payload and avoid 504 timeouts
                String filter = initialBootstrapSync
                    ? "{\"room\":{\"timeline\":{\"limit\":1},\"state\":{\"lazy_load_members\":true}},\"presence\":{\"not_types\":[\"m.presence\"]}}"
                    : "";
                String syncUrl = url + "/_matrix/client/v3/sync?timeout=30000"
                        + (since != null ? "&since=" + URLEncoder.encode(since, StandardCharsets.UTF_8) : "")
                        + (!filter.isEmpty() ? "&filter=" + URLEncoder.encode(filter, StandardCharsets.UTF_8) : "");

                HttpRequest syncReq = HttpRequest.newBuilder()
                        .uri(URI.create(syncUrl))
                        .header("Authorization", "Bearer " + config.accessToken)
                        .timeout(Duration.ofSeconds(300))
                        .GET()
                        .build();

                HttpResponse<String> syncResp = client.send(syncReq, HttpResponse.BodyHandlers.ofString());
                if (syncResp.statusCode() != 200) {
                    System.out.println("/sync returned: " + syncResp.statusCode());
                    if (syncResp.statusCode() == 400 && since != null) {
                        System.err.println("Saved Matrix sync position was rejected; deleted existing"
                                + " data/matrix-export-room.jsonl and rebuilding export log.");
                        since = null;
                        Files.deleteIfExists(syncCheckpoint);
                        historyManager.clearSyncedExportEvents();
                    }
                    Thread.sleep(2000);
                    continue;
                }

                JsonNode root = mapper.readTree(syncResp.body());
                String nextSince = root.path("next_batch").asText(since);

                // Handle invites
                JsonNode inviteRooms = root.path("rooms").path("invite");
                Iterator<String> inviteRoomIds = inviteRooms.fieldNames();
                while (inviteRoomIds.hasNext()) {
                    String roomId = inviteRoomIds.next();
                    System.out.println("Invited to room: " + roomId);
                    roomMgmt.handleInvitedRoom(roomId);
                }

                // Handle leaves
                JsonNode leaveRooms = root.path("rooms").path("leave");
                Iterator<String> leaveRoomIds = leaveRooms.fieldNames();
                while (leaveRoomIds.hasNext()) {
                    String roomId = leaveRoomIds.next();
                    System.out.println("User left room: " + roomId);
                    roomMgmt.handleUserLeftRoom(roomId, config.commandRoomId, config.exportRoomId);
                }

                // Process rooms
                JsonNode rooms = root.path("rooms").path("join");
                Iterator<String> roomIds = rooms.fieldNames();
                while (roomIds.hasNext()) {
                    String roomId = roomIds.next();
                    JsonNode roomNode = rooms.path(roomId);
                    JsonNode timelineNode = roomNode.path("timeline");
                    if (roomId.equals(config.exportRoomId)) {
                        processExportRoomTimeline(historyManager, matrixImageCache, dispatcher, roomId,
                                timelineNode, config.exportRoomId, userId, botStartedAt,
                                initialBootstrapSync, handledCaptionEventIds);
                    }

                    // NEW: Process Ephemeral Events (Read Receipts)
                    JsonNode ephemeralEvents = roomNode.path("ephemeral").path("events");
                    autoLastService.processEphemeralEvents(roomId, ephemeralEvents, config.exportRoomId);

                    if (roomId.equals(config.exportRoomId)) {
                        continue;
                    }

                    String prevBatch = timelineNode.path("prev_batch").asText(null);
                    JsonNode timeline = timelineNode.path("events");

                    if (timeline.isArray()) {
                        for (JsonNode ev : timeline) {
                            if (!"m.room.message".equals(ev.path("type").asText(null)))
                                continue;

                            String body = ev.path("content").path("body").asText(null);
                            String sender = ev.path("sender").asText(null);
                            if (body == null)
                                continue;

                            String eventId = ev.path("event_id").asText(null);
                            String msgtype = ev.path("content").path("msgtype").asText(null);
                            if ("m.notice".equals(msgtype))
                                continue;
                            String trimmed = body.trim();
                            String responseRoomId = roomId;

                            if (userId != null && userId.equals(sender))
                                continue;
                            
                            // Process emojis via PleadService
                            pleadService.processMessage(roomId, eventId, body, sender);
                            
                            // Process consecutive "ok" messages
                            okReactionService.processMessage(roomId, eventId, body, sender, msgtype);

                            // Process consecutive "Shush" messages
                            shushReactionService.processMessage(roomId, eventId, body, sender, msgtype);
                            // Verify @autoplayerbot downtime reports in export room
                            downtimeService.processMessage(roomId, eventId, body, sender, config.exportRoomId);

                            // PRIMARY: !last command
                            if ("!last".equals(trimmed)) {
                                System.out.println("Received !last command in " + roomId + " from " + sender);
                                final String finalSender = sender;
                                new Thread(() -> lastMessageService.sendLastMessageAndReadReceipt(config.exportRoomId,
                                        finalSender, responseRoomId)).start();
                            }
                            // NEW: !autolast command
                            else if (trimmed.startsWith("!autolast")) {
                                System.out.println("Received !autolast command from " + sender);
                                boolean isPublic = trimmed.contains("public");
                                autoLastService.toggleAutoLast(sender, responseRoomId, isPublic);
                            }
                            // NEW: !autotldr command
                            else if (trimmed.startsWith("!autotldr")) {
                                System.out.println("Received !autotldr command from " + sender);
                                boolean isPublic = trimmed.contains("public");
                                autoLastService.toggleAutoTldr(sender, responseRoomId, isPublic);
                            }
                            // NEW: !plead command
                            else if ("!plead".equals(trimmed)) {
                                System.out.println("Received !plead command from " + sender);
                                pleadService.togglePlead(responseRoomId);
                            }
                            // !ping for diagnostics
                            else if ("!ping".equals(trimmed)) {
                                System.out.println("Received !ping command in " + roomId + " from " + sender);
                                long messageTimestamp = ev.path("origin_server_ts").asLong(System.currentTimeMillis());
                                long latencyMs = System.currentTimeMillis() - messageTimestamp;
                                matrixClient.sendText(responseRoomId, "Pong! (ping took " + latencyMs + " ms)");
                            }
                            // All other commands
                            else {
                                // Strip Matrix reply fallback for !ask reply detection
                                String actualBodyForAsk = trimmed;
                                if (actualBodyForAsk.startsWith("> ")) {
                                    int fallbackEnd = actualBodyForAsk.indexOf("\n\n");
                                    if (fallbackEnd != -1) {
                                        actualBodyForAsk = actualBodyForAsk.substring(fallbackEnd + 2).trim();
                                    } else {
                                        String[] lines = actualBodyForAsk.split("\n");
                                        StringBuilder sb = new StringBuilder();
                                        for (String line : lines) {
                                            if (!line.startsWith("> ")) {
                                                sb.append(line).append("\n");
                                            }
                                        }
                                        actualBodyForAsk = sb.toString().trim();
                                    }
                                }
                                boolean isAskReplyHandled = false;
                                if (CommandDispatcher.isAskCommand(actualBodyForAsk)) {
                                    JsonNode relatesToForAsk = ev.path("content").path("m.relates_to");
                                    JsonNode inReplyToForAsk = relatesToForAsk.path("m.in_reply_to");
                                    String replyToEventIdForAsk = inReplyToForAsk.path("event_id").asText(null);
                                    if (replyToEventIdForAsk != null) {
                                        JsonNode originalEvent = matrixClient.getEvent(roomId, replyToEventIdForAsk);
                                        if (originalEvent != null) {
                                            String origSender = originalEvent.path("sender").asText(null);
                                            if (userId != null && userId.equals(origSender)) {
                                                JsonNode context = originalEvent.path("content").path("ai.matrixrobobot.context");
                                                if (!context.isMissingNode() && !context.isNull() && context.isObject()) {
                                                    String ctxStart = context.path("startEventId").asText(null);
                                                    String ctxEnd = context.path("endEventId").asText(null);
                                                    if ("null".equals(ctxStart)) ctxStart = null;
                                                    if ("null".equals(ctxEnd)) ctxEnd = null;
                                                    if (ctxEnd == null && ctxStart != null) {
                                                        ctxEnd = ctxStart;
                                                    }
                                                    String ctxPaseoAgentId = context.path("paseoAgentId").asText(null);
                                                    if ("null".equals(ctxPaseoAgentId) || (ctxPaseoAgentId != null && ctxPaseoAgentId.isEmpty())) ctxPaseoAgentId = null;
                                                    if (ctxStart != null && !ctxStart.isEmpty() && ctxEnd != null && !ctxEnd.isEmpty()) {
                                                        String ctxRoom = context.path("exportRoomId").asText(config.exportRoomId);
                                                        boolean ctxFiltered = context.path("filtered").asBoolean(false);
                                                        String ctxTimezone = context.path("timezone").asText(null);
                                                        if ("null".equals(ctxTimezone)) ctxTimezone = null;
                                                        System.out.println("!ask reply to bot detected (filtered=" + ctxFiltered + ", timezone=" + ctxTimezone + ", paseoAgent=" + (ctxPaseoAgentId != null) + ")! Using bounded context...");
                                                        AtomicBoolean abortFlag = new AtomicBoolean(false);
                                                        runningOperations.put(sender, abortFlag);
                                                        final int fHours = Integer.MAX_VALUE;
                                                        final int fMax = Integer.MAX_VALUE;
                                                        final String fPaseoAgentId = ctxPaseoAgentId;
                                                        final String fStart = ctxStart;
                                                        final String fEnd = ctxEnd;
                                                        final String fRoom = ctxRoom;
                                                        final boolean fFiltered = ctxFiltered;
                                                        final String fTimezone = ctxTimezone;
                                                        String question = actualBodyForAsk.replaceFirst("^!ask\\s*", "").trim();
                                                        if (question.isEmpty()) question = null;
                                                        final String fQuestion = question;
                                                        new Thread(() -> {
                                                            try {
                                                                java.time.ZoneId zoneId = null;
                                                                if (fTimezone != null && !fTimezone.isEmpty()) {
                                                                    try {
                                                                        zoneId = java.time.ZoneId.of(fTimezone);
                                                                    } catch (Exception e) {
                                                                        System.out.println("Invalid timezone in context: " + fTimezone + ", falling back to sender timezone");
                                                                    }
                                                                }
                                                                if (zoneId == null) {
                                                                    zoneId = timezoneService.getZoneIdForUser(sender);
                                                                }
                                                                if (zoneId == null) zoneId = java.time.ZoneId.of("UTC");
                                                                if (fPaseoAgentId != null && aiService.tryPaseoFollowUp(responseRoomId, fRoom, fStart, fEnd, fFiltered, zoneId, fPaseoAgentId, fQuestion, abortFlag)) {
                                                                    return;
                                                                }
                                                                if (fFiltered) {
                                                                    aiService.queryAIFiltered(responseRoomId, fRoom, fHours, null, fQuestion, fStart, fEnd, true, zoneId, fMax, AIService.Prompts.ASK_PREFIX, abortFlag, AIService.Backend.AUTO);
                                                                } else {
                                                                    aiService.queryAI(responseRoomId, fRoom, fHours, null, fQuestion, fStart, fEnd, true, zoneId, fMax, AIService.Prompts.ASK_PREFIX, abortFlag, AIService.Backend.AUTO);
                                                                }
                                                            } finally {
                                                                runningOperations.remove(sender);
                                                            }
                                                        }).start();
                                                        isAskReplyHandled = true;
                                                    } else {
                                                        // Unbounded (!ask output carries start=null): still use
                                                        // metadata (room/filter/timezone) with fresh token-limited gather.
                                                        String ctxRoom = context.path("exportRoomId").asText(config.exportRoomId);
                                                        boolean ctxFiltered = context.path("filtered").asBoolean(false);
                                                        String ctxTimezone = context.path("timezone").asText(null);
                                                        if ("null".equals(ctxTimezone)) ctxTimezone = null;
                                                        System.out.println("!ask reply to bot detected (unbounded, filtered=" + ctxFiltered + ", timezone=" + ctxTimezone + ", paseoAgent=" + (ctxPaseoAgentId != null) + ")! Using metadata with fresh gather...");
                                                        AtomicBoolean abortFlag = new AtomicBoolean(false);
                                                        runningOperations.put(sender, abortFlag);
                                                        final String fRoom = ctxRoom;
                                                        final boolean fFiltered = ctxFiltered;
                                                        final String fTimezone = ctxTimezone;
                                                        final String fCtxStart = ctxStart;
                                                        final String fCtxEnd = ctxEnd;
                                                        final String fPaseoAgentId = ctxPaseoAgentId;
                                                        String question = actualBodyForAsk.replaceFirst("^!ask\\s*", "").trim();
                                                        if (question.isEmpty()) question = null;
                                                        final String fQuestion = question;
                                                        new Thread(() -> {
                                                            try {
                                                                java.time.ZoneId zoneId = null;
                                                                if (fTimezone != null && !fTimezone.isEmpty()) {
                                                                    try {
                                                                        zoneId = java.time.ZoneId.of(fTimezone);
                                                                    } catch (Exception e) {
                                                                        System.out.println("Invalid timezone in context: " + fTimezone + ", falling back to sender timezone");
                                                                    }
                                                                }
                                                                if (zoneId == null) {
                                                                    zoneId = timezoneService.getZoneIdForUser(sender);
                                                                }
                                                                if (zoneId == null) zoneId = java.time.ZoneId.of("UTC");
                                                                if (fPaseoAgentId != null && aiService.tryPaseoFollowUp(responseRoomId, fRoom, fCtxStart, fCtxEnd, fFiltered, zoneId, fPaseoAgentId, fQuestion, abortFlag)) {
                                                                    return;
                                                                }
                                                                if (fFiltered) {
                                                                    aiService.queryAskFiltered(responseRoomId, fRoom, null, fQuestion, AIService.Prompts.ASK_PREFIX, abortFlag, null, AIService.AI_TIMEOUT_SECONDS, AIService.Backend.AUTO, zoneId);
                                                                } else {
                                                                    aiService.queryAsk(responseRoomId, fRoom, null, fQuestion, AIService.Prompts.ASK_PREFIX, abortFlag, null, AIService.AI_TIMEOUT_SECONDS, AIService.Backend.AUTO, zoneId);
                                                                }
                                                            } finally {
                                                                runningOperations.remove(sender);
                                                            }
                                                        }).start();
                                                        isAskReplyHandled = true;
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                if (!isAskReplyHandled) {
                                    // For !ask replies that were not bounded, use stripped body so fallback is removed
                                    String dispatchBody = CommandDispatcher.isAskCommand(actualBodyForAsk) ? actualBodyForAsk : trimmed;
                                    dispatcher.dispatchCommand(dispatchBody, roomId, sender, prevBatch, responseRoomId,
                                            config.exportRoomId);
                                }
                            }
                        }
                    }
                }
                if (nextSince != null && !nextSince.isEmpty()) {
                    saveSyncCheckpoint(syncCheckpoint, mapper, url, config.exportRoomId, nextSince);
                    since = nextSince;
                }
                currentSleepMs = 2000; // Reset backoff on success

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                System.err.println("Error during sync loop (" + e.getClass().getSimpleName() + "): " + e.getMessage());
                if (e.getCause() != null) {
                    System.err.println(
                            "  Cause: " + e.getCause().getClass().getSimpleName() + ": " + e.getCause().getMessage());
                }
                e.printStackTrace();
                try {
                    System.out.println("Sleeping for " + (currentSleepMs / 1000) + " seconds before retrying...");
                    Thread.sleep(currentSleepMs);
                    if (currentSleepMs < initialBackoffMs) {
                        currentSleepMs = initialBackoffMs;
                    } else {
                        currentSleepMs = Math.min(maxBackoffMs, currentSleepMs * 2);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    static void processExportRoomTimeline(RoomHistoryManager historyManager, MatrixImageCache matrixImageCache,
            CommandDispatcher dispatcher, String roomId, JsonNode timelineNode, String exportRoomId,
            String userId, long botStartedAt, boolean initialBootstrapSync, Set<String> handledCaptionEventIds) {
        if (timelineNode.path("limited").asBoolean(false)) {
            // /sync dropped older timeline events from this batch. Preserve only the
            // contiguous suffix; unread anchors outside it will use history fallback.
            System.out.println("Export room /sync timeline limited=true; deleted existing"
                    + " data/matrix-export-room.jsonl and keeping only the recent batch");
            historyManager.clearSyncedExportEvents();
        }
        JsonNode exportEvents = timelineNode.path("events");
        historyManager.recordSyncedExportEvents(roomId, exportEvents);
        if (!exportEvents.isArray()) return;
        for (JsonNode event : exportEvents) {
            if ("m.room.redaction".equals(event.path("type").asText(null))) {
                handleImageRedaction(historyManager, matrixImageCache, roomId, event);
            }
        }
        String prevBatch = timelineNode.path("prev_batch").asText(null);
        for (JsonNode event : exportEvents) {
            if (!"m.room.message".equals(event.path("type").asText(null))) continue;
            JsonNode content = event.path("content");
            if ("m.notice".equals(content.path("msgtype").asText(null))) continue;
            long originServerTs = event.path("origin_server_ts").asLong(0L);
            boolean postStartEvent = !initialBootstrapSync && originServerTs >= botStartedAt;
            if (postStartEvent && "m.image".equals(content.path("msgtype").asText(null))) {
                String eventId = event.path("event_id").asText(null);
                boolean allowCaptionReply = eventId != null && !eventId.isBlank()
                        && (handledCaptionEventIds == null || handledCaptionEventIds.add(eventId));
                matrixImageCache.prefetch(roomId, eventId, event.path("sender").asText(null), originServerTs,
                        content.path("url").asText(null), allowCaptionReply);
            } else if (postStartEvent) {
                String body = content.path("body").asText(null);
                String sender = event.path("sender").asText(null);
                String command = body == null ? "" : body.trim();
                if ((userId == null || !userId.equals(sender))
                        && command.matches("!captions?(?:\\s+.*)?")) {
                    dispatcher.dispatchCommand(command, roomId, sender, prevBatch, roomId, exportRoomId);
                }
            }
        }
    }

    static void handleImageRedaction(RoomHistoryManager historyManager, MatrixImageCache matrixImageCache,
            String roomId, JsonNode redactionEvent) {
        if (historyManager == null || matrixImageCache == null || roomId == null || redactionEvent == null) return;
        String redactor = redactionEvent.path("sender").asText(null);
        String targetEventId = redactionEvent.path("redacts").asText(null);
        if (targetEventId == null || targetEventId.isBlank()) {
            targetEventId = redactionEvent.path("content").path("redacts").asText(null);
        }
        if (redactor == null || redactor.isBlank() || targetEventId == null || targetEventId.isBlank()) return;

        JsonNode target = historyManager.getRoomEvent(roomId, targetEventId);
        if (target == null) return;
        if (!"m.room.message".equals(target.path("type").asText(null))) return;
        String author = target.path("sender").asText(null);
        if (author == null || author.isBlank() || redactor.equals(author)) return;

        String imageUrl = "m.image".equals(target.path("content").path("msgtype").asText(null))
                ? target.path("content").path("url").asText(null) : null;
        if (imageUrl == null || imageUrl.isBlank()) imageUrl = matrixImageCache.imageUrlForEvent(roomId, targetEventId);
        if (imageUrl == null || imageUrl.isBlank()) return;
        if (matrixImageCache.deleteRedactedImage(roomId, targetEventId, imageUrl)) {
            System.out.println("Deleted AI image guess and cached image " + targetEventId + " in " + roomId
                    + " after redaction by " + redactor);
        }
    }

    static Set<String> newBoundedEventIdSet(int maxEntries) {
        return Collections.newSetFromMap(new LinkedHashMap<String, Boolean>(128, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > maxEntries;
            }
        });
    }

    private static String loadSyncCheckpoint(Path path, ObjectMapper mapper, String homeserver, String exportRoomId) {
        if (!Files.exists(path)) return null;
        try {
            JsonNode checkpoint = mapper.readTree(Files.readString(path));
            if (!homeserver.equals(checkpoint.path("homeserver").asText())
                    || !exportRoomId.equals(checkpoint.path("exportRoomId").asText())) return null;
            return checkpoint.path("nextBatch").asText(null);
        } catch (Exception e) {
            System.err.println("Failed to load Matrix sync checkpoint: " + e.getMessage());
            return null;
        }
    }

    private static void saveSyncCheckpoint(Path path, ObjectMapper mapper, String homeserver, String exportRoomId,
            String nextBatch) throws Exception {
        Files.createDirectories(path.getParent());
        var checkpoint = mapper.createObjectNode();
        checkpoint.put("homeserver", homeserver);
        checkpoint.put("exportRoomId", exportRoomId);
        checkpoint.put("nextBatch", nextBatch);
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(temporary, mapper.writeValueAsString(checkpoint));
        Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static Config loadConfig(String configPath) {
        try {
            String content = new String(Files.readAllBytes(Paths.get(configPath)));
            ObjectMapper mapper = new ObjectMapper();
            return mapper.readValue(content, Config.class);
        } catch (Exception e) {
            System.err.println("Error loading config from " + configPath + ": " + e.getMessage());
            return null;
        }
    }
}
