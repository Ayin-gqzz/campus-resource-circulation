package edu.campus.circulation.web;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import edu.campus.circulation.repository.DatabaseManager;
import edu.campus.circulation.repository.DemoDatabase;
import edu.campus.circulation.service.DemoService;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class DemoHttpServerTest {
    private static final String CODE = "test-only-demo-access-code";
    @TempDir Path directory;
    private DemoHttpServer server;
    private DatabaseManager database;
    private HttpClient client;
    private String base;
    private final com.google.gson.Gson gson = new com.google.gson.Gson();

    @BeforeEach void start() throws Exception {
        database = DemoDatabase.open(directory.resolve("web.db"));
        startServer();
    }

    private void startServer() throws Exception {
        server = new DemoHttpServer(database, new InetSocketAddress("127.0.0.1", 0), CODE);
        server.start();
        base = "http://127.0.0.1:" + server.address().getPort();
        client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }
    @AfterEach void stop() { if (server != null) server.close(); }

    @Test void servesAssetsAndHealthButRequiresLoginForBusinessData() throws Exception {
        assertFalse(JsonParser.parseString(get("/api/session").body()).getAsJsonObject().get("authenticated").getAsBoolean());
        assertEquals(200, get("/healthz").statusCode());
        assertEquals(200, get("/readyz").statusCode());
        assertEquals(401, get("/api/state").statusCode());
        assertEquals(401, post("/api/login", Map.of("accessCode", "incorrect")).statusCode());
        var page = get("/");
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("华中师范大学"));
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElseThrow().contains("frame-ancestors 'none'"));
        assertEquals(404, get("/.env.esxi").statusCode());
        login();
        assertTrue(JsonParser.parseString(get("/api/session").body()).getAsJsonObject().get("authenticated").getAsBoolean());
        assertEquals(200, get("/api/state").statusCode());
        assertEquals(200, post("/api/logout", Map.of()).statusCode());
        assertEquals(401, get("/api/state").statusCode());
    }

    @Test void successfulLoginsDoNotConsumeTheFailedAttemptBudget() throws Exception {
        for (int attempt = 0; attempt < 12; attempt++) login();
        assertEquals(200, get("/api/state").statusCode());
    }

    @Test void repeatedWrongAccessCodesAreLimited() throws Exception {
        for (int attempt = 0; attempt < 10; attempt++)
            assertEquals(401, post("/api/login", Map.of("accessCode", "incorrect")).statusCode());
        assertEquals(429, post("/api/login", Map.of("accessCode", CODE)).statusCode());
    }

    @Test void registersPersistentAccountsWithUniqueSaltsAndRevokesDisabledSessions() throws Exception {
        String password = "Temporary classroom passphrase";
        assertEquals(403, post("/api/register", Map.of("username", "campus_chen", "password", password, "accessCode", "wrong")).statusCode());
        assertEquals(400, post("/api/register", Map.of("username", "campus_chen", "password", "too short", "accessCode", CODE)).statusCode());
        assertEquals(201, register("campus_chen", password).statusCode());
        assertEquals(409, register("CAMPUS_CHEN", "Different temporary password").statusCode());
        assertEquals(201, register("campus_lin", password).statusCode());
        var users = new edu.campus.circulation.repository.JdbcUserRepository(database);
        var chen = users.findByUsername("campus_chen").orElseThrow();
        var lin = users.findByUsername("campus_lin").orElseThrow();
        assertEquals(edu.campus.circulation.domain.Role.STUDENT, chen.role());
        assertNotEquals(chen.passwordHash(), lin.passwordHash());
        assertFalse(chen.passwordHash().contains(password));
        assertEquals(401, post("/api/login", Map.of("username", "campus_chen", "password", "Incorrect password")).statusCode());
        assertEquals(200, accountLogin("CAMPUS_CHEN", password).statusCode());
        assertEquals("account", state(null).get("mode").getAsString());
        assertEquals(200, post("/api/logout", Map.of()).statusCode());
        assertEquals(401, get("/api/state").statusCode());
        server.close();
        database = DemoDatabase.open(directory.resolve("web.db"));
        startServer();
        assertEquals(200, accountLogin("campus_chen", password).statusCode());
        users.updateEnabled(chen.id(), false);
        assertEquals(401, get("/api/state").statusCode());
        assertEquals(401, accountLogin("campus_chen", password).statusCode());
    }

    @Test void bindsPersonalWritesToTheirSessionAndKeepsTheTwoMarketsSeparate() throws Exception {
        String password = "Temporary classroom passphrase";
        login();
        var demo = state(null);
        long demoId = profile(demo, "林同学");
        var demoItem = demo.getAsJsonArray("items").get(0).getAsJsonObject().get("id").getAsLong();
        assertEquals(201, register("campus_seller", password).statusCode());
        assertEquals(201, register("campus_buyer", password).statusCode());
        assertEquals(200, accountLogin("campus_seller", password).statusCode());
        var seller = state(null);
        long sellerId = seller.getAsJsonObject("actor").get("id").getAsLong();
        assertEquals(0, seller.getAsJsonArray("items").size());
        assertEquals(403, get("/api/state?profile=" + demoId).statusCode());
        assertEquals(400, action(Map.of("action", "request", "itemId", demoItem, "quantity", 1, "message", "测试隔离")).statusCode());
        var listing = new java.util.LinkedHashMap<String, Object>();
        listing.put("action", "publish");
        listing.put("categoryId", seller.getAsJsonArray("categories").get(0).getAsJsonObject().get("id").getAsLong());
        listing.put("title", "个人集市物品"); listing.put("description", "账号功能测试。");
        listing.put("condition", "NEW"); listing.put("type", "SALE"); listing.put("priceCents", 250);
        listing.put("quantity", 1); listing.put("campus", "NANHU"); listing.put("place", "教学楼入口");
        listing.put("meetupAt", Instant.now().plusSeconds(86400).toString());
        listing.put("profileId", demoId);
        assertEquals(403, action(listing).statusCode());
        listing.remove("profileId");
        assertEquals(200, action(listing).statusCode());
        long itemId = state(null).getAsJsonArray("items").get(0).getAsJsonObject().get("id").getAsLong();
        assertEquals(200, accountLogin("campus_buyer", password).statusCode());
        assertEquals(403, get("/api/state?profile=" + sellerId).statusCode());
        var sellers = state(null).getAsJsonObject("sellers");
        assertEquals(1, sellers.size());
        var publicSeller = sellers.getAsJsonObject(Long.toString(sellerId));
        assertEquals(0, publicSeller.getAsJsonObject("credit").get("count").getAsInt());
        assertEquals(seller.get("joinedAt"), publicSeller.get("joinedAt"));
        assertEquals(200, action(Map.of("action", "request", "itemId", itemId, "quantity", 1, "message", "我想申请")).statusCode());
        var buyerState = state(null);
        assertEquals(1, buyerState.getAsJsonArray("history").size());
        long buyerId = buyerState.getAsJsonObject("actor").get("id").getAsLong();
        long exchange = buyerState.getAsJsonArray("history").get(0).getAsJsonObject().get("id").getAsLong();
        assertEquals(200, transition(buyerId, exchange, "WITHDRAW").statusCode());
        assertEquals(200, accountLogin("campus_seller", password).statusCode());
        var withdrawn = order(state(null), exchange);
        assertEquals("CANCELLED", withdrawn.get("status").getAsString());
        assertEquals(0, withdrawn.getAsJsonObject("inventory").get("reserved").getAsInt());
        assertEquals(400, transition(sellerId, exchange, "ACCEPT").statusCode());
        login();
        assertEquals(demo.getAsJsonArray("items").size(), state(null).getAsJsonArray("items").size());
        assertEquals(403, get("/api/state?profile=" + sellerId).statusCode());
        assertEquals(400, action(Map.of("action", "request", "itemId", itemId, "quantity", 1, "message", "测试隔离")).statusCode());
    }

    @Test void onlyTheOwnerCanFillTheMissingLocationOfAnOldListing() throws Exception {
        login();
        var snapshot = state(null);
        long owner = profile(snapshot, "林同学"), buyer = profile(snapshot, "陈同学");
        var listing = snapshot.getAsJsonArray("items").asList().stream().map(value -> value.getAsJsonObject())
                .filter(item -> item.get("ownerId").getAsLong() == owner && item.get("pendingCount").getAsInt() == 0)
                .findFirst().orElseThrow();
        long itemId = listing.get("id").getAsLong();
        database.executeWithConnection(connection -> {
            try (var remove = connection.prepareStatement("DELETE FROM item_meetup_locations WHERE item_id = ?")) {
                remove.setLong(1, itemId);
                assertEquals(1, remove.executeUpdate());
            }
            return null;
        });
        var request = Map.of("action", "request", "profileId", buyer, "itemId", itemId, "quantity", 1, "message", "想要一件");
        assertEquals(400, action(request).statusCode());
        var fill = new java.util.LinkedHashMap<String, Object>(Map.of("action", "fillLocation", "profileId", buyer,
                "itemId", itemId, "campus", "NANHU", "place", "图书馆入口", "meetupAt", Instant.now().plusSeconds(86400).toString()));
        assertEquals(400, action(fill).statusCode());
        fill.put("profileId", owner);
        assertEquals(200, action(fill).statusCode());
        fill.put("place", "教学楼入口");
        assertEquals(400, action(fill).statusCode());
        assertEquals(200, action(request).statusCode());
        var flow = state(buyer).getAsJsonArray("history").asList().stream().map(value -> value.getAsJsonObject())
                .filter(order -> order.get("itemId").getAsLong() == itemId).findFirst().orElseThrow();
        assertEquals("图书馆入口", flow.getAsJsonObject("location").get("place").getAsString());
    }

    private HttpResponse<String> register(String username, String password) throws Exception {
        return post("/api/register", Map.of("username", username, "password", password, "accessCode", CODE));
    }

    private HttpResponse<String> accountLogin(String username, String password) throws Exception {
        return post("/api/login", Map.of("username", username, "password", password));
    }

    @Test void rejectsCrossSiteMalformedAndOversizedWrites() throws Exception {
        login();
        var crossSite = HttpRequest.newBuilder(URI.create(base + "/api/action"))
                .header("Origin", "https://unrelated.example").header("Content-Type", "application/json")
                .header("X-Demo-Request", "1").POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        assertEquals(403, client.send(crossSite, HttpResponse.BodyHandlers.ofString()).statusCode());
        var noHeader = HttpRequest.newBuilder(URI.create(base + "/api/action"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        assertEquals(403, client.send(noHeader, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(400, postRaw("/api/action", "[]").statusCode());
        assertEquals(400, postRaw("/api/action", "{\"profileId\": 1.5, \"action\": \"request\"}").statusCode());
        assertEquals(400, postRaw("/api/action", "{} trailing").statusCode());
        assertEquals(413, postRaw("/api/action", " ".repeat(32769)).statusCode());
    }

    @Test void completesQuantityNegotiationChatAndReviewsThroughHttp() throws Exception {
        login();
        JsonObject initial = state(null);
        long buyer = profile(initial, "陈同学"), seller = profile(initial, "林同学"), outsider = profile(initial, "周同学");
        JsonObject item = initial.getAsJsonArray("items").asList().stream().map(value -> value.getAsJsonObject())
                .filter(value -> value.get("title").getAsString().contains("多件演示")).findFirst().orElseThrow();
        long itemId = item.get("id").getAsLong();
        assertEquals(200, action(Map.of("profileId", buyer, "action", "request", "itemId", itemId, "quantity", 2, "message", "我想买两本")).statusCode());
        JsonObject order = state(buyer).getAsJsonArray("history").asList().stream().map(value -> value.getAsJsonObject())
                .filter(value -> value.get("itemId").getAsLong() == itemId).findFirst().orElseThrow();
        long exchangeId = order.get("id").getAsLong();
        assertEquals(400, action(Map.of("profileId", outsider, "action", "message", "exchangeId", exchangeId, "message", "越权留言")).statusCode());
        assertEquals(200, action(Map.of("profileId", buyer, "action", "message", "exchangeId", exchangeId, "message", "能在南湖交接吗？")).statusCode());
        String time = Instant.now().plusSeconds(172800).toString();
        assertEquals(200, action(Map.of("profileId", buyer, "action", "propose", "exchangeId", exchangeId,
                "priceCents", 400, "campus", "NANHU", "place", "图书馆入口", "meetupAt", time)).statusCode());
        long proposalId = order(state(buyer), exchangeId).getAsJsonArray("proposals").get(0).getAsJsonObject().get("id").getAsLong();
        assertEquals(400, action(Map.of("profileId", buyer, "action", "respond", "exchangeId", exchangeId, "proposalId", proposalId, "agree", true)).statusCode());
        assertEquals(400, transition(seller, exchangeId, "ACCEPT").statusCode());
        var counter = new java.util.HashMap<String, Object>(Map.of("profileId", seller, "action", "counter", "exchangeId", exchangeId,
                "proposalId", proposalId, "priceCents", 450, "campus", "NANHU", "place", "图书馆入口",
                "meetupAt", Instant.now().minusSeconds(60).toString()));
        assertEquals(400, action(counter).statusCode());
        var unchanged = order(state(buyer), exchangeId).getAsJsonArray("proposals");
        assertEquals(1, unchanged.size());
        assertEquals("PENDING", unchanged.get(0).getAsJsonObject().get("status").getAsString());
        counter.put("meetupAt", time);
        assertEquals(200, action(counter).statusCode());
        var proposals = order(state(buyer), exchangeId).getAsJsonArray("proposals");
        assertEquals(2, proposals.size());
        assertEquals("DECLINED", proposals.get(0).getAsJsonObject().get("status").getAsString());
        long counterId = proposals.get(1).getAsJsonObject().get("id").getAsLong();
        assertEquals(200, action(Map.of("profileId", buyer, "action", "respond", "exchangeId", exchangeId, "proposalId", counterId, "agree", true)).statusCode());
        var accepted = order(state(buyer), exchangeId);
        assertEquals(450, accepted.get("priceCents").getAsLong());
        assertEquals("NANHU", accepted.getAsJsonObject("location").get("campus").getAsString());
        assertEquals(400, action(Map.of("profileId", seller, "action", "transition", "exchangeId", exchangeId,
                "transition", "ACCEPT", "termsVersion", order.get("termsVersion").getAsInt())).statusCode());
        assertEquals(200, action(Map.of("profileId", seller, "action", "transition", "exchangeId", exchangeId,
                "transition", "ACCEPT", "termsVersion", accepted.get("termsVersion").getAsInt())).statusCode());
        assertEquals(200, action(Map.of("profileId", buyer, "action", "propose", "exchangeId", exchangeId,
                "priceCents", 450, "campus", "GUIZISHAN", "place", "校门口", "meetupAt", time)).statusCode());
        assertEquals(400, transition(seller, exchangeId, "COMPLETE").statusCode());
        long lastProposal = order(state(seller), exchangeId).getAsJsonArray("proposals").get(2).getAsJsonObject().get("id").getAsLong();
        assertEquals(200, action(Map.of("profileId", seller, "action", "respond", "exchangeId", exchangeId, "proposalId", lastProposal, "agree", false)).statusCode());
        assertEquals(200, transition(seller, exchangeId, "COMPLETE").statusCode());
        assertEquals(200, action(Map.of("profileId", buyer, "action", "review", "exchangeId", exchangeId, "stars", 5, "comment", "交接顺利")).statusCode());
        assertEquals(200, action(Map.of("profileId", seller, "action", "review", "exchangeId", exchangeId, "stars", 5, "comment", "准时")).statusCode());
        assertEquals("COMPLETED", order(state(buyer), exchangeId).get("status").getAsString());
        assertEquals(2, order(state(buyer), exchangeId).getAsJsonObject("inventory").get("completed").getAsInt());
    }

    @Test void publishesAndPersistsAListingWithoutChangingTheDesktopDatabase() throws Exception {
        login(); var initial = state(null); long actor = profile(initial, "陈同学");
        Map<String, Object> listing = new java.util.LinkedHashMap<>();
        listing.put("profileId", actor); listing.put("action", "publish");
        listing.put("categoryId", initial.getAsJsonArray("categories").get(0).getAsJsonObject().get("id").getAsLong());
        listing.put("title", "HTTP 发布演示"); listing.put("description", "两件同款，线下交接。");
        listing.put("condition", "NEW"); listing.put("type", "SALE"); listing.put("priceCents", 1250);
        listing.put("quantity", 2); listing.put("campus", "GUIZISHAN"); listing.put("place", "教学楼入口");
        listing.put("meetupAt", Instant.now().plusSeconds(86400).toString());
        listing.put("priceCents", Long.MAX_VALUE);
        assertEquals(400, action(listing).statusCode());
        listing.put("priceCents", 1250);
        listing.put("meetupAt", "not-a-time");
        var invalidTime = action(listing);
        assertEquals(400, invalidTime.statusCode());
        assertTrue(invalidTime.body().contains("时间格式"));
        listing.put("meetupAt", Instant.now().plusSeconds(86400).toString());
        listing.put("building", "UNKNOWN");
        assertEquals(400, action(listing).statusCode());
        listing.put("building", "N05");
        assertEquals(200, action(listing).statusCode());
        var published = state(actor).getAsJsonArray("items").asList().stream().map(value -> value.getAsJsonObject())
                .filter(value -> value.get("title").getAsString().equals("HTTP 发布演示")).findFirst().orElseThrow();
        assertEquals("N05", published.get("building").getAsString());
        var reopened = new DemoService(DemoDatabase.open(directory.resolve("web.db")));
        var item = reopened.market("HTTP 发布演示", null).get(0);
        assertEquals("N05", item.building().name());
        assertEquals(2, item.inventory().quantity()); assertEquals(1250, item.priceCents());
    }

    @Test void concurrentRetriesAndServerRestartDoNotCreateAnotherMessage() throws Exception {
        login();
        var initial = state(null);
        long buyer = profile(initial, "陈同学");
        long exchangeId = initial.getAsJsonArray("history").asList().stream().map(value -> value.getAsJsonObject())
                .filter(value -> value.get("status").getAsString().equals("PENDING"))
                .findFirst().orElseThrow().get("id").getAsLong();
        var payload = new java.util.LinkedHashMap<String, Object>(Map.of("action", "message", "profileId", buyer,
                "exchangeId", exchangeId, "message", "重试只保存一次", "requestId", "a".repeat(32)));
        String body = gson.toJson(payload);
        var first = client.sendAsync(writeRequest("/api/action", body), HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(writeRequest("/api/action", body), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, first.join().statusCode());
        assertEquals(200, second.join().statusCode());
        assertNotEquals(replayed(first.join()), replayed(second.join()));
        server.close();
        startServer();
        login();
        var retry = action(payload);
        assertEquals(200, retry.statusCode());
        assertTrue(replayed(retry));
        payload.put("message", "不同内容");
        assertEquals(409, action(payload).statusCode());
        assertEquals(1, order(state(buyer), exchangeId).getAsJsonArray("messages").asList().stream()
                .filter(value -> value.getAsJsonObject().get("body").getAsString().equals("重试只保存一次")).count());
    }

    @Test void rollsBackTheBusinessWriteIfTheReceiptCannotBeSaved() throws Exception {
        login();
        var initial = state(null);
        long buyer = profile(initial, "陈同学");
        long item = initial.getAsJsonArray("items").asList().stream().map(value -> value.getAsJsonObject())
                .filter(value -> value.get("title").getAsString().contains("多件演示"))
                .findFirst().orElseThrow().get("id").getAsLong();
        var payload = Map.of("action", "request", "profileId", buyer, "itemId", item,
                "quantity", 2, "message", "测试失败后的重试", "requestId", "b".repeat(32));
        database.executeWithConnection(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("""
                        CREATE TRIGGER fail_receipt BEFORE INSERT ON web_action_receipts
                        BEGIN SELECT RAISE(ABORT, 'simulated receipt insert failure'); END
                        """);
            }
            return null;
        });
        assertEquals(500, action(payload).statusCode());
        assertTrue(state(buyer).getAsJsonArray("history").asList().stream()
                .noneMatch(value -> value.getAsJsonObject().get("itemId").getAsLong() == item));
        database.executeWithConnection(connection -> {
            try (var statement = connection.createStatement()) { statement.execute("DROP TRIGGER fail_receipt"); }
            return null;
        });
        assertEquals(200, action(payload).statusCode());
    }

    private boolean replayed(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject().get("replayed").getAsBoolean();
    }

    private void login() throws Exception { assertEquals(200, post("/api/login", Map.of("accessCode", CODE)).statusCode()); }
    private JsonObject state(Long profile) throws Exception {
        var response = get("/api/state" + (profile == null ? "" : "?profile=" + profile));
        assertEquals(200, response.statusCode(), response.body()); return JsonParser.parseString(response.body()).getAsJsonObject();
    }
    private long profile(JsonObject state, String name) {
        return state.getAsJsonArray("profiles").asList().stream().map(value -> value.getAsJsonObject())
                .filter(value -> value.get("label").getAsString().equals(name)).findFirst().orElseThrow().get("id").getAsLong();
    }
    private JsonObject order(JsonObject state, long id) {
        return state.getAsJsonArray("history").asList().stream().map(value -> value.getAsJsonObject())
                .filter(value -> value.get("id").getAsLong() == id).findFirst().orElseThrow();
    }
    private HttpResponse<String> transition(long actor, long exchange, String action) throws Exception {
        return action(Map.of("profileId", actor, "action", "transition", "exchangeId", exchange, "transition", action));
    }
    private HttpResponse<String> action(Map<String, ?> data) throws Exception { return post("/api/action", data); }
    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> post(String path, Map<String, ?> data) throws Exception { return postRaw(path, gson.toJson(data)); }
    private HttpResponse<String> postRaw(String path, String body) throws Exception {
        return client.send(writeRequest(path, body), HttpResponse.BodyHandlers.ofString());
    }
    private HttpRequest writeRequest(String path, String body) {
        return HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                .header("X-Demo-Request", "1").POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }
}
