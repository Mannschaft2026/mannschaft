package com.mannschaft.app.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileLinkEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileLinkRepository;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.event.MembershipsBulkEndedEvent;
import com.mannschaft.app.membership.event.MembershipsBulkEndedEventAdapter;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.notification.service.NotificationBulkFanoutService;
import com.mannschaft.app.role.entity.InviteTokenEntity;
import com.mannschaft.app.role.repository.InviteTokenRepository;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.membership.repository.MembershipRepository;
import org.mockito.AdditionalAnswers;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.mannschaft.app.signage.entity.SignageAccessTokenEntity;
import com.mannschaft.app.signage.entity.SignageScreenEntity;
import com.mannschaft.app.signage.repository.SignageAccessTokenRepository;
import com.mannschaft.app.signage.repository.SignageScreenRepository;
import com.mannschaft.app.signage.service.SignageAccessTokenService;
import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.entity.SupporterApplicationEntity;
import com.mannschaft.app.supporter.repository.SupporterApplicationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.team.service.TeamVisibilityTransitionFacade;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261124-0159 PR-T: 非公開化フロー（事前問い合わせ・PATCH 確認必須・後始末・通知）の結合テスト（実 MySQL・MockMvc）。
 *
 * <p>F01.2 02「GET /teams/{slug}/visibility-change-preview」「PATCH /teams/{slug}」・03「非公開化フロー」。
 * 公開チーム（SUPPORTERS_AND_ABOVE）に、在籍サポーター 3・GUEST 1・PENDING 申請 2・SUPPORTER 招待トークン 1・MEMBER 招待トークン 1・
 * 共有リンク 1・サイネージのトークン 2（期限あり・期限なし）を置き、別チームにも共有リンク・サイネージのトークンを 1 つずつ置く
 * （他チームの行が変わらないことの確認用）。後始末の非同期リスナー（一括退出のアダプタ・通知）が書く行があるため、
 * 各テストはコミットしたデータで動かし、終了時に作成した行だけを消す（テスト作成データの後始末）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-T 非公開化フロー（AC-0159-50〜59・61・103）")
class TeamVisibilityTransitionIT extends AbstractMySqlIntegrationTest {

    private static final String NOTIFICATION_TYPE = "TEAM_MEMBERS_ONLY_REMOVED";
    private static final String FAILURE_METRIC = "mannschaft.team.members_only_transition.notification.failures";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RoleRepository roleRepository;
    @Autowired private InviteTokenRepository inviteTokenRepository;
    @Autowired private SupporterApplicationRepository applicationRepository;
    @Autowired private SharedFolderRepository folderRepository;
    @Autowired private SharedFileRepository fileRepository;
    @Autowired private SharedFileLinkRepository linkRepository;
    @Autowired private SignageScreenRepository screenRepository;
    @Autowired private SignageAccessTokenRepository signageTokenRepository;
    @Autowired private TeamVisibilityTransitionFacade facade;
    @Autowired private MembershipsBulkEndedEventAdapter bulkEndedAdapter;
    @Autowired private RoleService roleService;
    @Autowired private ChatChannelRepository chatChannelRepository;
    @Autowired private ChatChannelMemberRepository chatChannelMemberRepository;
    @Autowired private com.mannschaft.app.notification.event.TeamMembersOnlyTransitionNotificationListener notificationListener;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    /** 在籍サポーター（フィクスチャの SUPPORTER ＋ 追加 2 人）。 */
    private final List<Long> supporters = new ArrayList<>();
    /** フィクスチャ以外に作った利用者（申請者・追加サポーター）。 */
    private final List<Long> extraUsers = new ArrayList<>();
    private final List<Long> applications = new ArrayList<>();
    private Long supporterTokenId;
    private Long memberTokenId;
    private Long teamLinkId;
    private Long otherTeamLinkId;
    private final List<Long> teamSignageTokenIds = new ArrayList<>();
    private Long otherTeamSignageTokenId;
    private final List<Long> chatChannels = new ArrayList<>();

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
        tx.executeWithoutResult(t -> {
            ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE");
            supporters.add(fixture.user(Actor.SUPPORTER));
            for (int i = 0; i < 2; i++) {
                Long id = newUser();
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, fixture.teamId, RoleKind.SUPPORTER);
                supporters.add(id);
            }
            for (int i = 0; i < 2; i++) {
                Long applicant = newUser();
                applications.add(applicationRepository.saveAndFlush(SupporterApplicationEntity.builder()
                        .scopeType("TEAM").scopeId(fixture.teamId).userId(applicant)
                        .status(SupporterApplicationStatus.PENDING).build()).getId());
            }
            em.flush();
        });
        supporterTokenId = inviteToken("SUPPORTER");
        memberTokenId = inviteToken("MEMBER");
        teamLinkId = sharedLink(fixture.teamId);
        otherTeamLinkId = sharedLink(fixture.otherTeamId);
        Long screen = signageScreen(fixture.teamId);
        teamSignageTokenIds.add(signageToken(screen, LocalDateTime.now().plusDays(7)));
        teamSignageTokenIds.add(signageToken(screen, null));
        otherTeamSignageTokenId = signageToken(signageScreen(fixture.otherTeamId), null);
    }

    @AfterEach
    void tearDown() {
        try {
            awaitEventPoolIdle();
        } finally {
            List<Long> teams = List.of(fixture.teamId, fixture.otherTeamId);
            List<Long> users = new ArrayList<>(fixture.users.values());
            users.addAll(extraUsers);
            tx.executeWithoutResult(t -> {
                for (Long channel : chatChannels) {
                    jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", channel);
                    jdbc.update("DELETE FROM chat_channels WHERE id = ?", channel);
                }
                for (Long teamId : teams) {
                    jdbc.update("DELETE FROM shared_file_links WHERE file_id IN (SELECT f.id FROM shared_files f "
                            + "JOIN shared_folders d ON d.id = f.folder_id WHERE d.team_id = ?)", teamId);
                    jdbc.update("DELETE FROM shared_files WHERE folder_id IN (SELECT id FROM shared_folders "
                            + "WHERE team_id = ?)", teamId);
                    jdbc.update("DELETE FROM shared_folders WHERE team_id = ?", teamId);
                    jdbc.update("DELETE FROM signage_access_tokens WHERE screen_id IN (SELECT id FROM signage_screens "
                            + "WHERE scope_type = 'TEAM' AND scope_id = ?)", teamId);
                    jdbc.update("DELETE FROM signage_screens WHERE scope_type = 'TEAM' AND scope_id = ?", teamId);
                    jdbc.update("DELETE FROM invite_tokens WHERE team_id = ?", teamId);
                    jdbc.update("DELETE FROM supporter_applications WHERE scope_type = 'TEAM' AND scope_id = ?", teamId);
                    jdbc.update("DELETE FROM role_permission_cache_generations WHERE scope_type = 'TEAM' AND scope_id = ?",
                            teamId);
                }
                for (Long userId : users) {
                    jdbc.update("DELETE FROM notifications WHERE user_id = ?", userId);
                }
                for (Long userId : extraUsers) {
                    jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
                    jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
                    jdbc.update("DELETE FROM users WHERE id = ?", userId);
                }
                fixture.delete(em);
            });
        }
    }

    // ───────── AC-0159-50 / 51 事前問い合わせ ─────────

    @Test
    @DisplayName("AC-0159-50: 公開チームの ADMIN の事前問い合わせは 200・各人数が一致し requiresConfirmation=true・副作用なし")
    void 事前問い合わせは人数を返し副作用がない() throws Exception {
        Map<String, Object> before = snapshot();

        Resp resp = perform(get("/api/v1/teams/{slug}/visibility-change-preview", fixture.teamSlug)
                .param("visibility", "MEMBERS_AND_ABOVE"), Actor.ADMIN);

        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        JsonNode data = resp.data();
        assertThat(data.path("currentVisibility").asText()).isEqualTo("SUPPORTERS_AND_ABOVE");
        assertThat(data.path("targetVisibility").asText()).isEqualTo("MEMBERS_AND_ABOVE");
        assertThat(data.path("requiresConfirmation").asBoolean()).isTrue();
        assertThat(data.path("supportersToRemove").asInt()).isEqualTo(3);
        assertThat(data.path("guestsToRemove").asInt()).isEqualTo(1);
        assertThat(data.path("pendingApplicationsToReject").asInt()).isEqualTo(2);
        assertThat(data.path("supporterInviteTokensToRevoke").asInt()).as("MEMBER トークンは数えない").isEqualTo(1);
        assertThat(data.path("version").asLong()).isEqualTo(teamVersion(fixture.teamId));
        assertThat(snapshot()).as("呼ぶ前後で DB は不変").isEqualTo(before);
    }

    @Test
    @DisplayName("AC-0159-50: サポーター 0 人でも requiresConfirmation=true・各 0。既に非公開・公開側の指定は false・各 0")
    void 確認の要否は遷移で決まる() throws Exception {
        Long otherAdmin = fixture.user(Actor.OTHER_TEAM_MEMBER);
        String otherSlug = jdbc.queryForObject("SELECT slug FROM teams WHERE id = ?", String.class, fixture.otherTeamId);
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.otherTeamId, "PUBLIC"));

        JsonNode none = performAs(get("/api/v1/teams/{slug}/visibility-change-preview", otherSlug)
                .param("visibility", "MEMBERS_AND_ABOVE"), otherAdmin).data();
        assertThat(none.path("requiresConfirmation").asBoolean()).isTrue();
        assertCounts(none, 0, 0, 0, 0);

        JsonNode publicSide = perform(get("/api/v1/teams/{slug}/visibility-change-preview", fixture.teamSlug)
                .param("visibility", "PUBLIC"), Actor.ADMIN).data();
        assertThat(publicSide.path("requiresConfirmation").asBoolean()).isFalse();
        assertCounts(publicSide, 0, 0, 0, 0);

        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "MEMBERS_AND_ABOVE"));
        JsonNode already = perform(get("/api/v1/teams/{slug}/visibility-change-preview", fixture.teamSlug)
                .param("visibility", "MEMBERS_AND_ABOVE"), Actor.ADMIN).data();
        assertThat(already.path("requiresConfirmation").asBoolean()).isFalse();
        assertCounts(already, 0, 0, 0, 0);
    }

    @Test
    @DisplayName("AC-0159-51: 事前問い合わせの認可はPATCHと同一（MEMBER・サポーター・部外者・他チームの ADMIN）。不在 slug は 404 TEAM_001・不正な visibility は 400 COMMON_001")
    void 事前問い合わせの認可はPATCHと同一() throws Exception {
        for (Actor actor : List.of(Actor.MEMBER, Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER)) {
            Resp preview = perform(get("/api/v1/teams/{slug}/visibility-change-preview", fixture.teamSlug)
                    .param("visibility", "MEMBERS_AND_ABOVE"), actor);
            Resp patchResp = perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true,
                    teamVersion(fixture.teamId))), actor);
            assertThat(preview.status()).as("actor=%s", actor).isEqualTo(403).isEqualTo(patchResp.status());
            assertThat(preview.code()).as("actor=%s", actor).isEqualTo(patchResp.code());
            assertThat(preview.message()).as("actor=%s", actor).isEqualTo(patchResp.message());
        }
        assertThat(currentVisibility()).as("拒否された PATCH は何も変えない").isEqualTo("SUPPORTERS_AND_ABOVE");

        Resp missing = perform(get("/api/v1/teams/{slug}/visibility-change-preview", "no-such-team-" + UUID.randomUUID())
                .param("visibility", "MEMBERS_AND_ABOVE"), Actor.ADMIN);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.code()).isEqualTo("TEAM_001");

        Resp invalid = perform(get("/api/v1/teams/{slug}/visibility-change-preview", fixture.teamSlug)
                .param("visibility", "SECRET"), Actor.ADMIN);
        assertThat(invalid.status()).isEqualTo(400);
        assertThat(invalid.code()).isEqualTo("COMMON_001");
    }

    // ───────── AC-0159-52 / 53 / 54 PATCH ─────────

    @Test
    @DisplayName("AC-0159-52: 確認無し・false で公開→非公開の PATCH は 409 TEAM_074・公開範囲・在籍・申請・トークン・他の更新項目すべて不変")
    void 確認なしの非公開化は409で何も変えない() throws Exception {
        Map<String, Object> before = snapshot();
        long version = teamVersion(fixture.teamId);

        for (Boolean confirm : new Boolean[]{null, Boolean.FALSE}) {
            Map<String, Object> body = body("MEMBERS_AND_ABOVE", confirm, version);
            body.put("name", "名前も変える" + confirm);
            Resp resp = perform(patchJson(fixture.teamSlug, body), Actor.ADMIN);
            assertThat(resp.status()).as("confirm=%s %s", confirm, resp).isEqualTo(409);
            assertThat(resp.code()).isEqualTo("TEAM_074");
        }
        assertThat(snapshot()).isEqualTo(before);
        assertThat(teamVersion(fixture.teamId)).isEqualTo(version);
    }

    @Test
    @DisplayName("AC-0159-53: confirmSupporterRemoval=true なら 200・後始末（退出・削除・却下・失効・無効化）と visibilityTransition の実数")
    void 確認ありの非公開化は後始末を行う() throws Exception {
        boolean supporterEnabledBefore = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT supporter_enabled FROM teams WHERE id = ?", Boolean.class, fixture.teamId));
        Map<String, Object> membersBefore = activeMemberRows();

        Resp resp = perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true, teamVersion(fixture.teamId))),
                Actor.ADMIN);

        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        JsonNode transition = resp.data().path("visibilityTransition");
        assertThat(transition.path("removedSupporters").asInt()).isEqualTo(3);
        assertThat(transition.path("removedGuests").asInt()).isEqualTo(1);
        assertThat(transition.path("rejectedApplications").asInt()).isEqualTo(2);
        assertThat(transition.path("revokedSupporterInviteTokens").asInt()).isEqualTo(1);
        assertThat(resp.data().path("visibility").path("visibility").asText()).isEqualTo("MEMBERS_AND_ABOVE");

        assertThat(currentVisibility()).isEqualTo("MEMBERS_AND_ABOVE");
        for (Long supporter : supporters) {
            Map<String, Object> row = jdbc.queryForMap("SELECT left_at, leave_reason FROM memberships WHERE user_id = ? "
                    + "AND scope_type = 'TEAM' AND scope_id = ? AND role_kind = 'SUPPORTER'", supporter, fixture.teamId);
            assertThat(row.get("left_at")).as("supporter=%s", supporter).isNotNull();
            assertThat(row.get("leave_reason")).isEqualTo("REMOVED");
        }
        assertThat(guestRows()).as("ゲスト行は削除").isZero();
        for (Long application : applications) {
            assertThat(applicationStatus(application)).isEqualTo("REJECTED");
        }
        assertThat(tokenRevokedAt(supporterTokenId)).as("SUPPORTER トークンは失効").isNotNull();
        assertThat(tokenRevokedAt(memberTokenId)).as("MEMBER トークンは不変").isNull();
        assertThat(activeMemberRows()).as("MEMBER / ADMIN の在籍は不変").isEqualTo(membersBefore);
        assertThat(linkActive(teamLinkId)).as("このチームの共有リンクは無効").isFalse();
        assertThat(linkActive(otherTeamLinkId)).as("他チームのリンクは不変").isTrue();
        for (Long token : teamSignageTokenIds) {
            assertThat(signageTokenActive(token)).as("サイネージのトークン（期限なしを含む）は無効 id=%s", token).isFalse();
        }
        assertThat(signageTokenActive(otherTeamSignageTokenId)).as("他チームのサイネージは不変").isTrue();
        assertThat(Boolean.TRUE.equals(jdbc.queryForObject("SELECT supporter_enabled FROM teams WHERE id = ?",
                Boolean.class, fixture.teamId))).as("supporterEnabled は不変").isEqualTo(supporterEnabledBefore);
    }

    @Test
    @DisplayName("AC-0159-54: コミット後、外したサポーター・ゲストの各人に通知が 1 通ずつ届き、ほかの人には届かない（受信者本人のスコープ）")
    void 外した人だけに1通ずつ通知が届く() throws Exception {
        Resp resp = perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true, teamVersion(fixture.teamId))),
                Actor.ADMIN);
        assertThat(resp.status()).isEqualTo(200);

        List<Long> removed = new ArrayList<>(supporters);
        removed.add(fixture.user(Actor.GUEST));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            for (Long userId : removed) {
                assertThat(removalNotifications(userId)).as("user=%s", userId).isEqualTo(1);
            }
        });
        awaitEventPoolIdle();
        for (Actor other : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER)) {
            assertThat(removalNotifications(fixture.user(other))).as("actor=%s には届かない", other).isZero();
        }
        Map<String, Object> row = jdbc.queryForMap("SELECT scope_type, scope_id, action_url FROM notifications "
                + "WHERE user_id = ? AND notification_type = ?", supporters.get(0), NOTIFICATION_TYPE);
        assertThat(row.get("scope_type")).as("チームではなく受信者本人のスコープ").isEqualTo("PERSONAL");
        assertThat(row.get("action_url")).isEqualTo("/teams/" + fixture.teamSlug);
    }

    // ───────── AC-0159-55 / 103 途中失敗 ─────────

    @Test
    @DisplayName("AC-0159-55: 後始末の途中で例外を起こすと全体がロールバック（公開範囲も元のまま）・通知は 0 通")
    void 後始末の途中で失敗すると全体がロールバックする() throws Exception {
        Map<String, Object> before = snapshot();
        Object target = AopTestUtils.getUltimateTargetObject(facade);
        Object original = ReflectionTestUtils.getField(target, "signageAccessTokenService");
        SignageAccessTokenService failing = Mockito.mock(SignageAccessTokenService.class);
        Mockito.when(failing.deactivateTokensForTeam(any())).thenThrow(new IllegalStateException("後始末の途中で失敗（試練）"));
        Resp resp;
        try {
            ReflectionTestUtils.setField(target, "signageAccessTokenService", failing);
            resp = perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true, teamVersion(fixture.teamId))),
                    Actor.ADMIN);
        } finally {
            ReflectionTestUtils.setField(target, "signageAccessTokenService", original);
        }

        assertThat(resp.status()).as("%s", resp).isEqualTo(500);
        assertThat(snapshot()).as("公開範囲・在籍・ゲスト・申請・トークン・リンクすべて元のまま").isEqualTo(before);
        awaitEventPoolIdle();
        for (Long userId : fixture.users.values()) {
            assertThat(removalNotifications(userId)).isZero();
        }
        for (Long userId : extraUsers) {
            assertThat(removalNotifications(userId)).isZero();
        }
    }

    @Test
    @DisplayName("AC-0159-103: 通知リスナーで例外を注入しても PATCH は 200・後始末はコミット済み・外された人の閲覧拒否は維持・失敗はメトリクスで観測できる")
    void 通知の失敗は後始末を巻き戻さない() throws Exception {
        Object target = AopTestUtils.getUltimateTargetObject(notificationListener);
        Object original = ReflectionTestUtils.getField(target, "notificationBulkFanoutService");
        NotificationBulkFanoutService failing = Mockito.mock(NotificationBulkFanoutService.class);
        Mockito.doThrow(new IllegalStateException("通知の作成に失敗（試練）")).when(failing)
                .insertAndDispatchChunk(Mockito.<List<NotificationBulkFanoutService.RecipientMessage>>any(),
                        any(), any(), any(), any(), any(), any(), any(), any(), any());
        double failuresBefore = failureCount();
        Resp resp;
        try {
            ReflectionTestUtils.setField(target, "notificationBulkFanoutService", failing);
            resp = perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true, teamVersion(fixture.teamId))),
                    Actor.ADMIN);
            await().atMost(Duration.ofSeconds(20)).until(() -> failureCount() >= failuresBefore + 4);
            awaitEventPoolIdle();
        } finally {
            ReflectionTestUtils.setField(target, "notificationBulkFanoutService", original);
        }

        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        assertThat(failureCount() - failuresBefore).as("外した 4 人ぶんの失敗が観測できる").isEqualTo(4.0);
        assertThat(currentVisibility()).isEqualTo("MEMBERS_AND_ABOVE");
        assertThat(activeSupporters()).isZero();
        assertThat(guestRows()).isZero();
        assertThat(applicationStatus(applications.get(0))).isEqualTo("REJECTED");
        assertThat(tokenRevokedAt(supporterTokenId)).isNotNull();
        assertThat(linkActive(teamLinkId)).isFalse();
        Resp afterward = perform(get("/api/v1/teams/{slug}", fixture.teamSlug), Actor.SUPPORTER);
        assertThat(afterward.status()).as("外されたサポーターのチーム閲覧は拒否のまま").isEqualTo(403);
    }

    // ───────── AC-0159-56〜59 ─────────

    @Test
    @DisplayName("AC-0159-56: 同じ version で 2 回送ると 2 回目は 409・通知は 1 人 1 通のまま")
    void 同じversionの二重送信は409() throws Exception {
        Map<String, Object> body = body("MEMBERS_AND_ABOVE", true, teamVersion(fixture.teamId));

        Resp first = perform(patchJson(fixture.teamSlug, body), Actor.ADMIN);
        Resp second = perform(patchJson(fixture.teamSlug, body), Actor.ADMIN);

        assertThat(first.status()).isEqualTo(200);
        assertThat(second.status()).as("%s", second).isEqualTo(409);
        assertThat(second.code()).as("既存の楽観ロック競合").isEqualTo("COMMON_003");
        await().atMost(Duration.ofSeconds(20)).until(() -> removalNotifications(supporters.get(0)) >= 1);
        awaitEventPoolIdle();
        for (Long supporter : supporters) {
            assertThat(removalNotifications(supporter)).as("supporter=%s", supporter).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("AC-0159-57: 非公開チームの名前だけを更新しても確認不要・後始末なし")
    void 非公開チームの名前だけの更新は後始末しない() throws Exception {
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "MEMBERS_AND_ABOVE"));
        Map<String, Object> before = snapshotWithoutTeam();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "名前だけ変える");
        body.put("version", teamVersion(fixture.teamId));

        Resp resp = perform(patchJson(fixture.teamSlug, body), Actor.ADMIN);

        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        assertThat(resp.data().path("visibilityTransition").isNull()
                || resp.data().path("visibilityTransition").isMissingNode()).as("遷移しない PATCH は null").isTrue();
        assertThat(resp.data().path("basicInfo").path("name").asText()).isEqualTo("名前だけ変える");
        assertThat(snapshotWithoutTeam()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-0159-58: 非公開→公開に戻しても確認不要・外した人・却下した申請・無効化したトークンは戻らない")
    void 公開へ戻しても後始末は戻らない() throws Exception {
        Resp transition = perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true,
                teamVersion(fixture.teamId))), Actor.ADMIN);
        assertThat(transition.status()).isEqualTo(200);
        long returnedVersion = transition.data().path("metadata").path("version").asLong();
        assertThat(returnedVersion).as("応答の版は確定した更新後の版").isEqualTo(teamVersion(fixture.teamId));

        // 直前の成功応答の版で続けて公開範囲を変えても 409 にならない
        Resp back = perform(patchJson(fixture.teamSlug, body("SUPPORTERS_AND_ABOVE", null, returnedVersion)),
                Actor.ADMIN);

        assertThat(back.status()).as("%s", back).isEqualTo(200);
        assertThat(currentVisibility()).isEqualTo("SUPPORTERS_AND_ABOVE");
        assertThat(activeSupporters()).isZero();
        assertThat(guestRows()).isZero();
        assertThat(applicationStatus(applications.get(1))).isEqualTo("REJECTED");
        assertThat(tokenRevokedAt(supporterTokenId)).isNotNull();
        assertThat(linkActive(teamLinkId)).isFalse();
    }

    @Test
    @DisplayName("AC-0159-59: 事前問い合わせの後にサポーターが 1 人増えてから了承しても、その人も外れ removedSupporters は増えた後の実数")
    void 事前問い合わせ後に増えたサポーターも外れる() throws Exception {
        JsonNode preview = perform(get("/api/v1/teams/{slug}/visibility-change-preview", fixture.teamSlug)
                .param("visibility", "MEMBERS_AND_ABOVE"), Actor.ADMIN).data();
        assertThat(preview.path("supportersToRemove").asInt()).isEqualTo(3);
        Long late = tx.execute(t -> {
            Long id = newUser();
            MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, fixture.teamId, RoleKind.SUPPORTER);
            return id;
        });

        Resp resp = perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true, preview.path("version").asLong())),
                Actor.ADMIN);

        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        assertThat(resp.data().path("visibilityTransition").path("removedSupporters").asInt()).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ? AND left_at IS NULL", Long.class, late, fixture.teamId)).isZero();
    }

    // ───────── 一括退出の後始末（アダプタ） ─────────

    @Test
    @DisplayName("AC-0159-53: 実際の後始末を止めた状態で、退出直後に旧在籍由来のチャンネル参加と在籍数が確定し、再加入・再招待の後に後始末を流しても再加入後の参加行は残り認可キャッシュ世代も進めない")
    void 一括退出の後始末は再加入と取り違えない() throws Exception {
        Long rejoined = supporters.get(0);
        Long gone = supporters.get(1);
        Long channel = tx.execute(t -> chatChannelRepository.saveAndFlush(ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PRIVATE).teamId(fixture.teamId).name("非公開化試練の招待制チャンネル")
                .isPrivate(true).createdBy(fixture.user(Actor.ADMIN)).build()).getId());
        chatChannels.add(channel);
        for (Long userId : List.of(rejoined, gone)) {
            tx.executeWithoutResult(t -> chatChannelMemberRepository.saveAndFlush(ChatChannelMemberEntity.builder()
                    .channelId(channel).userId(userId).build()));
        }
        jdbc.update("UPDATE teams SET member_count = 10 WHERE id = ?", fixture.teamId);

        // 実際の一括退出のアダプタを、区切りの最初の問い合わせ（再加入の判定）の手前で止める
        MembershipsBulkEndedEventAdapter target = AopTestUtils.getUltimateTargetObject(bulkEndedAdapter);
        Object realRepository = ReflectionTestUtils.getField(target, "membershipRepository");
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MembershipRepository paused = Mockito.mock(MembershipRepository.class,
                AdditionalAnswers.delegatesTo(realRepository));
        Mockito.doAnswer(inv -> {
            reached.countDown();
            assertThat(release.await(60, TimeUnit.SECONDS)).as("試練がアダプタを解放する").isTrue();
            return ((MembershipRepository) realRepository).lockActiveUserIdsInScope(
                    inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
        }).when(paused).lockActiveUserIdsInScope(any(), any(), any());
        List<String> sqls = new ArrayList<>();
        try {
            ReflectionTestUtils.setField(target, "membershipRepository", paused);

            assertThat(perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true,
                    teamVersion(fixture.teamId))), Actor.ADMIN).status()).isEqualTo(200);
            assertThat(reached.await(30, TimeUnit.SECONDS)).as("アダプタが止まった位置に着いた").isTrue();

            // 後始末が走る前の DB: 旧在籍由来の参加行は消え、在籍数は在籍実勢（ADMIN・DEPUTY_ADMIN・MEMBER の 3 人）
            assertThat(chatMemberships(channel)).as("旧在籍由来の招待制チャンネル参加は退出と同時に消える").isEmpty();
            assertThat(memberCount()).as("在籍数は退出と同じトランザクションで再集計される").isEqualTo(3);

            // 後始末より前に 1 人が再加入し、招待制チャンネルへ再招待された状態を作る
            tx.executeWithoutResult(t -> {
                ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE");
                // 退出させた在籍は setUp と同じ秒に作られていることがある。再加入の行と同じ (user, scope, joined_at) に
                // ならないよう、加入・退出の時刻を過去へずらす（本番の一意索引 uq_memberships_history。CMP-261226-2306）。
                jdbc.update("UPDATE memberships SET joined_at = joined_at - INTERVAL 1 MINUTE, "
                        + "left_at = left_at - INTERVAL 1 MINUTE WHERE user_id = ? AND scope_type = 'TEAM' "
                        + "AND scope_id = ? AND left_at IS NOT NULL", rejoined, fixture.teamId);
                MembershipTestHelper.insertMembership(em, rejoined, ScopeType.TEAM, fixture.teamId, RoleKind.SUPPORTER);
            });
            tx.executeWithoutResult(t -> chatChannelMemberRepository.saveAndFlush(ChatChannelMemberEntity.builder()
                    .channelId(channel).userId(rejoined).build()));
            jdbc.update("UPDATE teams SET member_count = 4 WHERE id = ?", fixture.teamId);
        } finally {
            release.countDown();
            try {
                awaitEventPoolIdle();
            } finally {
                ReflectionTestUtils.setField(target, "membershipRepository", realRepository);
            }
        }

        assertThat(chatMemberships(channel)).as("再加入後に付いた参加行は遅れた後始末で消えない").containsExactly(rejoined);
        assertThat(memberCount()).as("遅れた後始末は在籍数を変えない（発行元で確定済み）").isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ? AND left_at IS NULL", Long.class, rejoined, fixture.teamId))
                .as("再加入後の在籍はそのまま").isEqualTo(1);

        // 認可キャッシュ世代: 後始末を同期で流しても世代の SQL は 0 本（発行元で 1 回だけ進めて確定済み）
        List<MembershipsBulkEndedEvent.EndedMembership> ended = new ArrayList<>();
        ended.add(new MembershipsBulkEndedEvent.EndedMembership(gone, jdbc.queryForObject(
                "SELECT id FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ? "
                        + "AND left_at IS NOT NULL", Long.class, gone, fixture.teamId)));
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            target.onMembershipsBulkEnded(new MembershipsBulkEndedEvent("TEAM", fixture.teamId, ended,
                    MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION));
            sqls.addAll(capture.capturedSqls());
        }
        assertThat(sqls.stream().filter(sql -> sql.toLowerCase(java.util.Locale.ROOT)
                .contains("role_permission_cache_generations")).count())
                .as("認可キャッシュ世代は後始末では 0 本").isZero();
    }

    @Test
    @DisplayName("PR-ALIC-BE: 非公開化の直後は在籍の無い元管理者（ロールだけ）を数えず、再公開で数え直し、どちらでも詳細・メンバー一覧・teams.member_count の人数がそろう")
    void 非公開化の直後に人数がそろう() throws Exception {
        Long roleOnlyAdmin = tx.execute(t -> {
            Long id = newUser();
            MembershipTestHelper.insertUserRole(em, id, "ADMIN", fixture.teamId, null);
            return id;
        });

        assertThat(perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true,
                teamVersion(fixture.teamId))), Actor.ADMIN).status()).isEqualTo(200);
        int stored = memberCount();
        awaitEventPoolIdle();

        Resp members = perform(get("/api/v1/teams/{slug}/members?size=100", fixture.teamSlug), Actor.ADMIN);
        assertThat(members.status()).isEqualTo(200);
        List<Long> ids = new ArrayList<>();
        members.data().forEach(m -> ids.add(m.path("userId").asLong()));
        assertThat(ids).as("元管理者は一覧に出ない").doesNotContain(roleOnlyAdmin);
        Resp detail = perform(get("/api/v1/teams/{slug}", fixture.teamSlug), Actor.ADMIN);
        int detailCount = detail.data().path("metadata").path("memberCount").asInt(-1);

        assertThat(stored).as("非公開化と同じトランザクションで確定した member_count は一覧の人数と同じ").isEqualTo(ids.size());
        assertThat(detailCount).as("詳細の人数は一覧と同じ").isEqualTo(ids.size());
        assertThat(memberCount()).as("後始末の後も member_count は一覧と同じ").isEqualTo(ids.size());

        // 再公開（往復）: 非公開の間に除いた元管理者を公開側の数え方へ戻す（member_count が少ないまま残らない）
        assertThat(perform(patchJson(fixture.teamSlug, body("SUPPORTERS_AND_ABOVE", null,
                teamVersion(fixture.teamId))), Actor.ADMIN).status()).isEqualTo(200);
        int reopenedStored = memberCount();
        awaitEventPoolIdle();
        Resp reopenedMembers = perform(get("/api/v1/teams/{slug}/members?size=100", fixture.teamSlug), Actor.ADMIN);
        List<Long> reopenedIds = new ArrayList<>();
        reopenedMembers.data().forEach(m -> reopenedIds.add(m.path("userId").asLong()));
        assertThat(reopenedIds).as("公開側では元管理者も一覧に出る").contains(roleOnlyAdmin);
        int reopenedDetail = perform(get("/api/v1/teams/{slug}", fixture.teamSlug), Actor.ADMIN)
                .data().path("metadata").path("memberCount").asInt(-1);
        assertThat(reopenedStored).as("再公開と同じトランザクションで確定した member_count は一覧の人数と同じ")
                .isEqualTo(reopenedIds.size());
        assertThat(reopenedDetail).as("再公開後の詳細の人数は一覧と同じ").isEqualTo(reopenedIds.size());
        assertThat(memberCount()).as("再公開の後始末の後も member_count は一覧と同じ").isEqualTo(reopenedIds.size());
    }

    @Test
    @DisplayName("AC-0159-53 / PR-RC: ロール変更 API で GUEST にした利用者は変更の直後から在籍が無く、非公開化で GUEST の割当も外れ非公開チームを閲覧できない")
    void ロール変更で作ったゲストも在籍ごと外れる() throws Exception {
        // ロール変更 API は既存のロール割当を要するので、DEPUTY_ADMIN の割当と在籍を持つ利用者を用意して GUEST へ変える
        Long changed = tx.execute(t -> {
            Long id = newUser();
            MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", fixture.teamId, null);
            MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, fixture.teamId, RoleKind.MEMBER);
            return id;
        });
        Long guestRoleId = roleRepository.findByName("GUEST").orElseThrow().getId();
        roleService.changeRole(fixture.teamId, "TEAM", changed, new RoleChangeRequest(guestRoleId),
                fixture.user(Actor.ADMIN));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ? AND left_at IS NULL", Long.class, changed, fixture.teamId))
                .as("GUEST への変更の直後から在籍は無い（GUEST は在籍を持たない。PR-RC）").isZero();

        Resp resp = perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true, teamVersion(fixture.teamId))),
                Actor.ADMIN);

        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        assertThat(resp.data().path("visibilityTransition").path("removedGuests").asInt())
                .as("フィクスチャの GUEST とロール変更で作ったゲスト").isEqualTo(2);
        assertThat(guestRows()).isZero();
        Resp asChanged = performAs(get("/api/v1/teams/{slug}", fixture.teamSlug), changed);
        Resp asOutsider = perform(get("/api/v1/teams/{slug}", fixture.teamSlug), Actor.OUTSIDER);
        assertThat(asChanged.status()).as("非公開チームを閲覧できない（部外者と同一）").isEqualTo(asOutsider.status())
                .isEqualTo(403);
        assertThat(asChanged.code()).isEqualTo(asOutsider.code());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ? AND left_at IS NULL", Long.class, fixture.user(Actor.DEPUTY_ADMIN), fixture.teamId))
                .as("正式メンバー（DEPUTY_ADMIN）の在籍は外さない").isEqualTo(1);
    }

    @Test
    @DisplayName("AC-0159-53（回帰）: PR-RC より前のロール変更が残した在籍付きの GUEST（GUEST の割当＋MEMBER の在籍）も、非公開化で在籍ごと外れ閲覧できない")
    void 在籍付きの旧GUESTも非公開化で在籍ごと外れる() throws Exception {
        // 旧状態（GUEST への変更で MEMBER の在籍が残っていた）をフィクスチャで直接作る
        Long legacyGuest = tx.execute(t -> {
            Long id = newUser();
            MembershipTestHelper.insertUserRole(em, id, "GUEST", fixture.teamId, null);
            MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, fixture.teamId, RoleKind.MEMBER);
            return id;
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ? AND left_at IS NULL", Long.class, legacyGuest, fixture.teamId))
                .as("前提: 在籍付きの旧 GUEST").isEqualTo(1);

        Resp resp = perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true, teamVersion(fixture.teamId))),
                Actor.ADMIN);

        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        assertThat(resp.data().path("visibilityTransition").path("removedGuests").asInt())
                .as("フィクスチャの GUEST と在籍付きの旧 GUEST").isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ? AND left_at IS NULL", Long.class, legacyGuest, fixture.teamId))
                .as("GUEST 由来の在籍も終わる").isZero();
        assertThat(guestRows()).isZero();
        Resp asLegacy = performAs(get("/api/v1/teams/{slug}", fixture.teamSlug), legacyGuest);
        Resp asOutsider = perform(get("/api/v1/teams/{slug}", fixture.teamSlug), Actor.OUTSIDER);
        assertThat(asLegacy.status()).as("非公開チームを閲覧できない（部外者と同一）").isEqualTo(asOutsider.status())
                .isEqualTo(403);
        assertThat(asLegacy.code()).isEqualTo(asOutsider.code());
    }

    private List<Long> chatMemberships(Long channelId) {
        return jdbc.queryForList("SELECT user_id FROM chat_channel_members WHERE channel_id = ? ORDER BY user_id",
                Long.class, channelId);
    }

    private int memberCount() {
        return jdbc.queryForObject("SELECT member_count FROM teams WHERE id = ?", Integer.class, fixture.teamId);
    }

    // ───────── AC-0159-61（BE） ─────────

    @Test
    @DisplayName("AC-0159-61: 外されたサポーターの「自分のチーム」一覧にそのチームが出ず、チームのサポーター数は 0（キャッシュ無効化）")
    void 外されたサポーターの一覧とサポーター数() throws Exception {
        JsonNode cached = perform(get("/api/v1/teams/{slug}", fixture.teamSlug), Actor.ADMIN).data();
        assertThat(cached.path("social").path("supporterCount").asLong()).isEqualTo(3);
        assertThat(myTeamIds(Actor.SUPPORTER)).contains(fixture.teamId);

        assertThat(perform(patchJson(fixture.teamSlug, body("MEMBERS_AND_ABOVE", true, teamVersion(fixture.teamId))),
                Actor.ADMIN).status()).isEqualTo(200);

        JsonNode after = perform(get("/api/v1/teams/{slug}", fixture.teamSlug), Actor.ADMIN).data();
        assertThat(after.path("social").path("supporterCount").asLong()).as("チーム詳細キャッシュが無効化される").isZero();
        assertThat(myTeamIds(Actor.SUPPORTER)).doesNotContain(fixture.teamId);
        assertThat(perform(get("/api/v1/teams/{slug}", fixture.teamSlug), Actor.SUPPORTER).status())
                .as("チーム画面の本体 API は部外者と同一の拒否").isEqualTo(perform(get("/api/v1/teams/{slug}", fixture.teamSlug),
                        Actor.OUTSIDER).status());
    }

    // ───────── ヘルパー ─────────

    private record Resp(int status, String code, String message, JsonNode json) {
        JsonNode data() {
            return json == null ? null : json.path("data");
        }
    }

    private Resp perform(MockHttpServletRequestBuilder builder, Actor actor) throws Exception {
        return performAs(builder, fixture.user(actor));
    }

    private Resp performAs(MockHttpServletRequestBuilder builder, Long userId) throws Exception {
        MvcResult result = mockMvc.perform(builder.with(user(String.valueOf(userId)))).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode json = body.isBlank() ? null : objectMapper.readTree(body);
        String code = json == null ? null : textOrNull(json.path("error").path("code"));
        String message = json == null ? null : textOrNull(json.path("error").path("message"));
        return new Resp(result.getResponse().getStatus(), code, message, json);
    }

    private static String textOrNull(JsonNode node) {
        return node.isMissingNode() || node.isNull() ? null : node.asText();
    }

    private MockHttpServletRequestBuilder patchJson(String slug, Map<String, Object> body) throws Exception {
        return patch("/api/v1/teams/{slug}", slug).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body));
    }

    private static Map<String, Object> body(String visibility, Boolean confirm, long version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("visibility", visibility);
        if (confirm != null) {
            body.put("confirmSupporterRemoval", confirm);
        }
        body.put("version", version);
        return body;
    }

    private static void assertCounts(JsonNode data, int supporters, int guests, int applications, int tokens) {
        assertThat(data.path("supportersToRemove").asInt()).isEqualTo(supporters);
        assertThat(data.path("guestsToRemove").asInt()).isEqualTo(guests);
        assertThat(data.path("pendingApplicationsToReject").asInt()).isEqualTo(applications);
        assertThat(data.path("supporterInviteTokensToRevoke").asInt()).isEqualTo(tokens);
    }

    private Long newUser() {
        Long id = 9_598_000_000L + ThreadLocalRandom.current().nextLong(0, 900_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        extraUsers.add(id);
        return id;
    }

    private Long inviteToken(String roleName) {
        Long roleId = roleRepository.findByName(roleName).orElseThrow().getId();
        return tx.execute(t -> inviteTokenRepository.saveAndFlush(InviteTokenEntity.builder()
                .tokenHash(new SecretTokenVault().hash(UUID.randomUUID().toString()))
                .roleId(roleId).teamId(fixture.teamId).usedCount(0).createdBy(fixture.user(Actor.ADMIN))
                .build()).getId());
    }

    private Long sharedLink(Long teamId) {
        return tx.execute(t -> {
            SharedFolderEntity folder = folderRepository.save(SharedFolderEntity.builder()
                    .scopeType(FileScopeType.TEAM).teamId(teamId).name("非公開化試練フォルダ").createdBy(1L).build());
            SharedFileEntity file = fileRepository.save(SharedFileEntity.builder()
                    .folderId(folder.getId()).name("試練.pdf").fileKey("team/" + teamId + "/" + UUID.randomUUID())
                    .fileSize(1024L).contentType("application/pdf").createdBy(1L).build());
            return linkRepository.saveAndFlush(SharedFileLinkEntity.builder()
                    .fileId(file.getId()).tokenHash(new SecretTokenVault().hash(UUID.randomUUID().toString()))
                    .createdBy(1L).build()).getId();
        });
    }

    private Long signageScreen(Long teamId) {
        return tx.execute(t -> screenRepository.saveAndFlush(SignageScreenEntity.builder()
                .scopeType("TEAM").scopeId(teamId).name("非公開化試練画面").createdBy(1L).build()).getId());
    }

    private Long signageToken(Long screenId, LocalDateTime expiredAt) {
        return tx.execute(t -> signageTokenRepository.saveAndFlush(SignageAccessTokenEntity.builder()
                .screenId(screenId).tokenHash(new SecretTokenVault().hash(UUID.randomUUID().toString()))
                .name("試練トークン").expiredAt(expiredAt).createdBy(1L).build()).getId());
    }

    private long teamVersion(Long teamId) {
        return jdbc.queryForObject("SELECT version FROM teams WHERE id = ?", Long.class, teamId);
    }

    private String currentVisibility() {
        return jdbc.queryForObject("SELECT visibility FROM teams WHERE id = ?", String.class, fixture.teamId);
    }

    private long activeSupporters() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ? "
                + "AND role_kind = 'SUPPORTER' AND left_at IS NULL", Long.class, fixture.teamId);
    }

    private long guestRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.team_id = ? AND r.name = 'GUEST'", Long.class, fixture.teamId);
    }

    private String applicationStatus(Long id) {
        return jdbc.queryForObject("SELECT status FROM supporter_applications WHERE id = ?", String.class, id);
    }

    private Object tokenRevokedAt(Long id) {
        return jdbc.queryForObject("SELECT revoked_at FROM invite_tokens WHERE id = ?", Object.class, id);
    }

    private boolean linkActive(Long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT is_active FROM shared_file_links WHERE id = ?",
                Boolean.class, id));
    }

    private boolean signageTokenActive(Long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT is_active FROM signage_access_tokens WHERE id = ?",
                Boolean.class, id));
    }

    private long removalNotifications(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ? AND notification_type = ?",
                Long.class, userId, NOTIFICATION_TYPE);
    }

    private Map<String, Object> activeMemberRows() {
        Map<String, Object> rows = new LinkedHashMap<>();
        rows.put("members", jdbc.queryForList("SELECT user_id, role_kind FROM memberships WHERE scope_type = 'TEAM' "
                + "AND scope_id = ? AND role_kind <> 'SUPPORTER' AND left_at IS NULL ORDER BY id", fixture.teamId));
        rows.put("adminRoles", jdbc.queryForList("SELECT ur.user_id, r.name FROM user_roles ur JOIN roles r "
                + "ON r.id = ur.role_id WHERE ur.team_id = ? AND r.name <> 'GUEST' ORDER BY ur.id", fixture.teamId));
        return rows;
    }

    /** 後始末の対象となる全行とチーム行（公開範囲・名前・version）の状態。 */
    private Map<String, Object> snapshot() {
        Map<String, Object> state = snapshotWithoutTeam();
        state.put("team", jdbc.queryForMap("SELECT visibility, name, version, supporter_enabled FROM teams WHERE id = ?",
                fixture.teamId));
        return state;
    }

    private Map<String, Object> snapshotWithoutTeam() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("memberships", jdbc.queryForList("SELECT user_id, role_kind, left_at, leave_reason FROM memberships "
                + "WHERE scope_type = 'TEAM' AND scope_id = ? ORDER BY id", fixture.teamId));
        state.put("userRoles", jdbc.queryForList("SELECT user_id, role_id FROM user_roles WHERE team_id = ? ORDER BY id",
                fixture.teamId));
        state.put("applications", jdbc.queryForList("SELECT id, status FROM supporter_applications "
                + "WHERE scope_type = 'TEAM' AND scope_id = ? ORDER BY id", fixture.teamId));
        state.put("inviteTokens", jdbc.queryForList("SELECT id, revoked_at FROM invite_tokens WHERE team_id = ? ORDER BY id",
                fixture.teamId));
        state.put("links", List.of(linkActive(teamLinkId), linkActive(otherTeamLinkId)));
        List<Boolean> signage = new ArrayList<>();
        teamSignageTokenIds.forEach(id -> signage.add(signageTokenActive(id)));
        signage.add(signageTokenActive(otherTeamSignageTokenId));
        state.put("signage", signage);
        return state;
    }

    private List<Long> myTeamIds(Actor actor) throws Exception {
        JsonNode json = perform(get("/api/v1/me/teams"), actor).json();
        List<Long> ids = new ArrayList<>();
        json.path("data").forEach(team -> ids.add(team.path("numericId").isMissingNode()
                ? team.path("id").asLong() : team.path("numericId").asLong()));
        return ids;
    }

    private double failureCount() {
        Counter counter = meterRegistry.find(FAILURE_METRIC).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private void awaitEventPoolIdle() {
        await().atMost(Duration.ofSeconds(30)).until(() -> eventPool.getThreadPoolExecutor().getQueue().isEmpty()
                && eventPool.getActiveCount() == 0);
    }
}
