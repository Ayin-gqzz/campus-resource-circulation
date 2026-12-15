package edu.campus.circulation.web;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializer;
import com.google.gson.Strictness;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.campus.circulation.domain.CampusBuilding;
import edu.campus.circulation.domain.MeetupLocation;
import edu.campus.circulation.domain.MeetupLocation.Campus;
import edu.campus.circulation.repository.DataAccessException;
import edu.campus.circulation.repository.DatabaseManager;
import edu.campus.circulation.repository.JdbcUserRepository;
import edu.campus.circulation.repository.WebActionReceipts;
import edu.campus.circulation.service.DemoService;
import edu.campus.circulation.service.DemoService.Profile;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** A small authenticated HTTP adapter around the existing transactional demo service. */
public final class DemoHttpServer implements AutoCloseable {
    private static final int BODY_LIMIT = 32 * 1024;
    private static final String JPEG_PREFIX = "data:image/jpeg;base64,";
    private static final URI PHOTO_REVIEW_URI = URI.create("http://127.0.0.1:18764/review");
    private static final String COOKIE = "CampusSession";
    private final java.util.concurrent.Semaphore speechSlot = new java.util.concurrent.Semaphore(1);
    private final java.net.http.HttpClient speechClient = java.net.http.HttpClient.newHttpClient();
    private final Semaphore photoReviewSlot = new Semaphore(1);
    private final HttpClient photoReviewClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final URI photoReviewUri;
    private final HttpServer server;
    private final ThreadPoolExecutor executor;
    private final DatabaseManager database;
    private final DemoService service;
    private final WebActionReceipts receipts;
    private final WebAccounts accounts;
    private final JdbcUserRepository users;
    private final boolean allowHttpAccounts;
    private final byte[] accessCode;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Attempts> attempts = new ConcurrentHashMap<>();
    private final Gson gson = new GsonBuilder().serializeNulls().setStrictness(Strictness.STRICT)
            .registerTypeAdapter(Instant.class, (JsonSerializer<Instant>) (value, type, context) ->
                    new JsonPrimitive(value.toString())).create();

    public DemoHttpServer(DatabaseManager database, InetSocketAddress address, String accessCode) throws IOException {
        this(database, address, accessCode, false);
    }

    public DemoHttpServer(DatabaseManager database, InetSocketAddress address, String accessCode, boolean allowHttpAccounts) throws IOException {
        this(database, address, accessCode, allowHttpAccounts, PHOTO_REVIEW_URI);
    }

    DemoHttpServer(DatabaseManager database, InetSocketAddress address, String accessCode, boolean allowHttpAccounts,
                   URI photoReviewUri) throws IOException {
        if (accessCode == null || accessCode.length() < 16) throw new IllegalArgumentException("Access code too short");
        this.database = database;
        this.photoReviewUri = photoReviewUri;
        service = new DemoService(database);
        receipts = new WebActionReceipts(database);
        accounts = new WebAccounts(database);
        users = new JdbcUserRepository(database);
        this.allowHttpAccounts = allowHttpAccounts;
        this.accessCode = accessCode.getBytes(StandardCharsets.UTF_8);
        server = HttpServer.create(address, 32);
        executor = new ThreadPoolExecutor(2, 8, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64), new ThreadPoolExecutor.CallerRunsPolicy());
        server.setExecutor(executor);
        server.createContext("/", this::handle);
    }

    public void start() { server.start(); }
    public InetSocketAddress address() { return server.getAddress(); }

    @Override public void close() {
        server.stop(1);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            headers(exchange);
            try {
                String path = exchange.getRequestURI().getPath();
                String method = exchange.getRequestMethod();
                if (path.equals("/healthz") && method.equals("GET")) {
                    json(exchange, 200, Map.of("status", "ok", "service", "campus-circulation"));
                } else if (path.equals("/readyz") && method.equals("GET")) {
                    readiness(exchange);
                } else if (path.equals("/api/session") && method.equals("GET")) {
                    sessionStatus(exchange);
                } else if (path.equals("/favicon.ico") && method.equals("GET")) {
                    exchange.sendResponseHeaders(204, -1);
                } else if (path.equals("/api/login") && method.equals("POST")) {
                    login(exchange);
                } else if (path.equals("/api/register") && method.equals("POST")) {
                    register(exchange);
                } else if (path.startsWith("/api/")) {
                    Session session = authenticated(exchange);
                    if (path.equals("/api/state") && method.equals("GET")) {
                        state(exchange, session);
                    } else if (path.equals("/api/photos") && method.equals("GET")) {
                        long id = Long.parseLong(query(exchange.getRequestURI()).get("item"));
                        var listing = new edu.campus.circulation.repository.JdbcItemRepository(database).findById(id)
                                .orElseThrow(() -> new Problem(404, "物品不存在"));
                        var owner = users.findById(listing.ownerId()).orElseThrow();
                        if (WebAccounts.isAccount(owner) != (session.userId() != null)) throw new Problem(404, "物品不存在");
                        json(exchange, 200, new edu.campus.circulation.repository.ItemGalleries(database).read(id));
                    } else if (path.equals("/api/transcribe") && method.equals("POST")) {
                        transcribe(exchange);
                    } else if (path.equals("/api/photo-action") && method.equals("POST")) {
                        action(exchange,session,body(exchange, 2_000_000));
                    } else if (path.equals("/api/action") && method.equals("POST")) {
                        action(exchange, session, body(exchange));
                    } else if (path.equals("/api/logout") && method.equals("POST")) {
                        body(exchange);
                        sessions.remove(sessionToken(exchange));
                        setCookie(exchange, "", 0);
                        json(exchange, 200, Map.of("ok", true));
                    } else throw new Problem(404, "接口不存在。");
                } else if (method.equals("GET")) {
                    asset(exchange, path);
                } else throw new Problem(405, "不支持此请求方式。");
            } catch (Problem problem) {
                json(exchange, problem.status, Map.of("error", problem.getMessage()));
            } catch (IllegalArgumentException | JsonParseException problem) {
                json(exchange, 400, Map.of("error", problem instanceof JsonParseException
                        ? "请求内容格式不正确。" : problem.getMessage() == null ? "请求内容不正确。" : problem.getMessage()));
            } catch (Exception problem) {
                java.util.logging.Logger.getLogger(getClass().getName()).log(java.util.logging.Level.WARNING,
                        "HTTP operation failed", problem);
                json(exchange, 500, Map.of("error", "操作暂未完成，请稍后刷新重试。"));
            }
        }
    }

    private void headers(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; "
                + "img-src 'self' data: blob:; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
    }

    private void login(HttpExchange exchange) throws IOException {
        JsonObject request = body(exchange);
        boolean demo = request.has("accessCode");
        if (!demo) requireAccountTransport(exchange);
        var limit = attemptWindow(exchange, demo ? "demo" : "account");
        Long userId;
        synchronized (limit) {
            if (limit.count >= 10) throw new Problem(429, "尝试次数较多，请五分钟后再试。");
            if (demo) {
                if (!matchesAccessCode(string(request, "accessCode"))) {
                    limit.count++;
                    throw new Problem(401, "演示访问码不正确。");
                }
                userId = null;
            } else {
                var user = accounts.login(string(request, "username").strip(), string(request, "password"));
                if (user.isEmpty()) {
                    limit.count++;
                    throw new Problem(401, "用户名或密码不正确，或账号暂不可用。");
                }
                userId = user.orElseThrow().id();
            }
            limit.count = 0;
        }
        issueSession(exchange, userId);
    }

    private void register(HttpExchange exchange) throws IOException {
        requireAccountTransport(exchange);
        JsonObject request = body(exchange);
        var limit = attemptWindow(exchange, "register");
        String username = string(request, "username").strip();
        synchronized (limit) {
            if (limit.count >= 10) throw new Problem(429, "注册尝试次数较多，请五分钟后再试。");
            if (!matchesAccessCode(string(request, "accessCode"))) {
                limit.count++;
                throw new Problem(403, "注册访问码不正确。");
            }
            limit.count++;
            if (accounts.register(username, string(request, "password")).isEmpty()) {
                throw new Problem(409, "此用户名已被使用，请换一个或登录已有账号。");
            }
        }
        json(exchange, 201, Map.of("ok", true, "username", username));
    }

    private Attempts attemptWindow(HttpExchange exchange, String flow) {
        Instant now = Instant.now();
        String key = flow + ":" + exchange.getRemoteAddress().getAddress().getHostAddress();
        synchronized (attempts) {
            attempts.entrySet().removeIf(entry -> !entry.getValue().until.isAfter(now));
            var current = attempts.get(key);
            if (current != null) return current;
            if (attempts.size() >= 512) throw new Problem(429, "请求较多，请稍后再试。");
            var window = new Attempts(now.plusSeconds(300));
            attempts.put(key, window);
            return window;
        }
    }

    private boolean matchesAccessCode(String value) {
        return MessageDigest.isEqual(accessCode, value.getBytes(StandardCharsets.UTF_8));
    }

    private void issueSession(HttpExchange exchange, Long userId) throws IOException {
        Instant now = Instant.now();
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Session session = new Session(userId, now.plusSeconds(8 * 3600));
        synchronized (sessions) {
            sessions.entrySet().removeIf(entry -> !entry.getValue().expiry().isAfter(now));
            sessions.remove(sessionToken(exchange));
            if (sessions.size() >= 128) throw new Problem(503, "在线会话已满，请稍后再试。");
            sessions.put(token, session);
        }
        setCookie(exchange, token, 28800);
        json(exchange, 200, Map.of("ok", true, "mode", session.mode()));
    }

    private void setCookie(HttpExchange exchange, String token, int age) {
        exchange.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + token
                + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + age + (https(exchange) ? "; Secure" : ""));
    }

    private static boolean https(HttpExchange exchange) {
        return exchange instanceof com.sun.net.httpserver.HttpsExchange
                || (Boolean.getBoolean("campus.accounts.trustLocalProxy")
                && exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                && "https".equals(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto")));
    }

    private boolean accountTransportAllowed(HttpExchange exchange) {
        return allowHttpAccounts || https(exchange) || (exchange.getLocalAddress().getAddress().isLoopbackAddress()
                && exchange.getRemoteAddress().getAddress().isLoopbackAddress());
    }

    private void requireAccountTransport(HttpExchange exchange) {
        if (!accountTransportAllowed(exchange)) throw new Problem(403, "请通过 HTTPS 打开账号入口。");
    }

    private Session currentSession(HttpExchange exchange) {
        String token = sessionToken(exchange);
        Session session = sessions.get(token);
        if (session == null) return null;
        if (!session.expiry().isAfter(Instant.now())
                || (session.userId() != null && accounts.activeAccount(session.userId()).isEmpty())) {
            sessions.remove(token, session);
            return null;
        }
        if (session.userId() != null && !accountTransportAllowed(exchange)) return null;
        return session;
    }

    private void sessionStatus(HttpExchange exchange) throws IOException {
        Session session = currentSession(exchange);
        if (session == null) {
            json(exchange, 200, Map.of("authenticated", false, "accountLoginAvailable", accountTransportAllowed(exchange)));
        } else {
            json(exchange, 200, Map.of("authenticated", true, "mode", session.mode(),
                    "accountLoginAvailable", accountTransportAllowed(exchange)));
        }
    }

    private Session authenticated(HttpExchange exchange) {
        Session session = currentSession(exchange);
        if (session == null) throw new Problem(401, "会话已结束，请重新登录。");
        return session;
    }

    private String sessionToken(HttpExchange exchange) {
        String cookie = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookie != null) for (String part : cookie.split(";")) {
            if (part.strip().startsWith(COOKIE + "=")) {
                String value = part.strip().substring(COOKIE.length() + 1);
                return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                        ? value.substring(1, value.length() - 1) : value;
            }
        }
        return "";
    }

    private void state(HttpExchange exchange, Session session) throws IOException {
        Map<String, String> query = query(exchange.getRequestURI());
        Profile actor = actor(session, query.containsKey("profile") ? Long.valueOf(query.get("profile")) : null);
        boolean demo = session.userId() == null;
        var students = users.findAllStudents();
        var demoProfiles = service.profiles();
        var demoIds = new HashSet<Long>();
        demoProfiles.forEach(profile -> demoIds.add(profile.id()));
        var accountIds = new HashSet<Long>();
        students.stream().filter(WebAccounts::isAccount).forEach(user -> accountIds.add(user.id()));
        var visibleOwners = demo ? demoIds : accountIds;
        var listings = service.market(query.getOrDefault("q", ""),
                query.containsKey("category") ? Long.valueOf(query.get("category")) : null).stream()
                .filter(item -> visibleOwners.contains(item.ownerId())).toList();
        var history = service.history(actor);
        var result = new LinkedHashMap<String, Object>();
        result.put("mode", session.mode());
        result.put("profiles", demo ? demoProfiles : List.of(actor));
        var people = new HashSet<Long>();
        listings.forEach(item -> people.add(item.ownerId()));
        var sellers = new LinkedHashMap<Long, DemoService.PeerProfile>();
        for (var user : students) {
            if (people.contains(user.id())) {
                var credit = service.credit(new Profile(user.id(), user.username()));
                sellers.put(user.id(), new DemoService.PeerProfile(user.id(), credit, user.createdAt()));
            }
        }
        result.put("sellers", sellers);
        history.forEach(record -> { people.add(record.ownerId()); people.add(record.requesterId()); });
        people.add(actor.id());
        result.put("people", demo ? demoProfiles : students.stream().filter(user -> people.contains(user.id()))
                .map(user -> new Profile(user.id(), user.username())).toList());
        result.put("categories", service.categories());
        var buildings = new LinkedHashMap<String, Object>();
        for (CampusBuilding building : CampusBuilding.values()) {
            buildings.put(building.name(), Map.of("label", building.label(), "campus", building.campus()));
        }
        result.put("buildings", buildings);
        result.put("actor", actor);
        result.put("credit", service.credit(actor));
        result.put("joinedAt", service.joinedAt(actor));
        result.put("ownedItems", service.myItems(actor));
        result.put("items", listings);
        var visible = new HashSet<Long>();
        listings.forEach(item -> visible.add(item.id()));
        result.put("galleries", database.executeWithConnection(c -> {
            var revisions = new LinkedHashMap<Long,String>();
            try (var q=c.createStatement(); var rows=q.executeQuery("SELECT item_id,revision FROM item_galleries")) {
                while(rows.next()) if(visible.contains(rows.getLong(1))) revisions.put(rows.getLong(1),rows.getString(2));
            }
            return revisions;
        }));
        result.put("history", history);
        result.put("notices", service.notifications(actor));
        Map<String, Object> peers = new LinkedHashMap<>();
        for (var record : history) peers.put(Long.toString(record.id()), service.peerProfile(actor, record.id()));
        result.put("peers", peers);
        result.put("serverTime", Instant.now());
        json(exchange, 200, result);
    }

    private void action(HttpExchange exchange, Session session, JsonObject request) throws IOException {
        Profile actor = actor(session, request.has("profileId") ? number(request, "profileId") : null);
        if (!request.has("requestId")) {
            reviewUploads(actor, request);
            applyAction(actor, request);
            json(exchange, 200, Map.of("ok", true));
            return;
        }
        String requestId = string(request, "requestId");
        if (!requestId.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("操作编号格式不正确。");
        var payload = new TreeMap<>(request.asMap());
        payload.remove("requestId");
        payload.put("profileId", new JsonPrimitive(actor.id()));
        String hash = payloadHash(gson.toJson(payload));
        var result = request.has("photos") ? receipts.findPriorResult(requestId, hash) : null;
        if (result == null) {
            reviewUploads(actor, request);
            result = receipts.execute(requestId, hash, () -> applyAction(actor, request));
        }
        if (result == WebActionReceipts.Result.CONFLICT) throw new Problem(409, "同一操作编号已用于另一笔请求，请刷新后重试。");
        json(exchange, 200, Map.of("ok", true, "replayed", result == WebActionReceipts.Result.REPLAYED));
    }

    private static String payloadHash(String payload) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private void readiness(HttpExchange exchange) throws IOException {
        try {
            receipts.checkReadable();
        } catch (DataAccessException unavailable) {
            json(exchange, 503, Map.of("status", "unavailable"));
            return;
        }
        json(exchange, 200, Map.of("status", "ready"));
    }

    private void applyAction(Profile actor, JsonObject request) {
        switch (string(request, "action")) {
            case "publish" -> database.inWriteTransaction(() -> {
                long id = service.publish(actor, new DemoService.Draft(number(request, "categoryId"),
                    string(request, "title"), string(request, "description"),
                    DemoService.Condition.valueOf(string(request, "condition")),
                    DemoService.TradeType.valueOf(string(request, "type")), price(request),
                    optionalString(request, "swapNote"), location(request), time(request), integer(request, "quantity"),
                    building(request)));
                if (request.has("photos")) savePhotos(id, request.getAsJsonArray("photos"));
            });
            case "photos" -> database.inWriteTransaction(() -> {
                long id = ownedPhotoItem(actor, request);
                savePhotos(id, request.getAsJsonArray("photos"));
            });
            case "request" -> service.requestFromWeb(actor, number(request, "itemId"), string(request, "message"), integer(request, "quantity"));
            case "transition" -> service.transition(actor, number(request, "exchangeId"),
                    DemoService.Action.valueOf(string(request, "transition")),
                    request.has("termsVersion") ? integer(request, "termsVersion") : null);
            case "message" -> service.sendMessage(actor, number(request, "exchangeId"), string(request, "message"));
            case "propose" -> service.proposeTerms(actor, number(request, "exchangeId"), price(request), location(request), time(request));
            case "respond" -> service.respondToProposal(actor, number(request, "exchangeId"), number(request, "proposalId"), bool(request, "agree"));
            case "counter" -> service.counterProposal(actor, number(request, "exchangeId"), number(request, "proposalId"),
                    price(request), location(request), time(request));
            case "withdraw" -> service.withdrawProposal(actor, number(request, "exchangeId"), number(request, "proposalId"));
            case "review" -> service.review(actor, number(request, "exchangeId"), integer(request, "stars"), optionalString(request, "comment"));
            case "readNotice" -> service.markNotificationRead(actor, number(request, "noticeId"));
            case "fillLocation" -> service.fillMeetupLocation(actor, number(request, "itemId"), location(request), time(request));
            default -> throw new IllegalArgumentException("操作不存在。");
        }
    }

    private Profile actor(Session session, Long requestedId) {
        if (session.userId() != null) {
            if (requestedId != null && !session.userId().equals(requestedId)) {
                throw new Problem(403, "请使用当前登录账号操作。");
            }
            return accounts.activeAccount(session.userId()).map(user -> new Profile(user.id(), user.username()))
                    .orElseThrow(() -> new Problem(401, "账号暂不可用，请重新登录。"));
        }
        var profiles = service.profiles();
        if (requestedId == null) {
            return profiles.stream().filter(profile -> profile.label().equals("陈同学")).findFirst()
                    .or(() -> profiles.stream().findFirst())
                    .orElseThrow(() -> new Problem(403, "当前没有可用的演示身份。"));
        }
        return profiles.stream().filter(profile -> profile.id() == requestedId).findFirst()
                .orElseThrow(() -> new Problem(403, "此身份不在演示环境中。"));
    }

    private void transcribe(HttpExchange exchange) throws IOException {
        if (!speechSlot.tryAcquire()) throw new Problem(429, "语音识别使用中，请稍后重试。");
        try {
            byte[] pcm = Base64.getDecoder().decode(string(body(exchange, 1_290_000), "pcm"));
            if (pcm.length == 0 || pcm.length > 960000 || pcm.length % 2 != 0)
                throw new Problem(400, "请选择 30 秒以内的录音。");
            var request = java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:18763/transcribe"))
                    .timeout(java.time.Duration.ofSeconds(40))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(pcm)).build();
            var response = speechClient.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new Problem(503, "语音识别暂不可用。");
            json(exchange,200,gson.fromJson(response.body(),JsonObject.class));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Problem(503,"语音识别已中断。");
        } catch (IOException e) {
            throw new Problem(503,"语音识别暂不可用，可直接输入文字。");
        } finally {
            speechSlot.release();
        }
    }

    private long ownedPhotoItem(Profile actor, JsonObject request) {
        long id = number(request, "itemId");
        if (service.myItems(actor).stream().noneMatch(item -> item.id() == id)) {
            throw new Problem(403, "仅发布人可以编辑图片。");
        }
        return id;
    }

    private void reviewUploads(Profile actor, JsonObject request) {
        String action = string(request, "action");
        if (action.equals("photos")) ownedPhotoItem(actor, request);
        else if (!action.equals("publish") || !request.has("photos")) return;
        if (!request.has("photos") || !request.get("photos").isJsonArray()) {
            throw new Problem(400, "图片格式不正确。");
        }
        var photos = request.getAsJsonArray("photos");
        if (photos.size() > 6) throw new Problem(400, "最多上传六张图片。");
        if (photos.isEmpty()) return;
        if (!photoReviewSlot.tryAcquire()) throw new Problem(429, "图片审核繁忙，请稍后重试。");
        try {
            for (int i = 0; i < photos.size(); i++) reviewPhoto(photos.get(i), i + 1);
        } finally {
            photoReviewSlot.release();
        }
    }

    private void reviewPhoto(JsonElement photo, int position) {
        String invalid = "第 " + position + " 张图片无法读取，请重新选择。";
        if (!photo.isJsonPrimitive() || !photo.getAsJsonPrimitive().isString()) throw new Problem(400, invalid);
        String data = photo.getAsString();
        if (data.length() > 320_000 || !data.startsWith(JPEG_PREFIX + "/9j/")) throw new Problem(400, invalid);
        byte[] jpeg;
        try {
            jpeg = Base64.getDecoder().decode(data.substring(JPEG_PREFIX.length()));
        } catch (IllegalArgumentException malformed) {
            throw new Problem(400, invalid);
        }
        var request = HttpRequest.newBuilder(photoReviewUri).timeout(Duration.ofSeconds(3))
                .header("Content-Type", "image/jpeg")
                .POST(HttpRequest.BodyPublishers.ofByteArray(jpeg)).build();
        int status;
        String unavailable = "图片审核暂不可用，请稍后重试。";
        try {
            status = photoReviewClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Problem(503, unavailable);
        } catch (IOException failure) {
            throw new Problem(503, unavailable);
        }
        switch (status) {
            case 204 -> { }
            case 400 -> throw new Problem(400, invalid);
            case 422 -> throw new Problem(422, "第 " + position + " 张图片未通过内容审核，请更换后重新提交。");
            default -> throw new Problem(503, unavailable);
        }
    }

    private void savePhotos(long id, JsonArray photos) {
        new edu.campus.circulation.repository.ItemGalleries(database).save(id, photos);
    }

    private JsonObject body(HttpExchange exchange) throws IOException {
        return body(exchange,BODY_LIMIT);
    }

    private JsonObject body(HttpExchange exchange, int limit) throws IOException {
        if (!"1".equals(exchange.getRequestHeaders().getFirst("X-Demo-Request")))
            throw new Problem(403, "请从演示页面提交操作。");
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null) {
            try {
                URI uri = URI.create(origin);
                if (!(uri.getScheme().equals("http") || uri.getScheme().equals("https"))
                        || !java.util.Objects.equals(uri.getRawAuthority(), exchange.getRequestHeaders().getFirst("Host")))
                    throw new Problem(403, "不允许跨站提交。");
            } catch (IllegalArgumentException | NullPointerException invalid) { throw new Problem(403, "请求来源不正确。"); }
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.split(";", 2)[0].strip().equalsIgnoreCase("application/json"))
            throw new Problem(415, "请使用 JSON 格式提交。");
        byte[] bytes = exchange.getRequestBody().readNBytes(limit + 1);
        if (bytes.length > limit) throw new Problem(413, "请求内容过长。");
        JsonElement value = gson.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonElement.class);
        if (value == null || !value.isJsonObject()) throw new IllegalArgumentException("请求内容格式不正确。");
        return value.getAsJsonObject();
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("缺少或无效的字段：" + key);
        return value.getAsString();
    }
    private static String optionalString(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? string(object, key) : "";
    }
    private static long number(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("缺少或无效的数字：" + key);
        try { return value.getAsBigDecimal().longValueExact(); }
        catch (ArithmeticException invalid) { throw new IllegalArgumentException("请输入有效整数：" + key); }
    }
    private static int integer(JsonObject object, String key) {
        try { return Math.toIntExact(number(object, key)); }
        catch (ArithmeticException invalid) { throw new IllegalArgumentException("数字超出范围：" + key); }
    }
    private static Long nullableNumber(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? number(object, key) : null;
    }
    private static boolean bool(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException("无效的选择：" + key);
        return value.getAsBoolean();
    }
    private static MeetupLocation location(JsonObject request) {
        return new MeetupLocation(Campus.valueOf(string(request, "campus")), string(request, "place"));
    }
    private static CampusBuilding building(JsonObject request) {
        String code = optionalString(request, "building");
        if (code.isBlank()) return null;
        try { return CampusBuilding.valueOf(code); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("请选择地图中的楼栋。"); }
    }
    private static Long price(JsonObject request) {
        Long value = nullableNumber(request, "priceCents");
        if (value != null && (value <= 0 || value > 99_999_999_999L))
            throw new IllegalArgumentException("单价须为 0.01–999999999.99 元。");
        return value;
    }
    private static Instant time(JsonObject request) {
        try { return Instant.parse(string(request, "meetupAt")); }
        catch (java.time.DateTimeException invalid) {
            throw new IllegalArgumentException("交易时间格式不正确，请重新选择北京时间。", invalid);
        }
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> values = new LinkedHashMap<>();
        if (uri.getRawQuery() != null) for (String part : uri.getRawQuery().split("&")) {
            String[] pair = part.split("=", 2);
            values.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.length == 2 ? pair[1] : "", StandardCharsets.UTF_8));
        }
        return values;
    }

    private void asset(HttpExchange exchange, String path) throws IOException {
        String resource = switch (path) {
            case "/", "/index.html" -> "/web/index.html";
            case "/app.js", "/app.css", "/campus-map.js" -> "/web" + path;
            case "/campus-map/guizishan.tsv", "/campus-map/nanhu.tsv" -> path;
            default -> throw new Problem(404, "页面不存在。");
        };
        try (var stream = getClass().getResourceAsStream(resource)) {
            if (stream == null) throw new Problem(404, "页面不存在。");
            String type = resource.endsWith(".tsv") ? "text/tab-separated-values"
                    : resource.endsWith(".html") ? "text/html" : resource.endsWith(".css") ? "text/css" : "text/javascript";
            exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
            byte[] bytes = stream.readAllBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private void json(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = gson.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static final class Problem extends RuntimeException {
        private final int status;
        Problem(int status, String message) { super(message); this.status = status; }
    }
    private static final class Attempts {
        private final Instant until;
        private int count;
        Attempts(Instant until) { this.until = until; }
    }

    private record Session(Long userId, Instant expiry) {
        String mode() { return userId == null ? "demo" : "account"; }
    }
}
