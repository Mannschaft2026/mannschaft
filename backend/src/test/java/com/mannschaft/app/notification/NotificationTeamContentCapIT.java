package com.mannschaft.app.notification;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.notification.dto.NotificationInboxItemView;
import com.mannschaft.app.notification.dto.NotificationInboxRowView;
import com.mannschaft.app.notification.dto.NotificationResponse;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.notification.service.NotificationInboxQueryService;
import com.mannschaft.app.notification.service.NotificationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261124-0159 PR-N: 通知の読み出し時の親チーム上限（F00 §20.3.1・AC-0159-35・36・39）。
 *
 * <p>非公開チーム（{@link ScopeContentFixture}）から送られた通知・公開チームから送られた通知・非公開化で外したことを
 * 知らせる通知（受信者本人 {@code PERSONAL}）を、閲覧者区分ごとに本人宛てに置き、通知一覧・未読件数・個別操作・
 * 個人ダッシュボードのお知らせ欄・統合インボックス・確認状態の再取得で、権限なし（在籍サポーター＝是正前データを模した
 * フィクスチャ・GUEST・部外者・他チーム・在籍しない親組織 ADMIN）には出ず、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）には
 * 従来どおり出ることを、実 MySQL で確かめる。Repository・認可はモックしない。</p>
 *
 * <p>作成した通知とフィクスチャは後始末で消す（テスト作成データのみ）。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-N: 通知の読み出し時の親チーム上限（AC-0159-35・36・39）")
class NotificationTeamContentCapIT extends AbstractMySqlIntegrationTest {

    /** 権限あり（非公開チームの正式メンバー以上）。 */
    private static final List<Actor> PERMITTED = List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER);
    /** 権限なし（部外者と同一に扱う区分）。 */
    private static final List<Actor> DENIED = List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER,
            Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER, Actor.PARENT_ORG_ADMIN, Actor.SYSTEM_ADMIN);

    @Autowired private MockMvc mockMvc;
    @Autowired private NotificationRepository notificationRepository;
    @Autowired private NotificationService notificationService;
    @Autowired private NotificationInboxQueryService inboxQueryService;
    @Autowired private com.mannschaft.app.common.ScopeContentAccessGate gate;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    /** 区分 → 非公開チームから送られた通知の ID。 */
    private final Map<Actor, Long> capped = new EnumMap<>(Actor.class);
    /** 区分 → 公開チーム（別チーム）から送られた通知の ID。 */
    private final Map<Actor, Long> publicTeam = new EnumMap<>(Actor.class);
    /** 区分 → 外したことを知らせる通知（受信者本人 PERSONAL）の ID。 */
    private final Map<Actor, Long> personal = new EnumMap<>(Actor.class);
    /** 明示の GUEST ロール＋MEMBER 種別の在籍（GUEST の付与で在籍ができた人）。門より狭い側に外す。 */
    private Long guestWithMembership;
    /** 本人宛ての通知が受信者本人（PERSONAL）だけの利用者（問い合わせ本数の基準）。 */
    private Long baselineUser;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.otherTeamId, "PUBLIC"));
        guestWithMembership = fixture.user(Actor.OUTSIDER) + 100;
        baselineUser = fixture.user(Actor.OUTSIDER) + 101;
        tx.executeWithoutResult(t -> {
            com.mannschaft.app.support.test.MembershipTestHelper.insertActiveUser(em, guestWithMembership);
            com.mannschaft.app.support.test.MembershipTestHelper.insertMembership(em, guestWithMembership,
                    com.mannschaft.app.membership.domain.ScopeType.TEAM, fixture.teamId,
                    com.mannschaft.app.membership.domain.RoleKind.MEMBER);
            com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(em, guestWithMembership, "GUEST",
                    fixture.teamId, null);
            com.mannschaft.app.support.test.MembershipTestHelper.insertActiveUser(em, baselineUser);
        });
        save(baselineUser, NotificationScopeType.PERSONAL, null, null);
        for (Actor actor : Actor.values()) {
            Long uid = fixture.user(actor);
            capped.put(actor, save(uid, NotificationScopeType.TEAM, fixture.teamId,
                    "/teams/" + fixture.teamSlug + "/bulletin?threadId=1").getId());
            publicTeam.put(actor, save(uid, NotificationScopeType.TEAM, fixture.otherTeamId, null).getId());
            personal.put(actor, save(uid, NotificationScopeType.PERSONAL, null, "/teams/" + fixture.teamSlug).getId());
        }
    }

    @AfterEach
    void tearDown() {
        List<Long> all = new ArrayList<>(fixture.users.values());
        all.add(guestWithMembership);
        all.add(baselineUser);
        tx.executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM notifications WHERE user_id IN (:ids)").setParameter("ids", all).executeUpdate();
            List<Long> extra = List.of(guestWithMembership, baselineUser);
            em.createNativeQuery("DELETE FROM memberships WHERE user_id IN (:ids)").setParameter("ids", extra).executeUpdate();
            em.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (:ids)").setParameter("ids", extra).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)").setParameter("ids", extra).executeUpdate();
        });
        tx.executeWithoutResult(t -> fixture.delete(em));
    }

    private NotificationEntity save(Long userId, NotificationScopeType scopeType, Long scopeId, String actionUrl) {
        return notificationRepository.saveAndFlush(NotificationEntity.builder()
                .userId(userId).notificationType("BULLETIN_THREAD_CREATED")
                .title("上限試練の通知").body("本文").sourceType("SYSTEM")
                .scopeType(scopeType).scopeId(scopeId).actionUrl(actionUrl).build());
    }

    private List<Long> listIds(Long userId) {
        return notificationService.listNotifications(userId, null, PageRequest.of(0, 200)).getContent().stream()
                .map(NotificationResponse::getId).toList();
    }

    @Test
    @DisplayName("V-0159-39-1: 通知一覧・未読件数で、非公開チームから送られた通知は権限なし（在籍しない SYSTEM_ADMIN を含む）には出ず数えず、権限ありには従来どおり出る。判定は門の区分 (b) と一致")
    void 一覧と未読件数は権限なしに非公開チームの通知を出さない() {
        for (Actor actor : PERMITTED) {
            Long uid = fixture.user(actor);
            assertThat(listIds(uid)).as("権限あり %s", actor)
                    .contains(capped.get(actor), publicTeam.get(actor), personal.get(actor));
            assertThat(notificationService.getUnreadCount(uid).getUnreadCount()).as("権限あり %s の未読件数", actor)
                    .isEqualTo(3L);
        }
        for (Actor actor : DENIED) {
            Long uid = fixture.user(actor);
            assertThat(listIds(uid)).as("権限なし %s", actor)
                    .doesNotContain(capped.get(actor))
                    .contains(publicTeam.get(actor), personal.get(actor));
            assertThat(notificationService.getUnreadCount(uid).getUnreadCount()).as("権限なし %s の未読件数", actor)
                    .isEqualTo(2L);
        }
        for (Actor actor : Actor.values()) {
            Long uid = fixture.user(actor);
            assertThat(listIds(uid).contains(capped.get(actor))).as("門の判定（区分 (b)）と一致 %s", actor)
                    .isEqualTo(!gate.isBeyondTeamContentCap(uid, fixture.teamId, "TEAM"));
        }
        Long guestNotice = save(guestWithMembership, NotificationScopeType.TEAM, fixture.teamId, null).getId();
        assertThat(listIds(guestWithMembership)).as("在籍行付きの GUEST にも出さない（門より狭い側）").doesNotContain(guestNotice);
    }

    @Test
    @DisplayName("V-0159-39-2: 非公開チームから送られた通知の個別操作は、権限なしには不在の通知と同一応答（status・code・message）")
    void 個別操作は権限なしに不在と同一応答() throws Exception {
        for (Actor actor : DENIED) {
            String uid = String.valueOf(fixture.user(actor));
            MvcResult hidden = mockMvc.perform(post("/api/v1/notifications/{id}/read", capped.get(actor))
                    .with(user(uid)).with(csrf())).andReturn();
            MvcResult absent = mockMvc.perform(post("/api/v1/notifications/{id}/read", Long.MAX_VALUE - 7)
                    .with(user(uid)).with(csrf())).andReturn();
            assertThat(hidden.getResponse().getStatus()).as("%s の status", actor)
                    .isEqualTo(absent.getResponse().getStatus()).isEqualTo(404);
            assertThat(errorOf(hidden)).as("%s の error.code / error.message", actor).isEqualTo(errorOf(absent));
        }
        for (Actor actor : PERMITTED) {
            mockMvc.perform(post("/api/v1/notifications/{id}/read", capped.get(actor))
                            .with(user(String.valueOf(fixture.user(actor)))).with(csrf()))
                    .andExpect(result -> assertThat(result.getResponse().getStatus()).as("権限あり %s", actor)
                            .isEqualTo(200));
        }
    }

    @Test
    @DisplayName("V-0159-39-3: HTTP の通知一覧・未読件数でも権限なしには出ず、非公開チームに在籍しない SYSTEM_ADMIN にも出ない")
    void HTTPの一覧と未読件数() throws Exception {
        String supporter = String.valueOf(fixture.user(Actor.SUPPORTER));
        String list = body(mockMvc.perform(get("/api/v1/notifications").param("size", "200")
                .with(user(supporter))).andReturn());
        List<Number> ids = JsonPath.read(list, "$.data[*].id");
        assertThat(ids.stream().map(Number::longValue).toList()).doesNotContain(capped.get(Actor.SUPPORTER))
                .contains(publicTeam.get(Actor.SUPPORTER), personal.get(Actor.SUPPORTER));
        String unread = body(mockMvc.perform(get("/api/v1/notifications/unread-count").with(user(supporter))).andReturn());
        assertThat(((Number) JsonPath.read(unread, "$.data.unreadCount")).longValue()).isEqualTo(2L);

        String admin = String.valueOf(fixture.user(Actor.SYSTEM_ADMIN));
        String adminList = body(mockMvc.perform(get("/api/v1/notifications").param("size", "200")
                .with(user(admin))).andReturn());
        List<Number> adminIds = JsonPath.read(adminList, "$.data[*].id");
        assertThat(adminIds.stream().map(Number::longValue).toList())
                .as("在籍しない SYSTEM_ADMIN にも出さない（受信者行は在籍を示さないため区分 (b)。PR-SA）")
                .doesNotContain(capped.get(Actor.SYSTEM_ADMIN)).contains(personal.get(Actor.SYSTEM_ADMIN));
    }

    @Test
    @DisplayName("V-0159-39-4: 外したことを知らせる通知（受信者本人 PERSONAL）は外された本人に見え、行き先はチームのトップ")
    void 外したことを知らせる通知は本人に見える() {
        Long uid = fixture.user(Actor.SUPPORTER);
        NotificationResponse notice = notificationService.listNotifications(uid, null, PageRequest.of(0, 200))
                .getContent().stream().filter(n -> n.getId().equals(personal.get(Actor.SUPPORTER))).findFirst()
                .orElseThrow();
        assertThat(notice.getActionUrl()).isEqualTo("/teams/" + fixture.teamSlug);
    }

    @Test
    @DisplayName("V-0159-39-5: 通知 100 件（非公開チーム・公開チーム混在）の一覧取得でも、問い合わせ本数は 1 件のときと同じで、従来の取得に対して追加は 1 本以内")
    void 問い合わせ本数は通知件数に比例しない() {
        Long uid = fixture.user(Actor.SUPPORTER);
        long few = count(() -> notificationService.listNotifications(uid, null, PageRequest.of(0, 200)));
        List<Long> extra = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            extra.add(save(uid, NotificationScopeType.TEAM, fixture.teamId, null).getId());
            extra.add(save(uid, NotificationScopeType.TEAM, fixture.otherTeamId, null).getId());
        }
        long many = count(() -> notificationService.listNotifications(uid, null, PageRequest.of(0, 200)));
        long baseline = count(() -> notificationService.listNotifications(baselineUser, null, PageRequest.of(0, 200)));
        assertThat(many).as("100 件追加しても本数は同じ").isEqualTo(few);
        assertThat(many).as("親チーム上限の判定は取得の SQL に入っているため、従来の取得（チームの通知が無い人）に対して追加は 1 本以内")
                .isLessThanOrEqualTo(baseline + 1);
        assertThat(listIds(uid)).doesNotContainAnyElementsOf(extra.subList(0, 1));
    }

    @Test
    @DisplayName("V-0159-36-1: 非公開化の後に通知一覧を再取得すると、外されたサポーターの旧通知は消え、外したことを知らせる通知は残る")
    void 非公開化の後の再取得で旧通知が消える() {
        Long uid = fixture.user(Actor.SUPPORTER);
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE"));
        assertThat(listIds(uid)).as("公開側（非公開化の前）では従来どおり出る").contains(capped.get(Actor.SUPPORTER));

        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "MEMBERS_AND_ABOVE"));
        assertThat(listIds(uid)).as("非公開化の直後の再取得").doesNotContain(capped.get(Actor.SUPPORTER))
                .contains(personal.get(Actor.SUPPORTER));
    }

    @Test
    @DisplayName("V-0159-39-6: 個人ダッシュボードのお知らせ欄・統合インボックスも同じ述語（権限なしに出さない・数えない）")
    void ダッシュボードとインボックスも同じ述語() throws Exception {
        Long uid = fixture.user(Actor.SUPPORTER);
        String notices = body(mockMvc.perform(get("/api/v1/dashboard/notices").param("limit", "50")
                .with(user(String.valueOf(uid)))).andReturn());
        List<Number> noticeIds = JsonPath.read(notices, "$.data.items[*].id");
        assertThat(noticeIds.stream().map(Number::longValue).toList()).doesNotContain(capped.get(Actor.SUPPORTER))
                .contains(publicTeam.get(Actor.SUPPORTER), personal.get(Actor.SUPPORTER));
        assertThat(((Number) JsonPath.read(notices, "$.data.meta.total_count")).longValue()).isEqualTo(2L);

        List<Long> inbox = inboxQueryService.findInboxRows(uid, "INBOX_SNOOZE_REVIVAL", 50).stream()
                .map(NotificationInboxRowView::id).toList();
        assertThat(inbox).doesNotContain(capped.get(Actor.SUPPORTER)).contains(publicTeam.get(Actor.SUPPORTER));
        assertThat(inboxQueryService.findVisibleItems(uid,
                List.of(capped.get(Actor.SUPPORTER), publicTeam.get(Actor.SUPPORTER))))
                .as("2 段目（題名・本文）も同じ述語").extracting(NotificationInboxItemView::id)
                .containsExactly(publicTeam.get(Actor.SUPPORTER));
        assertThat(inboxQueryService.isVisibleTo(uid, capped.get(Actor.SUPPORTER))).isFalse();

        Long member = fixture.user(Actor.MEMBER);
        String memberNotices = body(mockMvc.perform(get("/api/v1/dashboard/notices").param("limit", "50")
                .with(user(String.valueOf(member)))).andReturn());
        List<Number> memberIds = JsonPath.read(memberNotices, "$.data.items[*].id");
        assertThat(memberIds.stream().map(Number::longValue).toList()).contains(capped.get(Actor.MEMBER));
        assertThat(((Number) JsonPath.read(memberNotices, "$.data.meta.total_count")).longValue()).isEqualTo(3L);
        assertThat(inboxQueryService.isVisibleTo(member, capped.get(Actor.MEMBER))).isTrue();
    }

    private static Map<String, Object> errorOf(MvcResult result) throws Exception {
        String content = body(result);
        return Map.of("code", String.valueOf(JsonPath.<Object>read(content, "$.error.code")),
                "message", String.valueOf(JsonPath.<Object>read(content, "$.error.message")));
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private long count(Runnable action) {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            action.run();
            return capture.totalCount();
        }
    }
}
