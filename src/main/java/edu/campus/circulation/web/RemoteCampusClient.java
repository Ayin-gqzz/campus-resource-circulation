package edu.campus.circulation.web;

import com.google.gson.*;
import edu.campus.circulation.domain.MeetupLocation;
import edu.campus.circulation.repository.JdbcNotificationRepository.Notice;
import edu.campus.circulation.service.CampusClient;
import edu.campus.circulation.service.DemoService.*;
import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Swing client for the same authenticated endpoints used by the browser. */
public final class RemoteCampusClient implements CampusClient {
    private final URI base;
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager())
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final Gson gson = new GsonBuilder().serializeNulls().registerTypeAdapter(Instant.class,
            (JsonDeserializer<Instant>) (value, type, context) -> Instant.parse(value.getAsString())).create();
    private State initial;

    public RemoteCampusClient(String address) {
        base = URI.create(address);
        if (!List.of("http", "https").contains(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null) {
            throw new IllegalArgumentException("请输入 HTTP 或 HTTPS 服务器地址。");
        }
    }

    public void login(String username, String secret) {
        call("/api/login", gson.toJsonTree(username.isBlank() ? Map.of("accessCode", secret)
                : Map.of("username", username, "password", secret)).getAsJsonObject());
        initial = state(null, "", null);
    }

    public List<Profile> profiles() { return initial.profiles(); }
    public Profile actor() { return initial.actor(); }
    public List<Category> categories() { return initial.categories(); }

    @Override
    public Snapshot snapshot(Profile actor, String keyword, Long category) {
        var state = state(actor, keyword, category);
        return new Snapshot(state.items(), state.history(), state.credit(), state.ownedItems(),
                state.joinedAt(), state.notices(), state.people());
    }
    public List<Item> market(String keyword, Long category) { return state(actor(), keyword, category).items(); }
    public List<Exchange> history(Profile actor) { return state(actor, "", null).history(); }
    public Credit credit(Profile actor) { return state(actor, "", null).credit(); }
    public List<OwnedItem> myItems(Profile actor) { return state(actor, "", null).ownedItems(); }
    public Instant joinedAt(Profile actor) { return state(actor, "", null).joinedAt(); }
    public List<Notice> notifications(Profile actor) { return state(actor, "", null).notices(); }

    private State state(Profile actor, String keyword, Long category) {
        String query = "/api/state?q=" + URLEncoder.encode(keyword, StandardCharsets.UTF_8);
        if (actor != null) query += "&profile=" + actor.id();
        if (category != null) query += "&category=" + category;
        return gson.fromJson(call(query, null), State.class);
    }

    public void submitListing(Profile actor, Draft draft, List<String> photos) {
        action(actor, "publish", "categoryId", draft.categoryId(), "title", draft.title(),
                "description", draft.description(), "condition", draft.condition(), "type", draft.type(),
                "priceCents", draft.priceCents(), "swapNote", draft.swapNote(),
                "campus", draft.location().campus(), "place", draft.location().place(),
                "meetupAt", draft.meetupAt().toString(), "quantity", draft.quantity(), "building", draft.building(), "photos", photos.isEmpty() ? null : photos);
    }

    @Override public List<String> photos(long itemId) {
        return call("/api/photos?item=" + itemId, null).getAsJsonArray().asList().stream()
                .map(JsonElement::getAsString).toList();
    }

    @Override public void replacePhotos(Profile actor, long itemId, List<String> photos) {
        action(actor, "photos", "itemId", itemId, "photos", photos);
    }

    public long request(Profile actor, long itemId, String message, int quantity) {
        action(actor, "request", "itemId", itemId, "message", message, "quantity", quantity);
        return history(actor).stream().filter(exchange -> exchange.itemId() == itemId
                        && exchange.requesterId() == actor.id() && exchange.status() == Status.PENDING)
                .mapToLong(Exchange::id).max().orElse(0);
    }

    public void transition(Profile actor, long exchangeId, Action action, Integer version) {
        action(actor, "transition", "exchangeId", exchangeId, "transition", action, "termsVersion", version);
    }
    public void sendMessage(Profile actor, long id, String text) {
        action(actor, "message", "exchangeId", id, "message", text);
    }
    public void proposeTerms(Profile actor, long id, Long price, MeetupLocation location, Instant time) {
        action(actor, "propose", "exchangeId", id, "priceCents", price, "campus", location.campus(),
                "place", location.place(), "meetupAt", time.toString());
    }
    public void counterProposal(Profile actor, long id, long proposal, Long price, MeetupLocation location, Instant time) {
        action(actor, "counter", "exchangeId", id, "proposalId", proposal, "priceCents", price,
                "campus", location.campus(), "place", location.place(), "meetupAt", time.toString());
    }
    public void respondToProposal(Profile actor, long id, long proposal, boolean agree) {
        action(actor, "respond", "exchangeId", id, "proposalId", proposal, "agree", agree);
    }
    public void withdrawProposal(Profile actor, long id, long proposal) {
        action(actor, "withdraw", "exchangeId", id, "proposalId", proposal);
    }
    public void fillMeetupLocation(Profile actor, long id, MeetupLocation location, Instant time) {
        action(actor, "fillLocation", "itemId", id, "campus", location.campus(),
                "place", location.place(), "meetupAt", time.toString());
    }
    public void review(Profile actor, long id, int rating, String text) {
        action(actor, "review", "exchangeId", id, "stars", rating, "comment", text);
    }
    public void markNotificationRead(Profile actor, long id) { action(actor, "readNotice", "noticeId", id); }
    public PeerProfile sellerProfile(Profile actor, long itemId) {
        var state = state(actor, "", null);
        var listing = state.items().stream().filter(item -> item.id() == itemId).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("物品已不在架，请刷新集市。"));
        return state.sellers().get(listing.ownerId());
    }
    public PeerProfile peerProfile(Profile actor, long exchangeId) {
        var peer = state(actor, "", null).peers().get(exchangeId);
        if (peer == null) throw new IllegalArgumentException("流转记录已变化，请刷新。");
        return peer;
    }

    private void action(Profile actor, String action, Object... fields) {
        var request = new JsonObject();
        request.addProperty("profileId", actor.id());
        request.addProperty("action", action);
        request.addProperty("requestId", UUID.randomUUID().toString().replace("-", ""));
        for (int i = 0; i < fields.length; i += 2) {
            if (fields[i + 1] != null) request.add((String) fields[i], gson.toJsonTree(fields[i + 1]));
        }
        call(request.has("photos") ? "/api/photo-action" : "/api/action", request);
    }

    private JsonElement call(String path, JsonObject payload) {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(15));
        if (payload != null) request.header("Content-Type", "application/json")
                .header("X-Demo-Request", "1").POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)));
        try {
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            var json = JsonParser.parseString(response.body());
            if (response.statusCode() >= 400) throw new IllegalArgumentException(json.getAsJsonObject().get("error").getAsString());
            return json;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("服务器请求已中断。", stopped);
        } catch (IOException | JsonParseException unavailable) {
            throw new IllegalArgumentException(payload != null && (path.equals("/api/action") || path.equals("/api/photo-action"))
                    ? "未收到操作结果，请先刷新确认。"
                    : "无法读取服务器响应，请检查校园网和服务地址。", unavailable);
        }
    }

    private record State(Profile actor, List<Profile> profiles, List<Profile> people, List<Category> categories,
                         List<Item> items, List<Exchange> history, Credit credit, List<OwnedItem> ownedItems,
                         Instant joinedAt, List<Notice> notices, Map<Long, PeerProfile> sellers,
                         Map<Long, PeerProfile> peers) {}
}
