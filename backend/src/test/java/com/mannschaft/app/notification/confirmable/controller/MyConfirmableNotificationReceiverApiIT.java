package com.mannschaft.app.notification.confirmable.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261002-1602 不具合1（試練 / red 先行）: 受信者本人が確認通知 1 件を読む API
 * {@code GET /api/v1/me/confirmable-notifications/{id}} の契約 IT。
 *
 * <p>正本: 陣立て書 PR1 — 応答 {@code MyConfirmableNotificationResponse}（id, title, body, priority, status,
 * scopeType, scopeId, scopeName?, deadlineAt, actionUrl, isConfirmed, confirmedAt, createdAt）。受信者の行
 * （user 一致・{@code excluded_at IS NULL}）で認可し、受信者でない人・除外・不在 ID はすべて同じ 404。
 * CANCELLED / EXPIRED は 200 で返し status に載せる。</p>
 *
 * <ul>
 *   <li>AC1-1/1-2: actionUrl なしの確認通知を、チーム・組織それぞれで受信者が開くと 200（404 にならない）。</li>
 *   <li>AC1-3: 確認すると 204、その後の取得で確認済み（isConfirmed=true・confirmedAt あり）。</li>
 *   <li>AC1-4: 未ログインは 401（FE はログイン画面へ）。受信者本人は 200。</li>
 *   <li>AC1-5: 受信者でない人・他テナント・除外・不在 ID は、同じ 404 と同じエラーコード・メッセージ。</li>
 *   <li>AC1-6: CANCELLED / EXPIRED は 200 で status に載る。</li>
 *   <li>AC1-7: actionUrl がある通知は actionUrl を返す（FE は関連ページへのリンクを出す）。</li>
 *   <li>AC1-8: すべての要求を実 JWT（Bearer）・実 Security フィルタで行う。</li>
 * </ul>
 *
 * <p>実 JWT・実フィルタ・実 MySQL（TEST_CONVENTION §3.1.2。認可を検査するため {@code addFilters=false} を使わない）。
 * DB はテストごとにロールバックする。MEMBER は memberships 経由で作り、roles / user_roles には書かない。</p>
 */
@AutoConfigureMockMvc(addFilters = true)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("確認通知 受信者の1件取得 API 契約（CMP-261002-1602 試練）")
class MyConfirmableNotificationReceiverApiIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/me/confirmable-notifications/";
    private static final long MISSING_ID = 987_654_321L;
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private ConfirmableNotificationRepository notificationRepository;
    @PersistenceContext private EntityManager em;

    enum Kind {
        TEAM(ScopeType.TEAM, com.mannschaft.app.membership.domain.ScopeType.TEAM),
        ORG(ScopeType.ORGANIZATION, com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION);

        final ScopeType entityScope;
        final com.mannschaft.app.membership.domain.ScopeType membershipScope;

        Kind(ScopeType entityScope, com.mannschaft.app.membership.domain.ScopeType membershipScope) {
            this.entityScope = entityScope;
            this.membershipScope = membershipScope;
        }
    }

    /** スコープ種別ごとのフィクスチャ。 */
    static final class Fx {
        Long scopeA;
        Long scopeB;          // 別テナント（他チーム / 他組織）
        Long recipient;       // スコープA のメンバーで受信者
        Long nonRecipient;    // スコープA のメンバーだが受信者でない
        Long excluded;        // スコープA のメンバーで受信者だが除外済み
        Long otherTenant;     // スコープB のメンバー（スコープA には所属しない）
        Long active;          // ACTIVE・actionUrl なし・締切あり
        Long withUrl;         // ACTIVE・actionUrl あり
        Long cancelled;
        Long expired;
        Long otherTenantNotif; // スコープB の通知（otherTenant が受信者）
        LocalDateTime deadline;
    }

    private Fx team;
    private Fx org;

    @BeforeEach
    void setUp() {
        team = createFixture(Kind.TEAM);
        org = createFixture(Kind.ORG);
        em.flush();
        em.clear();
    }

    private Fx fx(Kind kind) {
        return kind == Kind.TEAM ? team : org;
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1-1 / AC1-2 / AC1-8: 受信者本人は 200
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-1/1-2/1-8: actionUrl なしの確認通知を受信者本人が Bearer で開くと 200 で全項目が返る")
    void 受信者本人は200で全項目(Kind kind) throws Exception {
        Fx f = fx(kind);
        MvcResult result = perform(f.recipient, get(BASE + f.active));

        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        JsonNode data = json(result).path("data");
        assertThat(data.path("id").asLong()).isEqualTo(f.active);
        assertThat(data.path("title").asText()).isEqualTo("受信テスト 通知");
        assertThat(data.path("body").asText()).isEqualTo("受信テスト 本文");
        assertThat(data.path("priority").asText()).isEqualTo("HIGH");
        assertThat(data.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(data.path("scopeType").asText()).isEqualTo(kind.entityScope.name());
        assertThat(data.path("scopeId").asLong()).isEqualTo(f.scopeA);
        assertThat(data.hasNonNull("deadlineAt")).as("締切が返る").isTrue();
        // 締切はオフセット付きで出る。エンティティの壁時計（基準ゾーン）と同じ瞬間であること。
        assertThat(java.time.OffsetDateTime.parse(data.path("deadlineAt").asText()).toInstant()
                .truncatedTo(ChronoUnit.SECONDS))
                .isEqualTo(f.deadline.atZone(com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()
                        .truncatedTo(ChronoUnit.SECONDS));
        assertThat(data.path("actionUrl").isNull()).as("actionUrl なしは null").isTrue();
        assertThat(data.path("isConfirmed").asBoolean(true)).as("未確認").isFalse();
        assertThat(data.path("confirmedAt").isNull()).isTrue();
        assertThat(data.hasNonNull("createdAt")).isTrue();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1-5: 受信者でない人・他テナント・除外・不在 ID は同じ 404
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-5: 同スコープの非受信者・除外された受信者・他テナントの人は、不在IDと完全に同じ404")
    void 非受信者_除外_他テナントは不在と同じ404(Kind kind) throws Exception {
        Fx f = fx(kind);
        for (Long actor : List.of(f.nonRecipient, f.excluded, f.otherTenant)) {
            assertSameAsMissing(actor, f.active);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-5: 受信者が他テナントの実在する確認通知IDを指定しても、不在IDと完全に同じ404")
    void 他テナントの実在IDは不在と同じ404(Kind kind) throws Exception {
        Fx f = fx(kind);
        assertSameAsMissing(f.recipient, f.otherTenantNotif);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-5: 非受信者が取り消し済みの実在通知を開いても、状態を漏らさず不在と同じ404")
    void 非受信者の取り消し済み通知も不在と同じ404(Kind kind) throws Exception {
        Fx f = fx(kind);
        assertSameAsMissing(f.nonRecipient, f.cancelled);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1-6: CANCELLED / EXPIRED は 200
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-6: 取り消し済み（CANCELLED）・期限切れ（EXPIRED）も受信者には 200 で、status に状態が載る")
    void 取り消しと期限切れは200で状態を返す(Kind kind) throws Exception {
        Fx f = fx(kind);
        MvcResult cancelled = perform(f.recipient, get(BASE + f.cancelled));
        assertThat(cancelled.getResponse().getStatus()).as(body(cancelled)).isEqualTo(200);
        assertThat(json(cancelled).path("data").path("status").asText()).isEqualTo("CANCELLED");

        MvcResult expired = perform(f.recipient, get(BASE + f.expired));
        assertThat(expired.getResponse().getStatus()).as(body(expired)).isEqualTo(200);
        assertThat(json(expired).path("data").path("status").asText()).isEqualTo("EXPIRED");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1-7: actionUrl がある通知
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-7: actionUrl がある通知は actionUrl を返す（確認画面に関連ページへのリンクを出せる）")
    void actionUrlを返す(Kind kind) throws Exception {
        Fx f = fx(kind);
        MvcResult result = perform(f.recipient, get(BASE + f.withUrl));
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        assertThat(json(result).path("data").path("actionUrl").asText()).isEqualTo("/teams/1/schedules/9");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1-3: 確認すると 204、確認済みに変わる
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-3: 受信者が確認すると 204、その後の取得で isConfirmed=true・confirmedAt が入る")
    void 確認すると確認済みになる(Kind kind) throws Exception {
        Fx f = fx(kind);
        MvcResult confirm = perform(f.recipient, post(BASE + f.active + "/confirm"));
        assertThat(confirm.getResponse().getStatus()).as(body(confirm)).isEqualTo(204);
        em.flush();
        em.clear();

        MvcResult result = perform(f.recipient, get(BASE + f.active));
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        JsonNode data = json(result).path("data");
        assertThat(data.path("isConfirmed").asBoolean(false)).isTrue();
        assertThat(data.hasNonNull("confirmedAt")).isTrue();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1-4: 未ログイン
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1-4: 未ログイン（Authorization なし）は 401")
    void 未ログインは401() throws Exception {
        MvcResult result = perform(null, get(BASE + team.active));
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("AC1-4/1-8: 不正な Bearer トークンは 401（本人として扱わない）")
    void 不正なBearerは401() throws Exception {
        MvcResult result = mockMvc.perform(get(BASE + team.active)
                .header("Accept-Language", "ja")
                .header("Authorization", "Bearer invalid.token.value")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("非後退: 固定パス /pending は {id} に吸われず従来どおり 200")
    void pendingは従来どおり() throws Exception {
        MvcResult result = perform(team.recipient, get(BASE + "pending"));
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        assertThat(json(result).path("data").isArray()).isTrue();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void assertSameAsMissing(Long actor, Long realId) throws Exception {
        MvcResult missing = perform(actor, get(BASE + MISSING_ID));
        MvcResult real = perform(actor, get(BASE + realId));
        assertThat(missing.getResponse().getStatus()).as("不在IDは404: " + body(missing)).isEqualTo(404);
        JsonNode missingError = json(missing).path("error");
        assertThat(missingError.path("code").asText())
                .isEqualTo(ConfirmableNotificationErrorCode.NOT_FOUND.getCode());
        assertThat(real.getResponse().getStatus()).as("実在IDも404: " + body(real)).isEqualTo(404);
        JsonNode realError = json(real).path("error");
        assertThat(realError.path("code").asText()).isEqualTo(missingError.path("code").asText());
        assertThat(realError.path("message").asText()).isEqualTo(missingError.path("message").asText());
    }

    private MvcResult perform(Long actor, MockHttpServletRequestBuilder request) throws Exception {
        request.header("Accept-Language", "ja");
        if (actor != null) {
            request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("USER")));
        }
        return mockMvc.perform(request).andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String body(MvcResult result) {
        try {
            return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "<unreadable>";
        }
    }

    private Fx createFixture(Kind kind) {
        Fx f = new Fx();
        String p = "rcv-" + kind.name().toLowerCase();
        f.scopeA = kind == Kind.TEAM ? insertTeam("受信テスト チームA") : insertOrganization("受信テスト 組織A");
        f.scopeB = kind == Kind.TEAM ? insertTeam("受信テスト チームB") : insertOrganization("受信テスト 組織B");

        f.recipient = insertUser(p + "-recipient");
        f.nonRecipient = insertUser(p + "-non-recipient");
        f.excluded = insertUser(p + "-excluded");
        f.otherTenant = insertUser(p + "-other-tenant");

        membership(kind, f.recipient, f.scopeA);
        membership(kind, f.nonRecipient, f.scopeA);
        membership(kind, f.excluded, f.scopeA);
        membership(kind, f.otherTenant, f.scopeB);

        f.deadline = LocalDateTime.now().plusDays(2).withNano(0);
        f.active = saveNotification(kind, f.scopeA, ConfirmableNotificationStatus.ACTIVE, null, f.deadline);
        f.withUrl = saveNotification(kind, f.scopeA, ConfirmableNotificationStatus.ACTIVE,
                "/teams/1/schedules/9", null);
        f.cancelled = saveNotification(kind, f.scopeA, ConfirmableNotificationStatus.CANCELLED, null, null);
        f.expired = saveNotification(kind, f.scopeA, ConfirmableNotificationStatus.EXPIRED, null, null);
        f.otherTenantNotif = saveNotification(kind, f.scopeB, ConfirmableNotificationStatus.ACTIVE, null, null);

        for (Long n : List.of(f.active, f.withUrl, f.cancelled, f.expired)) {
            insertRecipient(n, f.recipient, false);
        }
        insertRecipient(f.active, f.excluded, true);
        insertRecipient(f.cancelled, f.excluded, true);
        insertRecipient(f.otherTenantNotif, f.otherTenant, false);
        return f;
    }

    private void membership(Kind kind, Long userId, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, kind.membershipScope, scopeId, RoleKind.MEMBER);
    }

    private Long saveNotification(Kind kind, Long scopeId, ConfirmableNotificationStatus status,
            String actionUrl, LocalDateTime deadline) {
        return notificationRepository.save(ConfirmableNotificationEntity.builder()
                .scopeType(kind.entityScope)
                .scopeId(scopeId)
                .title("受信テスト 通知")
                .body("受信テスト 本文")
                .priority(ConfirmableNotificationPriority.HIGH)
                .status(status)
                .actionUrl(actionUrl)
                .deadlineAt(deadline)
                .unconfirmedVisibility(UnconfirmedVisibility.CREATOR_AND_ADMIN)
                .totalRecipientCount(0)
                .build()).getId();
    }

    private void insertRecipient(Long notificationId, Long userId, boolean excluded) {
        em.persist(ConfirmableNotificationRecipientEntity.builder()
                .confirmableNotification(em.getReference(ConfirmableNotificationEntity.class, notificationId))
                .user(em.getReference(UserEntity.class, userId))
                .confirmToken(UUID.randomUUID().toString())
                .isConfirmed(false)
                .excludedAt(excluded ? LocalDateTime.now() : null)
                .build());
    }

    private Long insertUser(String prefix) {
        String email = prefix + "-" + SEQ.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 8)
                + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, '受信', 'テスト', '受信テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertOrganization(String name) {
        String unique = name + " " + UUID.randomUUID();
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('rcv-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())")
                .setParameter("name", unique)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", unique)
                .getSingleResult()).longValue();
    }

    private Long insertTeam(String name) {
        String unique = name + " " + UUID.randomUUID();
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('rcv-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())")
                .setParameter("name", unique)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", unique)
                .getSingleResult()).longValue();
    }
}
