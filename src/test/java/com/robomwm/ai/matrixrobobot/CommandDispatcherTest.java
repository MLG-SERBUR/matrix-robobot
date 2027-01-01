package com.robomwm.ai.matrixrobobot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.http.HttpClient;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class CommandDispatcherTest {

    @Test
    void askCommandAcceptsMultilinePrompt() {
        assertTrue(CommandDispatcher.isAskCommand("!ask First line\nSecond line"));
    }

    @Test
    void askCommandRejectsOtherCommands() {
        assertFalse(CommandDispatcher.isAskCommand("!asking First line"));
    }

    @Test
    void historyAICommandParsesDayDurationAsHours() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        CommandDispatcher dispatcher = new CommandDispatcher(HttpClient.newHttpClient(), mapper,
                "https://example.org", "token", COMMAND_ROOM, EXPORT_ROOM, null, new HashMap<>(),
                null, null, null, new TimezoneService(mapper), null);
        Method parser = CommandDispatcher.class.getDeclaredMethod("parseHistoryCommandArgs",
                String.class, String.class, boolean.class);
        parser.setAccessible(true);

        Object parsed = parser.invoke(dispatcher, "!tldr", "!tldr 25d", true);
        Field hours = parsed.getClass().getDeclaredField("hours");
        hours.setAccessible(true);
        Field maxMessages = parsed.getClass().getDeclaredField("maxMessages");
        maxMessages.setAccessible(true);

        assertEquals(600, hours.getInt(parsed));
        assertEquals(-1, maxMessages.getInt(parsed));
    }

    @Test
    void historyContextUsesEventWindowOnly() {
        Map<String, Object> context = AIService.buildHistoryContext("!room:example.org", "$start", "$end", null);

        assertEquals("$start", context.get("startEventId"));
        assertEquals("$end", context.get("endEventId"));
        assertFalse(context.containsKey("hours"));
        assertFalse(context.containsKey("maxMessages"));
    }

    @Test
    void textSearchCommandParsesUserFilterAndAlias() {
        CommandDispatcher.ParsedTextSearchCommand parsed = CommandDispatcher.parseTextSearchCommand("!textsearch 24h user:alice hello world", "!textsearch");

        assertEquals(24, parsed.hours);
        assertEquals("hello world", parsed.query);
        assertEquals(1, parsed.filterSenders.size());
        assertEquals("alice", parsed.filterSenders.get(0));
    }

    @Test
    void textSearchOnlyMatchesMessageBodyNotSenderMetadata() {
        assertTrue(TextSearchService.matchesSearch("hello world", new String[] {"world"}));
        assertFalse(TextSearchService.matchesSearch("hello world", new String[] {"up"}));
        assertFalse(TextSearchService.matchesSearch("matrix.org", new String[] {"up"}));
    }

    @Test
    void textSearchRendersDateAsLinkLikeMatrixSearch() throws Exception {
        Class<?> stateClass = Class.forName("com.robomwm.ai.matrixrobobot.TextSearchService$TextSearchPaginationState");
        Constructor<?> ctor = stateClass.getDeclaredConstructor(
                String.class, String.class, String[].class, String.class, String.class, String.class,
                ZoneId.class, long.class, long.class, List.class);
        ctor.setAccessible(true);
        Object state = ctor.newInstance(
                "alice", "up", new String[] {"up"}, "!room:example.org", "!room:example.org",
                "$evt", ZoneId.of("UTC"), 0L, 60_000L, List.of());

        Class<?> hitClass = Class.forName("com.robomwm.ai.matrixrobobot.TextSearchService$TextSearchHit");
        Constructor<?> hitCtor = hitClass.getDeclaredConstructor(String.class, String.class);
        hitCtor.setAccessible(true);
        Object hit = hitCtor.newInstance("[2026-08-15 07:27] <@alice:example.org> up", "$evt");

        Field allResultsField = stateClass.getDeclaredField("allResults");
        allResultsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.List<Object> allResults = (java.util.List<Object>) allResultsField.get(state);
        allResults.add(hit);

        Object result = stateClass.getDeclaredMethod("renderPage").invoke(state);
        String rendered = (String) result;

        assertTrue(rendered.contains("**[2026-08-15 07:27](https://matrix.to/#/!room:example.org/$evt)**"));
    }

    private static final String COMMAND_ROOM = "!command:example.org";
    private static final String EXPORT_ROOM = "!export:example.org";
    private static final String SENDER = "@tester:example.org";

    // buynbadruh1 is a member of the export (searched) room only, not the issuing room.
    private static CommandDispatcher dispatcherWithFakeMembers(List<String> queriedRooms,
            List<String> notices) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpClient client = HttpClient.newHttpClient();
        MatrixClient fakeClient = new MatrixClient(client, mapper, "https://example.org", "token") {
            @Override
            public List<String> getRoomMemberIds(String roomId) {
                queriedRooms.add(roomId);
                return EXPORT_ROOM.equals(roomId) ? List.of("@buynbadruh1:matrix.org") : List.of();
            }

            @Override
            public void sendNotice(String roomId, String message) {
                notices.add(message);
            }

            @Override
            public void sendText(String roomId, String message) {
                notices.add(message);
            }
        };
        CommandDispatcher dispatcher = new CommandDispatcher(client, mapper, "https://example.org", "token",
                COMMAND_ROOM, EXPORT_ROOM, null, new HashMap<>(), null, null, null,
                new TimezoneService(mapper), null);
        Field clientField = CommandDispatcher.class.getDeclaredField("matrixClient");
        clientField.setAccessible(true);
        clientField.set(dispatcher, fakeClient);
        return dispatcher;
    }

    @Test
    void textSearchResolvesUserFilterAgainstExportRoomNotIssuingRoom() throws Exception {
        List<String> queriedRooms = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        CommandDispatcher dispatcher = dispatcherWithFakeMembers(queriedRooms, notices);

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<List<String>> capturedSenders = new AtomicReference<>();
        CommandDispatcher.TextSearchAction action = (roomId, sender, responseRoomId, exportRoomId, hours,
                prevBatch, pattern, zoneId, filterSenders) -> {
            capturedSenders.set(filterSenders);
            latch.countDown();
        };
        Method handler = CommandDispatcher.class.getDeclaredMethod("handleTextSearchCommand",
                String.class, String.class, String.class, String.class, String.class, String.class,
                String.class, String.class, CommandDispatcher.TextSearchAction.class);
        handler.setAccessible(true);

        Object result = handler.invoke(dispatcher, "!searchtext 24h u:buynbadruh1 hello", "!searchtext",
                "searchtext", COMMAND_ROOM, SENDER, null, COMMAND_ROOM, EXPORT_ROOM, action);

        assertTrue((Boolean) result);
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(EXPORT_ROOM), queriedRooms);
        assertEquals(List.of("@buynbadruh1:matrix.org"), capturedSenders.get());
    }

    @Test
    void matrixSearchResolvesUserFilterAgainstExportRoomNotIssuingRoom() throws Exception {
        List<String> queriedRooms = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        CommandDispatcher dispatcher = dispatcherWithFakeMembers(queriedRooms, notices);

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<List<String>> capturedSenders = new AtomicReference<>();
        AtomicReference<String> capturedSearchRoom = new AtomicReference<>();
        ObjectMapper mapper = new ObjectMapper();
        HttpClient client = HttpClient.newHttpClient();
        MatrixSearchService fakeSearch = new MatrixSearchService(null, client, mapper,
                "https://example.org", "token", new HashMap<>()) {
            @Override
            public void performMatrixSearch(String roomId, String sender, String responseRoomId,
                    String searchRoomId, String query, List<String> filterSenders, int lookbackHours,
                    ZoneId zoneId, AtomicBoolean abortFlag) {
                capturedSearchRoom.set(searchRoomId);
                capturedSenders.set(filterSenders);
                latch.countDown();
            }
        };
        Field searchField = CommandDispatcher.class.getDeclaredField("matrixSearchService");
        searchField.setAccessible(true);
        searchField.set(dispatcher, fakeSearch);

        Method handler = CommandDispatcher.class.getDeclaredMethod("handleMatrixSearch",
                String.class, String.class, String.class, String.class, String.class);
        handler.setAccessible(true);
        handler.invoke(dispatcher, "!search u:buynbadruh1 hello", COMMAND_ROOM, SENDER, COMMAND_ROOM,
                EXPORT_ROOM);

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(EXPORT_ROOM), queriedRooms);
        assertEquals(EXPORT_ROOM, capturedSearchRoom.get());
        assertEquals(List.of("@buynbadruh1:matrix.org"), capturedSenders.get());
        assertFalse(notices.stream().anyMatch(n -> n.contains("No matching room member")));
    }

    @Test
    void fullMxidUserFilterBypassesMemberLookup() throws Exception {
        List<String> queriedRooms = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        CommandDispatcher dispatcher = dispatcherWithFakeMembers(queriedRooms, notices);

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<List<String>> capturedSenders = new AtomicReference<>();
        CommandDispatcher.TextSearchAction action = (roomId, sender, responseRoomId, exportRoomId, hours,
                prevBatch, pattern, zoneId, filterSenders) -> {
            capturedSenders.set(filterSenders);
            latch.countDown();
        };
        Method handler = CommandDispatcher.class.getDeclaredMethod("handleTextSearchCommand",
                String.class, String.class, String.class, String.class, String.class, String.class,
                String.class, String.class, CommandDispatcher.TextSearchAction.class);
        handler.setAccessible(true);

        handler.invoke(dispatcher, "!searchtext 24h u:@buynbadruh1:other.org hello", "!searchtext",
                "searchtext", COMMAND_ROOM, SENDER, null, COMMAND_ROOM, EXPORT_ROOM, action);

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertTrue(queriedRooms.isEmpty());
        assertEquals(List.of("@buynbadruh1:other.org"), capturedSenders.get());
    }
}
