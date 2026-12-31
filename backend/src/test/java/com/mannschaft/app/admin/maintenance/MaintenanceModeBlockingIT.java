package com.mannschaft.app.admin.maintenance;

import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.billing.invoice.StripeWebhookPayloadFixture;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.line.ScopeType;
import com.mannschaft.app.line.entity.LineBotConfigEntity;
import com.mannschaft.app.line.repository.LineBotConfigRepository;
import com.mannschaft.app.webhook.entity.IncomingWebhookTokenEntity;
import com.mannschaft.app.webhook.repository.IncomingWebhookTokenRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.method.HandlerMethod;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** CMP-261224-2207 試練: リクエストの遮断と例外（AC-1〜5・7〜9・11・12）。 */
@DisplayName("稼働モード: リクエストの遮断（AC-1〜5・7〜9・11・12）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MaintenanceModeBlockingIT extends AbstractMaintenanceModeIT {

    private static final String ORIGIN = "http://localhost:3000";
    private static final String ME = "/api/v1/users/me";
    private static final String LINE_CHANNEL_SECRET = "secret";

    @Autowired private LineBotConfigRepository lineBotConfigs;
    @Autowired private IncomingWebhookTokenRepository incomingTokens;
    @Autowired private EncryptionService encryption;
    @Value("${mannschaft.stripe.webhook-secret}") private String stripeSecret;
    @Value("${mannschaft.jwt.secret}") private String jwtSecret;

    // ===== AC-1 全面停止 =====

    @Test
    @DisplayName("AC-1: 全面停止中は GET も POST も 503 と全面停止のコードで、Retry-After は終了予定までの秒数")
    void AC1_全面停止は読み書きとも503で終了予定までの秒数を返す() throws Exception {
        MaintenanceScheduleEntity active = mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.ACTIVE,
                Duration.ofMinutes(-10), Duration.ofMinutes(50));
        mode.enter(SystemOperationMode.MAINTENANCE, active.getId());

        for (MvcResult result : List.of(get(MY_TODOS, memberToken), post(TODOS, memberToken, todoJson("止まる")),
                get("/api/v1/public/feature-flags", null))) {
            assertBlocked(result, SystemOperationMode.MAINTENANCE, result.getRequest().getRequestURI());
            assertThat(result.getResponse().getHeader(HttpHeaders.RETRY_AFTER)).as("Retry-After").matches("\\d+");
            assertThat(Long.parseLong(result.getResponse().getHeader(HttpHeaders.RETRY_AFTER)))
                    .as("終了予定（50分後）までの秒数").isBetween(2_970L, 3_000L);
        }
        assertThat(todoCount()).as("遮断した POST は DB に残らない").isZero();
    }

    @Test
    @DisplayName("AC-1: 終了予定が無い即時切替では Retry-After を付けない")
    void AC1_終了予定が無ければRetryAfterを付けない() throws Exception {
        mode.enter(SystemOperationMode.MAINTENANCE);

        MvcResult result = get(MY_TODOS, memberToken);

        assertBlocked(result, SystemOperationMode.MAINTENANCE, "GET");
        assertThat(result.getResponse().getHeader(HttpHeaders.RETRY_AFTER)).isNull();
    }

    @Test
    @DisplayName("AC-1: 503 の文言は利用者の言語で返る")
    void AC1_文言は利用者の言語になる() throws Exception {
        mode.enter(SystemOperationMode.MAINTENANCE);

        MvcResult result = mockMvc.perform(builder(HttpMethod.GET, "/api/v1/public/feature-flags", null, null)
                .header(HttpHeaders.ACCEPT_LANGUAGE, "en")).andReturn();

        assertBlocked(result, SystemOperationMode.MAINTENANCE, "GET");
        assertThat(json(result).path("error").path("message").asText())
                .isEqualTo("The service is currently under maintenance. Please try again later");
    }

    // ===== AC-2 閲覧のみ =====

    @Test
    @DisplayName("AC-2: 閲覧のみの間は GET が 200、POST/PUT/PATCH/DELETE は 503 で DB が変わらない")
    void AC2_閲覧のみは書き込みだけを止める() throws Exception {
        MvcResult created = post(TODOS, memberToken, todoJson("元の題名"));
        assertThat(statusOf(created)).as("前提: 通常時は作成できる").isEqualTo(201);
        String own = TODOS + "/" + json(created).path("data").path("id").asLong();
        List<Map<String, Object>> before = myTodoRows();
        mode.enter(SystemOperationMode.READ_ONLY);

        assertThat(statusOf(get(own, memberToken))).as("詳細の GET").isEqualTo(200);
        assertThat(statusOf(get(MY_TODOS, memberToken))).as("一覧の GET").isEqualTo(200);
        assertBlocked(post(TODOS, memberToken, todoJson("増える")), SystemOperationMode.READ_ONLY, "POST");
        assertBlocked(send(HttpMethod.PUT, own, memberToken, todoJson("変わる")), SystemOperationMode.READ_ONLY, "PUT");
        assertBlocked(send(HttpMethod.PATCH, own, memberToken, "{\"dueDate\":\"2030-01-01\"}"),
                SystemOperationMode.READ_ONLY, "PATCH");
        assertBlocked(send(HttpMethod.DELETE, own, memberToken, null), SystemOperationMode.READ_ONLY, "DELETE");
        assertThat(myTodoRows()).as("DB は変わらない").isEqualTo(before);

        // 対照: 同じ要求が通常時には通る（パスや本文の誤りで止まっていたのではない）。
        mode.enter(SystemOperationMode.NORMAL);
        assertThat(statusOf(send(HttpMethod.PUT, own, memberToken, todoJson("変わる")))).isEqualTo(200);
        assertThat(statusOf(send(HttpMethod.PATCH, own, memberToken, "{\"dueDate\":\"2030-01-01\"}"))).isEqualTo(200);
        assertThat(statusOf(send(HttpMethod.DELETE, own, memberToken, null))).isEqualTo(204);
    }

    // ===== AC-3 書き込みを伴う GET =====

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/billing/checkout/success", "/billing/checkout/cancel", "/billing/portal/return",
            "/billing/payment-action/return", "/api/v1/auth/oauth/link/google/callback",
            "/api/v1/auth/oauth/google/auth-url", "/api/v1/ads/unsubscribe", "/api/v1/ads/pixels/open"})
    @DisplayName("AC-3: 閲覧のみの間、書き込みを伴う GET は 503（同じ処理が動く HEAD も）")
    void AC3_書き込みを伴うGETは止まる(String path) throws Exception {
        mode.enter(SystemOperationMode.READ_ONLY);

        for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.HEAD)) {
            MvcResult result = send(method, path, null, null);
            assertBlocked(result, SystemOperationMode.READ_ONLY, method + " " + path);
            assertThat(result.getHandler()).as("ハンドラに到達していない").isNull();
        }

        // 対照: 通常時は実在のハンドラへ届く（実在しないパスを並べても気付けないため）。
        mode.enter(SystemOperationMode.NORMAL);
        assertThat(get(path, null).getHandler()).as("%s は実在する", path).isInstanceOf(HandlerMethod.class);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/billing/checkout/%73uccess", "/api/v1/auth/%6Fauth/google/auth-url",
            "/api/v1/ads/%75nsubscribe", "/api/v1/ads/pixels/ope%6E"})
    @DisplayName("AC-3: 閲覧のみの間、文字をエンコードしても書き込みを伴う GET を動かせない")
    void AC3_エンコードしてもすり抜けられない(String rawPath) throws Exception {
        enterAndProve(SystemOperationMode.READ_ONLY);

        MvcResult result = mockMvc.perform(request(HttpMethod.GET, URI.create("http://localhost" + rawPath)))
                .andReturn();

        assertBlocked(result, SystemOperationMode.READ_ONLY, "GET " + rawPath);
        assertThat(result.getHandler()).as("ハンドラに到達していない").isNull();
    }

    // ===== HEAD =====

    @Test
    @DisplayName("AC-1・2: HEAD は GET と同じ扱い（閲覧のみなら通り、全面停止なら 503）")
    void AC2_HEADはGETと同じ扱い() throws Exception {
        enterAndProve(SystemOperationMode.READ_ONLY);
        assertThat(statusOf(send(HttpMethod.HEAD, MY_TODOS, memberToken, null))).as("閲覧のみ").isEqualTo(200);

        mode.enter(SystemOperationMode.MAINTENANCE);
        assertBlocked(send(HttpMethod.HEAD, MY_TODOS, memberToken, null), SystemOperationMode.MAINTENANCE, "HEAD");
    }

    // ===== AC-4・5 運営 API =====

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-4: 両モードで SYSTEM_ADMIN は /system-admin/** を読み書きできる")
    void AC4_運営者は運営APIを読み書きできる(SystemOperationMode target) throws Exception {
        enterAndProve(target);

        assertThat(statusOf(get(SCHEDULES_API, operatorToken))).as("一覧").isEqualTo(200);
        MvcResult created = post(SCHEDULES_API, operatorToken, """
                {"title":"次回の予定","message":null,"mode":"READ_ONLY",
                 "startsAt":"2035-01-01T10:00:00","endsAt":"2035-01-01T11:00:00"}""");
        assertThat(statusOf(created)).as("作成").isEqualTo(201);
        long id = json(created).path("data").path("id").asLong();
        mode.own(id);
        assertThat(statusOf(send(HttpMethod.PUT, SCHEDULES_API + "/" + id, operatorToken, """
                {"title":"変更後","message":null,"mode":"READ_ONLY",
                 "startsAt":"2035-01-01T10:00:00","endsAt":"2035-01-01T12:00:00"}"""))).as("更新").isEqualTo(200);
        assertThat(statusOf(send(HttpMethod.DELETE, SCHEDULES_API + "/" + id, operatorToken, null)))
                .as("取消").isEqualTo(204);
        assertThat(mode.statusInDb(id)).isEqualTo("CANCELLED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-5: 両モードで /system-admin/** は一般利用者 403・未認証 401 のまま")
    void AC5_運営APIの認可は変わらない(SystemOperationMode target) throws Exception {
        enterAndProve(target);

        for (String path : List.of(SCHEDULES_API, MODE_API)) {
            assertThat(statusOf(get(path, memberToken))).as("一般利用者の GET %s", path).isEqualTo(403);
            assertThat(statusOf(get(path, null))).as("未認証の GET %s", path).isEqualTo(401);
        }
        String normal = "{\"mode\":\"NORMAL\"}";
        assertThat(statusOf(send(HttpMethod.PUT, MODE_API, memberToken, normal))).isEqualTo(403);
        assertThat(statusOf(send(HttpMethod.PUT, MODE_API, null, normal))).isEqualTo(401);
        assertThat(mode.modeInDb()).as("権限の無い切替で状態は変わらない").isEqualTo(target.name());
    }

    @Test
    @DisplayName("AC-4: SYSTEM_ADMIN でも運営 API 以外は遮断される（ロールで素通ししない）")
    void AC4_運営者でも運営API以外は止まる() throws Exception {
        mode.enter(SystemOperationMode.MAINTENANCE);

        assertBlocked(get(MY_TODOS, operatorToken), SystemOperationMode.MAINTENANCE, "運営者の GET /todos/my");
    }

    // ===== AC-6 画面の復旧に要る本人情報 =====

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-6: 両モードで GET /users/me は本人の分だけを返し、未認証は 401。更新と退会は 503")
    void AC6_本人情報は読めて変えられない(SystemOperationMode target) throws Exception {
        enterAndProve(target);

        MvcResult mine = get(ME, memberToken);
        assertThat(statusOf(mine)).as("一般利用者").isEqualTo(200);
        assertThat(json(mine).path("data").path("id").asLong()).as("本人の分").isEqualTo(memberId);
        assertThat(json(mine).path("data").path("systemRole").asText()).isNotEqualTo("SYSTEM_ADMIN");
        assertThat(statusOf(get(ME, null))).as("未認証").isEqualTo(401);

        assertBlocked(send(HttpMethod.PUT, ME, memberToken, "{}"), target, "PUT /users/me");
        assertBlocked(send(HttpMethod.DELETE, ME, memberToken, "{}"), target, "DELETE /users/me");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/v1/users/me/oauth", "/api/v1/users/me/", "/api/v1/users/mex", "/api/v1/users",
            "/api/v1/users/me/login-history"})
    @DisplayName("AC-9: 全面停止中、GET /users/me の配下と似たパスは 503")
    void AC9_本人情報に似たパスは例外にならない(String path) throws Exception {
        enterAndProve(SystemOperationMode.MAINTENANCE);

        assertBlocked(get(path, memberToken), SystemOperationMode.MAINTENANCE, "GET " + path);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/v1/users/%6De", "/api/v1/users/me%2Foauth", "/api/v1/users/me/%2e%2e/me/oauth",
            "/api/v1/users/me/../me/oauth", "/api/v1/users/me;/oauth", "//api/v1/users/me", "/api/v1/users//me"})
    @DisplayName("AC-9: 全面停止中、細工した /users/me のパスは業務へ届かない")
    void AC9_細工した本人情報のパスは届かない(String rawPath) throws Exception {
        enterAndProve(SystemOperationMode.MAINTENANCE);

        MvcResult result = mockMvc.perform(request(HttpMethod.GET, URI.create("http://localhost" + rawPath))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + memberToken)).andReturn();

        assertThat(statusOf(result)).as("業務へ届いていない: %s", rawPath).isIn(400, 503);
        assertThat(result.getHandler()).as("ハンドラに到達していない").isNull();
    }

    // ===== AC-7 ヘルスチェックと CORS =====

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-7: 両モードで /actuator/health は 200、OPTIONS は CORS 付きで通り、503 にも CORS が付く")
    void AC7_ヘルスチェックとCORSは生きている(SystemOperationMode target) throws Exception {
        enterAndProve(target);

        assertThat(statusOf(get("/actuator/health", null))).as("ECS のヘルスチェック").isEqualTo(200);
        assertThat(statusOf(get("/actuator/metrics", memberToken))).as("health 以外の認可は従来どおり").isEqualTo(403);

        MvcResult preflight = mockMvc.perform(options(TODOS).servletPath(TODOS).header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")).andReturn();
        assertThat(statusOf(preflight)).as("事前確認").isEqualTo(200);
        assertThat(allowOrigin(preflight)).isEqualTo(ORIGIN);
        MvcResult plainOptions = mockMvc.perform(options(TODOS).servletPath(TODOS)
                .header(HttpHeaders.ORIGIN, ORIGIN)).andReturn();
        assertThat(statusOf(plainOptions)).as("事前確認でない OPTIONS").isEqualTo(200);
        assertThat(allowOrigin(plainOptions)).isEqualTo(ORIGIN);

        MvcResult blocked = mockMvc.perform(builder(HttpMethod.POST, TODOS, memberToken, todoJson("止まる"))
                .header(HttpHeaders.ORIGIN, ORIGIN)).andReturn();
        assertBlocked(blocked, target, "別オリジンの POST");
        assertThat(allowOrigin(blocked)).as("503 にも CORS ヘッダー").isEqualTo(ORIGIN);
    }

    // ===== AC-8 期限切れトークン =====

    @Test
    @DisplayName("AC-8: 全面停止中、期限切れトークンの要求は 401 でなく 503")
    void AC8_期限切れトークンでも503() throws Exception {
        Instant now = Instant.now();
        String expired = Jwts.builder().subject(String.valueOf(memberId)).id(UUID.randomUUID().toString())
                .claim("roles", List.of("USER")).issuer("mannschaft")
                .issuedAt(Date.from(now.minusSeconds(3_600))).expiration(Date.from(now.minusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8))).compact();
        assertThat(statusOf(get(MY_TODOS, expired))).as("対照: 通常時は 401").isEqualTo(401);
        mode.enter(SystemOperationMode.MAINTENANCE);

        assertBlocked(get(MY_TODOS, expired), SystemOperationMode.MAINTENANCE, "期限切れトークンの GET");
    }

    // ===== AC-9 例外のすり抜け =====

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            // 前方一致の境界
            "GET, /api/v1/system-adminx", "GET, /api/v1/system-adminx/maintenance-mode", "GET, /actuatorx/health",
            "GET, /API/V1/SYSTEM-ADMIN/maintenance-mode", "GET, /x/api/v1/system-admin/maintenance-mode",
            // 厳密一致の境界（続き・末尾スラッシュ・メソッド違い）
            "POST, /api/v1/auth/loginx", "POST, /api/v1/auth/login/", "POST, /api/v1/auth/login/x",
            "GET, /api/v1/auth/login", "PUT, /api/v1/auth/refresh", "POST, /api/v1/auth/2fa/validate/x",
            "GET, /api/v1/public/maintenance-status/x", "POST, /api/v1/public/maintenance-status"})
    @DisplayName("AC-9: 例外に似たパス・メソッド違いは全面停止中に 503")
    void AC9_似たパスは例外にならない(String method, String path) throws Exception {
        mode.enter(SystemOperationMode.MAINTENANCE);

        assertBlocked(send(HttpMethod.valueOf(method), path, operatorToken, null),
                SystemOperationMode.MAINTENANCE, method + " " + path);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"//api/v1/system-admin/../todos/my", "/api/v1/system-admin/../todos/my",
            "/api/v1/system-admin//../todos/my", "/api/v1/system-admin/%2e%2e/todos/my",
            "/api/v1/system-admin/%2E%2E%2Ftodos/my", "/api/v1/system-admin/%252e%252e/todos/my",
            "/api/v1/system-admin;/../todos/my", "/actuator/../api/v1/todos/my", "/actuator/%2e%2e/api/v1/todos/my",
            "//api/v1/todos/my", "/api/v1/%74odos/my"})
    @DisplayName("AC-9: //・..・エンコードしたパスで例外をすり抜けて業務 API へ届かない")
    void AC9_細工したパスですり抜けられない(String rawPath) throws Exception {
        enterAndProve(SystemOperationMode.MAINTENANCE);

        MvcResult result = mockMvc.perform(request(HttpMethod.GET, URI.create("http://localhost" + rawPath))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + memberToken)).andReturn();

        // 400 は Spring Security の StrictHttpFirewall が不正なパスとして拒否したもの。
        // 二重エンコードは復号しても運営 API 配下の実在しないパスなので、一般利用者の 403 になる。
        assertThat(statusOf(result)).as("業務 API へ届いていない: %s", rawPath).isIn(400, 403, 503);
        assertThat(result.getHandler()).as("ハンドラに到達していない").isNull();
    }

    // ===== AC-11 会員登録・OAuth・パスワード再設定 =====

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-11: 会員登録・OAuth・パスワード再設定は両モードで 503")
    void AC11_運営者の復帰に要らない認証は止まる(SystemOperationMode target) throws Exception {
        String email = "maintenance-register-" + UUID.randomUUID() + "@example.com";
        long usersBefore = count("SELECT COUNT(*) FROM users");
        mode.enter(target);

        assertBlocked(post("/api/v1/auth/register", null, """
                {"email":"%s","password":"Maint-Passw0rd!2026","lastName":"試練","firstName":"保守","nickname":"試練",
                 "postalCode":"123-4567","locale":"ja","timezone":"Asia/Tokyo","birth_date":"1990-01-01",
                 "privacyPolicyAccepted":true,"privacyPolicyVersion":"1.1.0"}"""
                .formatted(email)), target, "会員登録");
        assertBlocked(post("/api/v1/auth/oauth/google", null, "{\"code\":\"x\"}"), target, "OAuth ログイン");
        assertBlocked(post("/api/v1/auth/oauth/link/confirm", null, "{\"token\":\"x\"}"), target, "OAuth 連携の確定");
        assertBlocked(post("/api/v1/auth/password-reset/request", null, "{\"email\":\"" + email + "\"}"),
                target, "パスワード再設定の申請");
        assertBlocked(post("/api/v1/auth/password-reset/confirm", null,
                "{\"token\":\"x\",\"newPassword\":\"Maint-Passw0rd!2026\"}"), target, "パスワード再設定の確定");
        assertBlocked(post("/api/v1/auth/verify-email", null, "{\"token\":\"x\"}"), target, "メール認証");
        assertThat(count("SELECT COUNT(*) FROM users")).as("利用者は増えない").isEqualTo(usersBefore);
    }

    // ===== AC-12 Webhook =====

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-12: Webhook 受信口は両モードで 503 になり、受信済みとして記録しない。復旧後の再送は受け取る")
    void AC12_Webhookは503で記録しない(SystemOperationMode target) throws Exception {
        String eventId = "evt_maintenance_" + UUID.randomUUID().toString().replace("-", "");
        // 受信すれば必ず記録が残る種別を使う（記録しない種別では「記録が無い」の検査が空振りになる）。
        String stripeBody = StripeWebhookPayloadFixture.event(eventId, "subscription_schedule.updated",
                "{\"id\":\"sub_sched_maintenance\",\"object\":\"subscription_schedule\"}");
        String lineSecret = "maintenance-" + UUID.randomUUID();
        LineBotConfigEntity bot = lineBotConfigs.save(LineBotConfigEntity.builder().scopeType(ScopeType.TEAM)
                .scopeId(990_778L).channelId("maintenance").webhookSecret(lineSecret).configuredBy(operatorId)
                .channelSecretEnc(encryption.encryptBytes(LINE_CHANNEL_SECRET.getBytes(StandardCharsets.UTF_8)))
                .channelAccessTokenEnc(encryption.encryptBytes("token".getBytes(StandardCharsets.UTF_8))).build());
        IncomingWebhookTokenEntity incoming = incomingTokens.save(IncomingWebhookTokenEntity.builder()
                .scopeType("TEAM").scopeId(990_778L).token(UUID.randomUUID().toString()).name("メンテナンス試練")
                .createdBy(operatorId).build());
        String stripeRows = "SELECT COUNT(*) FROM stripe_webhook_events WHERE event_id = '" + eventId + "'";
        String lineRows = "SELECT COUNT(*) FROM line_message_logs WHERE line_bot_config_id = " + bot.getId();
        String incomingRows = "SELECT COUNT(*) FROM incoming_webhook_tokens WHERE last_used_at IS NOT NULL AND id = "
                + incoming.getId();
        try {
            mode.enter(target);

            assertBlocked(stripe(stripeBody), target, "Stripe");
            assertBlocked(post("/api/v1/webhooks/stripe/connect", null, stripeBody), target, "Stripe Connect");
            assertBlocked(post("/api/v1/webhooks/stripe/ad-invoices", null, stripeBody), target, "Stripe 広告請求");
            assertBlocked(post("/api/v1/webhooks/google-calendar", null, null), target, "Google カレンダー");
            assertBlocked(line(lineSecret, "{\"events\":[]}"), target, "LINE");
            assertBlocked(post("/api/v1/webhooks/incoming/" + incoming.getToken(), null, "{\"a\":1}"), target, "Incoming Webhook");
            assertThat(count(stripeRows)).as("Stripe の受信記録").isZero();
            assertThat(count(lineRows)).as("LINE の受信記録").isZero();
            assertThat(count(incomingRows)).as("Incoming の使用記録").isZero();

            // 対照: 復旧後に同じ内容が再送されれば受け取り、記録する。
            mode.enter(SystemOperationMode.NORMAL);
            assertThat(statusOf(stripe(stripeBody))).isEqualTo(200);
            assertThat(statusOf(line(lineSecret, "{\"events\":[]}"))).isEqualTo(200);
            assertThat(statusOf(post("/api/v1/webhooks/incoming/" + incoming.getToken(), null, "{\"a\":1}"))).isEqualTo(200);
            assertThat(count(stripeRows)).isEqualTo(1);
            assertThat(count(lineRows)).isEqualTo(1);
            assertThat(count(incomingRows)).isEqualTo(1);
        } finally {
            jdbc.update("DELETE FROM stripe_webhook_events WHERE event_id = ?", eventId);
            jdbc.update("DELETE FROM line_message_logs WHERE line_bot_config_id = ?", bot.getId());
            jdbc.update("DELETE FROM line_bot_configs WHERE id = ?", bot.getId());
            jdbc.update("DELETE FROM incoming_webhook_tokens WHERE id = ?", incoming.getId());
        }
    }

    private MvcResult stripe(String body) throws Exception {
        String path = "/api/v1/webhooks/stripe";
        return mockMvc.perform(request(HttpMethod.POST, path).servletPath(path)
                .header("Stripe-Signature", StripeWebhookPayloadFixture.signature(body, stripeSecret))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    /** 正しい署名を付けて送る（署名が無いと稼働モードに関係なく 400 で拒否され、遮断の検査にならない）。 */
    private MvcResult line(String webhookSecret, String body) throws Exception {
        String path = "/api/v1/line/webhook/" + webhookSecret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(LINE_CHANNEL_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        return mockMvc.perform(request(HttpMethod.POST, path).servletPath(path)
                .header("X-Line-Signature", signature)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    private static String allowOrigin(MvcResult result) {
        return result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN);
    }

    private long todoCount() {
        return count("SELECT COUNT(*) FROM todos WHERE created_by = " + memberId);
    }

    private List<Map<String, Object>> myTodoRows() {
        return jdbc.queryForList("SELECT * FROM todos WHERE created_by = ? ORDER BY id", memberId);
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }
}
