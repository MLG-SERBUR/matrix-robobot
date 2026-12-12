package com.robomwm.ai.matrixrobobot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handles all Matrix protocol interactions including sending messages,
 * getting user info, managing room state, etc.
 */
public class MatrixClient {
    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final String homeserverUrl;
    private final String accessToken;
    private final Map<String, String> displayNameCache = new ConcurrentHashMap<>();
    private MatrixMessageQueue messageQueue;

    public MatrixClient(HttpClient httpClient, ObjectMapper mapper, String homeserverUrl, String accessToken) {
        this.httpClient = httpClient;
        this.mapper = mapper;
        this.homeserverUrl = homeserverUrl.endsWith("/")
                ? homeserverUrl.substring(0, homeserverUrl.length() - 1)
                : homeserverUrl;
        this.accessToken = accessToken;
        // Initialize message queue - will be lazily created on first use
        this.messageQueue = null;
    }
    
    /**
     * Get or create the message queue for this client
     */
    private MatrixMessageQueue getMessageQueue() {
        if (messageQueue == null) {
            messageQueue = MatrixMessageQueue.getInstance(httpClient, mapper, homeserverUrl, accessToken);
        }
        return messageQueue;
    }

    /**
     * Get the current user's ID
     */
    public String getUserId() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(homeserverUrl + "/_matrix/client/v3/account/whoami"))
                    .header("Authorization", "Bearer " + accessToken)
                    .timeout(Duration.ofSeconds(120))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode root = mapper.readTree(response.body());
                String userId = root.path("user_id").asText(null);
                if (userId != null) {
                    System.out.println("Detected user id: " + userId);
                }
                return userId;
            } else {
                System.out.println("whoami returned: " + response.statusCode());
            }
        } catch (Exception e) {
            System.out.println("whoami failed: " + e.getMessage());
        }
        return null;
    }

    /**
     * Send a plain text message to a room
     */
    public void sendText(String roomId, String message) {
        sendMessage(roomId, message, false, "m.text");
    }

    public void sendNotice(String roomId, String message) {
        sendMessage(roomId, message, false, "m.notice");
    }

    /**
     * Send a text message and return the event ID
     */
    public String sendTextWithEventId(String roomId, String message) {
        return sendMessageWithEventId(roomId, message, false, "m.text");
    }

    public String sendTextReply(String roomId, String eventId, String message) {
        Map<String, Object> inReplyTo = Map.of("event_id", eventId);
        Map<String, Object> relatesTo = Map.of("m.in_reply_to", inReplyTo);
        return sendMessageWithEventId(roomId, message, false, "m.text", Map.of("m.relates_to", relatesTo));
    }

    public String sendNoticeReply(String roomId, String eventId, String message) {
        Map<String, Object> inReplyTo = Map.of("event_id", eventId);
        Map<String, Object> relatesTo = Map.of("m.in_reply_to", inReplyTo);
        Map<String, Object> extraContent = Map.of(
                "m.relates_to", relatesTo,
                "m.mentions", Map.of());
        return getMessageQueue().sendNoticeWithEventId(roomId, message, extraContent);
    }

    public String sendNoticeWithEventId(String roomId, String message) {
        return sendMessageWithEventId(roomId, message, false, "m.notice");
    }

    private void sendMessage(String roomId, String message, boolean useMarkdown, String msgType) {
        sendMessageWithEventId(roomId, message, useMarkdown, msgType, null);
    }

    private String sendMessageWithEventId(String roomId, String message, boolean useMarkdown, String msgType) {
        return sendMessageWithEventId(roomId, message, useMarkdown, msgType, null);
    }

    private String sendMessageWithEventId(String roomId, String message, boolean useMarkdown, String msgType, Map<String, Object> extraContent) {
        // Use the message queue for all sends
        if ("m.notice".equals(msgType)) {
            if (useMarkdown) {
                // extraContent for notices not implemented since not needed for this feature, but could be added
                return getMessageQueue().sendMarkdownNoticeWithEventId(roomId, message);
            } else {
                return getMessageQueue().sendNoticeWithEventId(roomId, message);
            }
        } else {
            if (useMarkdown) {
                if (extraContent != null) {
                    return getMessageQueue().sendMarkdownWithEventId(roomId, message, extraContent);
                } else {
                    return getMessageQueue().sendMarkdownWithEventId(roomId, message);
                }
            } else {
                if (extraContent != null) {
                    return getMessageQueue().sendTextWithEventId(roomId, message, extraContent);
                }
                return getMessageQueue().sendTextWithEventId(roomId, message);
            }
        }
    }

    /**
     * Update a previously sent text message
     */
    public String updateTextMessage(String roomId, String originalEventId, String message) {
        return updateMessage(roomId, originalEventId, message, false, "m.text");
    }

    public String updateNoticeMessage(String roomId, String originalEventId, String message) {
        return updateMessage(roomId, originalEventId, message, false, "m.notice");
    }

    public String updateMarkdownMessage(String roomId, String originalEventId, String message) {
        return updateMessage(roomId, originalEventId, message, true, "m.text");
    }

    public String updateMarkdownNoticeMessage(String roomId, String originalEventId, String message) {
        return updateMessage(roomId, originalEventId, message, true, "m.notice");
    }

    private String updateMessage(String roomId, String originalEventId, String message, boolean useMarkdown, String msgType) {
        // Use the message queue for all updates
        if ("m.notice".equals(msgType)) {
            if (useMarkdown) {
                return getMessageQueue().updateMarkdownNoticeMessage(roomId, originalEventId, message);
            } else {
                return getMessageQueue().updateNoticeMessage(roomId, originalEventId, message);
            }
        } else {
            if (useMarkdown) {
                return getMessageQueue().updateMarkdownMessage(roomId, originalEventId, message);
            } else {
                return getMessageQueue().updateTextMessage(roomId, originalEventId, message);
            }
        }
    }

    /**
     * Send a markdown formatted message and return the event ID
     */
    public String sendMarkdownWithEventId(String roomId, String message) {
        return sendMessageWithEventId(roomId, message, true, "m.text", null);
    }

    /**
     * Send a markdown formatted message with extra content and return the event ID
     */
    public String sendMarkdownWithEventId(String roomId, String message, Map<String, Object> extraContent) {
        return sendMessageWithEventId(roomId, message, true, "m.text", extraContent);
    }

    public String sendMarkdownNoticeWithEventId(String roomId, String message) {
        return sendMessageWithEventId(roomId, message, true, "m.notice");
    }

    /**
     * Send a markdown formatted message
     */
    public void sendMarkdown(String roomId, String message) {
        sendMessage(roomId, message, true, "m.text");
    }

    public void sendMarkdownNotice(String roomId, String message) {
        sendMessage(roomId, message, true, "m.notice");
    }

    /**
     * Send a reaction to an event
     */
    public void sendReaction(String roomId, String eventId, String reaction) {
        try {
            String txnId = "m" + Instant.now().toEpochMilli();
            String encodedRoom = URLEncoder.encode(roomId, StandardCharsets.UTF_8);
            String endpoint = homeserverUrl + "/_matrix/client/v3/rooms/" + encodedRoom + "/send/m.reaction/"
                    + txnId;

            Map<String, Object> payload = new HashMap<>();

            Map<String, Object> relatesTo = new HashMap<>();
            relatesTo.put("event_id", eventId);
            relatesTo.put("key", reaction);
            relatesTo.put("rel_type", "m.annotation");
            payload.put("m.relates_to", relatesTo);

            String json = mapper.writeValueAsString(payload);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(120))
                    .PUT(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            System.out.println("Sent reaction " + reaction + " to " + eventId + " -> " + response.statusCode());
        } catch (Exception e) {
            System.out.println("Failed to send reaction: " + e.getMessage());
        }
    }

    /**
     * Join a room
     */
    public boolean joinRoom(String roomId) {
        try {
            String joinUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                    + URLEncoder.encode(roomId, StandardCharsets.UTF_8) + "/join";
            Map<String, Object> payload = new HashMap<>();
            String jsonPayload = mapper.writeValueAsString(payload);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(joinUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(120))
                    .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                System.out.println("Successfully joined room: " + roomId);
                return true;
            } else {
                System.out.println(
                        "Failed to join room " + roomId + ": " + response.statusCode() + " - " + response.body());
                return false;
            }
        } catch (Exception e) {
            System.out.println("Error joining room: " + e.getMessage());
            return false;
        }
    }

    /**
     * Get a specific event by ID
     */
    public JsonNode getEvent(String roomId, String eventId) {
        try {
            String encodedRoom = URLEncoder.encode(roomId, StandardCharsets.UTF_8);
            String encodedEvent = URLEncoder.encode(eventId, StandardCharsets.UTF_8);
            String eventUrl = homeserverUrl + "/_matrix/client/v3/rooms/" + encodedRoom + "/event/" + encodedEvent;
            
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(eventUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
                    
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return mapper.readTree(response.body());
            } else {
                System.out.println("Failed to get event " + eventId + ": " + response.statusCode());
                return null;
            }
        } catch (Exception e) {
            System.out.println("Error getting event " + eventId + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Leave a room
     */
    public boolean leaveRoom(String roomId) {
        try {
            String leaveUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                    + URLEncoder.encode(roomId, StandardCharsets.UTF_8) + "/leave";
            Map<String, Object> payload = new HashMap<>();
            String jsonPayload = mapper.writeValueAsString(payload);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(leaveUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(120))
                    .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            System.out.println("Bot left room " + roomId + " -> " + response.statusCode());
            return response.statusCode() == 200;
        } catch (Exception e) {
            System.out.println("Error leaving room: " + e.getMessage());
            return false;
        }
    }

    /**
     * Ensure a direct-message room exists with a user.
     * Reuses an existing joined DM from m.direct account data when possible.
     */
    public synchronized String ensureDirectRoom(String userId) {
        if (userId == null || userId.isBlank()) return null;
        String existing = findDirectRoom(userId);
        if (existing != null) {
            joinRoom(existing); // idempotent; also ensures we're in it
            return existing;
        }

        String created = createDirectRoom(userId);
        if (created == null) return null;
        recordDirectRoom(userId, created);
        return created;
    }

    private String findDirectRoom(String userId) {
        try {
            String encodedUser = URLEncoder.encode(getUserIdOrEmpty(), StandardCharsets.UTF_8);
            if (encodedUser.isEmpty()) return null;
            String url = homeserverUrl + "/_matrix/client/v3/user/" + encodedUser + "/account_data/m.direct";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + accessToken)
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return null;
            JsonNode root = mapper.readTree(response.body());
            JsonNode rooms = root.path(userId);
            if (!rooms.isArray()) return null;
            java.util.List<String> joined = getJoinedRooms();
            for (JsonNode roomNode : rooms) {
                String roomId = roomNode.asText(null);
                if (roomId == null) continue;
                if (joined.contains(roomId)) {
                    return roomId;
                }
            }
        } catch (Exception e) {
            System.out.println("Error finding direct room for " + userId + ": " + e.getMessage());
        }
        return null;
    }

    private String getUserIdOrEmpty() {
        String id = getUserId();
        return id == null ? "" : id;
    }

    private String createDirectRoom(String userId) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("invite", java.util.List.of(userId));
            payload.put("is_direct", true);
            payload.put("preset", "trusted_private_chat");
            payload.put("visibility", "private");
            String json = mapper.writeValueAsString(payload);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(homeserverUrl + "/_matrix/client/v3/createRoom"))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                System.out.println("Failed to create direct room for " + userId + ": "
                        + response.statusCode() + " - " + response.body());
                return null;
            }
            String roomId = mapper.readTree(response.body()).path("room_id").asText(null);
            System.out.println("Created direct room for " + userId + ": " + roomId);
            return roomId;
        } catch (Exception e) {
            System.out.println("Error creating direct room for " + userId + ": " + e.getMessage());
            return null;
        }
    }

    private void recordDirectRoom(String userId, String roomId) {
        try {
            String myUserId = getUserIdOrEmpty();
            if (myUserId.isEmpty()) return;
            String encodedUser = URLEncoder.encode(myUserId, StandardCharsets.UTF_8);
            String url = homeserverUrl + "/_matrix/client/v3/user/" + encodedUser + "/account_data/m.direct";

            Map<String, java.util.List<String>> directMap = new HashMap<>();
            // read existing
            HttpRequest getReq = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + accessToken)
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<String> getResp = httpClient.send(getReq, HttpResponse.BodyHandlers.ofString());
            if (getResp.statusCode() == 200) {
                JsonNode root = mapper.readTree(getResp.body());
                Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> f = fields.next();
                    if (f.getValue().isArray()) {
                        java.util.List<String> ids = new java.util.ArrayList<>();
                        for (JsonNode n : f.getValue()) {
                            if (n.isTextual()) ids.add(n.asText());
                        }
                        directMap.put(f.getKey(), ids);
                    }
                }
            }

            java.util.List<String> rooms = directMap.computeIfAbsent(userId, k -> new java.util.ArrayList<>());
            if (!rooms.contains(roomId)) {
                rooms.add(0, roomId);
            }
            String json = mapper.writeValueAsString(directMap);
            HttpRequest putReq = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .PUT(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> putResp = httpClient.send(putReq, HttpResponse.BodyHandlers.ofString());
            if (putResp.statusCode() != 200) {
                System.out.println("Failed to record m.direct for " + userId + ": " + putResp.statusCode());
            }
        } catch (Exception e) {
            System.out.println("Error recording m.direct for " + userId + ": " + e.getMessage());
        }
    }

    /**
     * Check if a room is encrypted
     */
    public boolean isRoomEncrypted(String roomId) {
        try {
            String stateUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                    + URLEncoder.encode(roomId, StandardCharsets.UTF_8) + "/state/m.room.encryption/";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(stateUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .timeout(Duration.ofSeconds(120))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode encryption = mapper.readTree(response.body());
                if (encryption.has("algorithm")) {
                    System.out.println("Room " + roomId + " is encrypted with algorithm: "
                            + encryption.path("algorithm").asText());
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            System.out.println("Error checking room encryption: " + e.getMessage());
            return false;
        }
    }

    /**
     * Get the member count of a room
     */
    public int getRoomMemberCount(String roomId) {
        try {
            String membersUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                    + URLEncoder.encode(roomId, StandardCharsets.UTF_8) + "/members";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(membersUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode members = mapper.readTree(response.body()).path("chunk");
                if (members.isArray()) {
                    int count = 0;
                    for (JsonNode member : members) {
                        String membership = member.path("content").path("membership").asText(null);
                        if ("join".equals(membership) || "invite".equals(membership)) {
                            count++;
                        }
                    }
                    return count;
                }
            }
        } catch (Exception e) {
            System.out.println("Error getting room member count: " + e.getMessage());
        }
        return 0;
    }

    /**
     * Get a list of user IDs for joined or invited room members
     */
    public java.util.List<String> getRoomMemberIds(String roomId) {
        java.util.List<String> memberIds = new java.util.ArrayList<>();
        try {
            String membersUrl = homeserverUrl + "/_matrix/client/v3/rooms/"
                    + URLEncoder.encode(roomId, StandardCharsets.UTF_8) + "/members";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(membersUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode members = mapper.readTree(response.body()).path("chunk");
                if (members.isArray()) {
                    for (JsonNode member : members) {
                        String membership = member.path("content").path("membership").asText(null);
                        if ("join".equals(membership) || "invite".equals(membership)) {
                            String userId = member.path("state_key").asText(null);
                            if (userId != null) {
                                memberIds.add(userId);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("Error getting room member IDs: " + e.getMessage());
        }
        return memberIds;
    }

    /**
     * Get list of joined rooms
     */
    public java.util.List<String> getJoinedRooms() {
        java.util.List<String> rooms = new java.util.ArrayList<>();
        try {
            String joinedRoomsUrl = homeserverUrl + "/_matrix/client/v3/joined_rooms";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(joinedRoomsUrl))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode joinedRooms = mapper.readTree(response.body()).path("joined_rooms");
                if (joinedRooms.isArray()) {
                    for (JsonNode roomId : joinedRooms) {
                        rooms.add(roomId.asText());
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("Error getting joined rooms: " + e.getMessage());
        }
        return rooms;
    }

    /**
     * Convert markdown to HTML using commonmark
     */
    private String convertMarkdownToHtml(String markdown) {
        Parser parser = Parser.builder().build();
        HtmlRenderer renderer = HtmlRenderer.builder().build();
        org.commonmark.node.Node document = parser.parse(markdown);
        return renderer.render(document);
    }

    public String getDisplayName(String userId) {
        if (userId == null) return null;
        if (displayNameCache.containsKey(userId)) {
            return displayNameCache.get(userId);
        }

        try {
            String encodedId = URLEncoder.encode(userId, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(homeserverUrl + "/_matrix/client/v3/profile/" + encodedId + "/displayname"))
                    .header("Authorization", "Bearer " + accessToken)
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode root = mapper.readTree(response.body());
                String displayName = root.path("displayname").asText(null);
                if (displayName != null) {
                    displayNameCache.put(userId, displayName);
                    return displayName;
                }
            }
        } catch (Exception e) {
            System.err.println("Failed to fetch display name for " + userId + ": " + e.getMessage());
        }

        // Return userID as fallback if no display name found or error occurred
        return userId;
    }

    /**
     * Sanitize user IDs to prevent pinging (shared with MatrixMessageQueue)
     */
    public static String sanitizeUserIdsStatic(String message) {
        if (message == null) return null;
        // Wrap @room, @everyone, @channel mentions to prevent pings
        String sanitized = message.replaceAll("(?<!`)(?<!`<)(@(room|everyone|channel))(?!`)", "`$1`");
        // Wrap @user:domain mentions to prevent pings
        return sanitized.replaceAll("(?<!`)(?<!`<)(@[a-zA-Z0-9._=-]+:[a-zA-Z0-9.-]+)(?!`)", "`$1`");
    }

    /**
     * Sanitize user IDs to prevent pinging (instance wrapper)
     */
    private String sanitizeUserIds(String message) {
        return sanitizeUserIdsStatic(message);
    }

    public String getHomeserverUrl() {
        return homeserverUrl;
    }

    public HttpClient getHttpClient() {
        return httpClient;
    }

    public ObjectMapper getMapper() {
        return mapper;
    }
}
