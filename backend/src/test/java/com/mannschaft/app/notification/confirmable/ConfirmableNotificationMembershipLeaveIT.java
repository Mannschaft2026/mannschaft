package com.mannschaft.app.notification.confirmable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.dto.InboxItemRef;
import com.mannschaft.app.inbox.service.InboxAggregationService;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationTargetEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableTargetType;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationTargetRepository;
import com.mannschaft.app.notification.confirmable.service.ConfirmableTargetsFanoutRecipientSource;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.fanout.FanoutPageRequest;
import com.mannschaft.app.notification.fanout.FanoutRecipient;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261002-1602 AC1-11 / AC1-12: チーム・組織を脱退した人には、そのスコープの確認通知を見せない（実 MySQL・実 Bean）。
 *
 * <p>脱退は本番と同じ {@code MembershipService#leaveByUserAndScope} で行い、そのコミット後（AFTER_COMMIT）に
 * {@code ConfirmableMembershipEndedListener} が受信者の行を除外し、ベルの通知の行を消すことを確かめる。
 * AFTER_COMMIT を実際に走らせるため、このクラスはテストのトランザクションを張らない（フィクスチャは一意な名前・
 * メールで作り、他のテストと干渉しない）。</p>
 *
 * <ul>
 *   <li>AC1-11: 脱退の前は受信者の 1 件取得 API が 200、脱退の後は不在 ID と同じ 404。confirm も同じ 404。
 *       インボックスの確認必須の行（CONFIRMABLE）とベルの通知の行（NOTIFICATION）の両方が消える。
 *       ほかの受信者の行・通知の行は触らない。親の未確認数は脱退者の分だけ減る。</li>
 *   <li>AC1-12: 脱退の後に同じスコープへ送った確認通知は、脱退者には届かない（配信時の宛先展開が所属で絞る）。</li>
 *   <li>上位の組織スコープ（マスター裁定「抜けたら消える」）: 組織の配下のチームにだけいる人がそのチームを抜けると、
 *       上位の組織宛ての確認通知も見えなくなる (a)(c)。配下の別のチームに残っていれば見え続ける (b)。抜けた後に
 *       上位の組織宛てで送った確認通知は届かない (d)。</li>
 *   <li>上位の組織スコープの境界（検分 中-2・中-3）: 本番と同じく、ADMIN・DEPUTY_ADMIN には {@code user_roles}
 *       （{@link MembershipTestHelper#insertUserRole}。roles は {@code RoleSeedSupport.ensureCanonical} 経由）と
 *       memberships の両方を持たせ、脱退は {@link RoleService} の除名・自主退会（{@code user_roles} の削除と leave を
 *       同じトランザクションで行う）を通す (e)。脱退と関係のない理由で宛先から外れた人は巻き込まない (f)。TEAM ターゲット
 *       (g)・子の組織 (h)・応援者として残る (i)・最後の未確認者で完了 (j)・再加入とチームの切り離しで再び読める (k)(l)。</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = true)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("確認通知 脱退者に見せない（CMP-261002-1602 AC1-11/1-12）")
class ConfirmableNotificationMembershipLeaveIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/me/confirmable-notifications/";
    private static final long MISSING_ID = 987_654_321L;
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private MembershipService membershipService;
    @Autowired private RoleService roleService;
    @Autowired private InboxAggregationService inboxAggregationService;
    @Autowired private ConfirmableNotificationRepository notificationRepository;
    @Autowired private ConfirmableNotificationTargetRepository targetRepository;
    @Autowired private ConfirmableTargetsFanoutRecipientSource recipientSource;
    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager em;

    enum Kind {
        TEAM(ScopeType.TEAM, com.mannschaft.app.membership.domain.ScopeType.TEAM, ConfirmableTargetType.TEAM),
        ORG(ScopeType.ORGANIZATION, com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION,
                ConfirmableTargetType.ORGANIZATION);

        final ScopeType entityScope;
        final com.mannschaft.app.membership.domain.ScopeType membershipScope;
        final ConfirmableTargetType targetType;

        Kind(ScopeType entityScope, com.mannschaft.app.membership.domain.ScopeType membershipScope,
                ConfirmableTargetType targetType) {
            this.entityScope = entityScope;
            this.membershipScope = membershipScope;
            this.targetType = targetType;
        }
    }

    /** 配信と同じ受信者行・ベルの通知の行。 */
    private record Delivered(Long parentId, Long leaverRecipientId, Long leaverRowId, Long stayerRowId) {
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-11: 脱退すると、詳細 API は 200 から不在と同じ 404 へ、confirm も 404、インボックスの両方の行が消える")
    void 脱退すると確認通知が見えなくなる(Kind kind) throws Exception {
        Long scopeId = insertScope(kind);
        Long leaver = insertUser("leave-" + kind.name().toLowerCase());
        Long stayer = insertUser("stay-" + kind.name().toLowerCase());
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, kind.membershipScope, scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, kind.membershipScope, scopeId, RoleKind.MEMBER);
        });
        Delivered d = tx.execute(s -> deliver(kind, scopeId, leaver, stayer));

        // 脱退の前: 受信者本人には見える。
        MvcResult before = perform(leaver, get(BASE + d.parentId()));
        assertThat(before.getResponse().getStatus()).as(body(before)).isEqualTo(200);
        assertThat(inboxRefs(leaver)).contains(
                new InboxItemRef(InboxSourceType.CONFIRMABLE, d.leaverRecipientId()),
                new InboxItemRef(InboxSourceType.NOTIFICATION, d.leaverRowId()));

        // 本番と同じ脱退の窓口（コミット後に MembershipEndedEvent の AFTER_COMMIT リスナーが走る）。
        assertThat(membershipService.leaveByUserAndScope(
                leaver, kind.membershipScope, scopeId, LeaveReason.SELF, null)).isTrue();

        // 詳細 API: 不在 ID と同じ 404・同じエラーコード・同じメッセージ。
        MvcResult missing = perform(leaver, get(BASE + MISSING_ID));
        MvcResult after = perform(leaver, get(BASE + d.parentId()));
        assertThat(after.getResponse().getStatus()).as(body(after)).isEqualTo(404);
        assertThat(json(after).path("error").path("code").asText())
                .isEqualTo(ConfirmableNotificationErrorCode.NOT_FOUND.getCode())
                .isEqualTo(json(missing).path("error").path("code").asText());
        assertThat(json(after).path("error").path("message").asText())
                .isEqualTo(json(missing).path("error").path("message").asText());

        // confirm: 受信者でない場合と同じ 404。
        MvcResult confirm = perform(leaver, post(BASE + d.parentId() + "/confirm"));
        assertThat(confirm.getResponse().getStatus()).as(body(confirm)).isEqualTo(404);
        assertThat(json(confirm).path("error").path("code").asText())
                .isEqualTo(ConfirmableNotificationErrorCode.NOT_FOUND.getCode());

        // インボックス: 確認必須の行・ベルの通知の行の両方が消える。
        List<InboxItemRef> refsAfter = inboxRefs(leaver);
        assertThat(refsAfter).doesNotContain(
                new InboxItemRef(InboxSourceType.CONFIRMABLE, d.leaverRecipientId()),
                new InboxItemRef(InboxSourceType.NOTIFICATION, d.leaverRowId()));
        assertThat(countRows(d.leaverRowId())).as("ベルの通知の行は消える").isZero();

        // ほかの受信者には影響しない。親の未確認数は脱退者の分だけ減る。
        assertThat(countRows(d.stayerRowId())).as("残る人の通知の行は残る").isEqualTo(1);
        MvcResult stayerView = perform(stayer, get(BASE + d.parentId()));
        assertThat(stayerView.getResponse().getStatus()).as(body(stayerView)).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                "SELECT unconfirmed_count FROM confirmable_notifications WHERE id = ?", Integer.class, d.parentId()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM confirmable_notification_recipients "
                        + "WHERE confirmable_notification_id = ? AND user_id = ? AND excluded_at IS NOT NULL",
                Integer.class, d.parentId(), leaver)).as("脱退者の受信者行は除外扱い").isEqualTo(1);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-12: 脱退の後に同じスコープへ送った確認通知は、脱退者には届かない（残る人には届く）")
    void 脱退後の配信は届かない(Kind kind) {
        Long scopeId = insertScope(kind);
        Long leaver = insertUser("leave-send-" + kind.name().toLowerCase());
        Long stayer = insertUser("stay-send-" + kind.name().toLowerCase());
        Long sender = insertUser("sender-" + kind.name().toLowerCase());
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, kind.membershipScope, scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, kind.membershipScope, scopeId, RoleKind.MEMBER);
        });
        assertThat(membershipService.leaveByUserAndScope(
                leaver, kind.membershipScope, scopeId, LeaveReason.SELF, null)).isTrue();

        Long parentId = tx.execute(s -> {
            ConfirmableNotificationEntity parent = notificationRepository.save(parent(kind, scopeId, sender));
            targetRepository.save(ConfirmableNotificationTargetEntity.builder()
                    .confirmableNotificationId(parent.getId())
                    .targetType(kind.targetType)
                    .targetId(scopeId)
                    .build());
            return parent.getId();
        });

        List<Long> recipients = recipientSource.nextPage(
                        new FanoutPageRequest(String.valueOf(parentId), 0L, 1_000, false, 0, 1)).stream()
                .map(FanoutRecipient::userId)
                .toList();
        assertThat(recipients).as("残る人には届く").contains(stayer);
        assertThat(recipients).as("脱退者には届かない").doesNotContain(leaver);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-11: 取り消し・期限切れ・完了の確認通知も、脱退前は 200、脱退後は不在と同じ 404。所属し続ける人は 200 のまま")
    void 取り消しと期限切れと完了も脱退後は404(Kind kind) throws Exception {
        Long scopeId = insertScope(kind);
        Long leaver = insertUser("leave-past-" + kind.name().toLowerCase());
        Long stayer = insertUser("stay-past-" + kind.name().toLowerCase());
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, kind.membershipScope, scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, kind.membershipScope, scopeId, RoleKind.MEMBER);
        });
        List<Long> past = tx.execute(s -> {
            Long cancelled = deliverWithStatus(kind, scopeId, leaver, stayer, ConfirmableNotificationStatus.CANCELLED);
            Long expired = deliverWithStatus(kind, scopeId, leaver, stayer, ConfirmableNotificationStatus.EXPIRED);
            Long completed = deliverWithStatus(kind, scopeId, leaver, stayer, ConfirmableNotificationStatus.COMPLETED);
            return List.of(cancelled, expired, completed);
        });

        for (Long id : past) {
            MvcResult before = perform(leaver, get(BASE + id));
            assertThat(before.getResponse().getStatus()).as("脱退前は 200: " + body(before)).isEqualTo(200);
        }

        assertThat(membershipService.leaveByUserAndScope(
                leaver, kind.membershipScope, scopeId, LeaveReason.SELF, null)).isTrue();

        MvcResult missing = perform(leaver, get(BASE + MISSING_ID));
        for (Long id : past) {
            MvcResult after = perform(leaver, get(BASE + id));
            assertThat(after.getResponse().getStatus()).as("脱退後は 404: " + body(after)).isEqualTo(404);
            assertThat(json(after).path("error").path("code").asText())
                    .isEqualTo(ConfirmableNotificationErrorCode.NOT_FOUND.getCode())
                    .isEqualTo(json(missing).path("error").path("code").asText());
            assertThat(json(after).path("error").path("message").asText())
                    .isEqualTo(json(missing).path("error").path("message").asText());

            MvcResult stayerView = perform(stayer, get(BASE + id));
            assertThat(stayerView.getResponse().getStatus()).as("所属し続ける人は 200: " + body(stayerView))
                    .isEqualTo(200);
            // 受信者行・確認の記録は書き換えない（取り消し・期限切れの通知の受信者行は除外しない）。
            assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM confirmable_notification_recipients "
                            + "WHERE confirmable_notification_id = ? AND user_id = ? AND excluded_at IS NULL",
                    Integer.class, id, leaver)).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-11 再加入: 脱退前に届いた取り消し・完了の通知は再加入後も 404、再加入後に届いた通知は 200・確認できる")
    void 再加入後も脱退前の通知は404で再加入後の通知は200(Kind kind) throws Exception {
        Long scopeId = insertScope(kind);
        Long user = insertUser("rejoin-" + kind.name().toLowerCase());
        tx.executeWithoutResult(s ->
                MembershipTestHelper.insertMembership(em, user, kind.membershipScope, scopeId, RoleKind.MEMBER));
        List<Long> before = tx.execute(s -> List.of(
                deliverTo(kind, scopeId, ConfirmableNotificationStatus.CANCELLED, user),
                deliverTo(kind, scopeId, ConfirmableNotificationStatus.COMPLETED, user)));
        ageRecipients(before, 2);

        assertThat(membershipService.leaveByUserAndScope(
                user, kind.membershipScope, scopeId, LeaveReason.SELF, null)).isTrue();
        ageLeave(user, kind, scopeId, 1);
        tx.executeWithoutResult(s ->
                MembershipTestHelper.insertMembership(em, user, kind.membershipScope, scopeId, RoleKind.MEMBER));
        Long after = tx.execute(s -> deliverTo(kind, scopeId, ConfirmableNotificationStatus.ACTIVE, user));

        MvcResult missing = perform(user, get(BASE + MISSING_ID));
        for (Long id : before) {
            MvcResult res = perform(user, get(BASE + id));
            assertThat(res.getResponse().getStatus()).as("脱退前の通知は再加入後も 404: " + body(res)).isEqualTo(404);
            assertThat(json(res).path("error").path("code").asText())
                    .isEqualTo(json(missing).path("error").path("code").asText());
        }
        MvcResult fresh = perform(user, get(BASE + after));
        assertThat(fresh.getResponse().getStatus()).as("再加入後の通知は 200: " + body(fresh)).isEqualTo(200);
        MvcResult confirm = perform(user, post(BASE + after + "/confirm"));
        assertThat(confirm.getResponse().getStatus()).as(body(confirm)).isEqualTo(204);
    }

    @Test
    @DisplayName("AC1-11: 組織を抜けて配下チームに残った人に、その後組織から送った確認通知は 200・確認すると 204。脱退前の組織の通知は 404")
    void 組織を抜けて配下チームに残った人は脱退後の組織の通知を読める() throws Exception {
        Long orgId = insertScope(Kind.ORG);
        Long teamId = insertScope(Kind.TEAM);
        Long user = insertUser("org-leave-team-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, user, Kind.ORG.membershipScope, orgId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, user, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
        });
        Long beforeLeave = tx.execute(s -> deliverTo(Kind.ORG, orgId, ConfirmableNotificationStatus.CANCELLED, user));
        ageRecipients(List.of(beforeLeave), 2);

        assertThat(membershipService.leaveByUserAndScope(
                user, Kind.ORG.membershipScope, orgId, LeaveReason.SELF, null)).isTrue();
        ageLeave(user, Kind.ORG, orgId, 1);
        // 組織から配下全体へ送られ、配下チームの所属で届いた受信者行（脱退の後に作られた行）。
        Long afterLeave = tx.execute(s -> deliverTo(Kind.ORG, orgId, ConfirmableNotificationStatus.ACTIVE, user));

        MvcResult old = perform(user, get(BASE + beforeLeave));
        assertThat(old.getResponse().getStatus()).as("脱退前の組織の通知は 404: " + body(old)).isEqualTo(404);
        MvcResult fresh = perform(user, get(BASE + afterLeave));
        assertThat(fresh.getResponse().getStatus()).as("脱退後に届いた通知は 200: " + body(fresh)).isEqualTo(200);
        MvcResult confirm = perform(user, post(BASE + afterLeave + "/confirm"));
        assertThat(confirm.getResponse().getStatus()).as("確認できる: " + body(confirm)).isEqualTo(204);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("脱退時の除外: 最後の未確認者が抜けたら確認通知は COMPLETED に移る")
    void 最後の未確認者が抜けたら完了(Kind kind) {
        Long scopeId = insertScope(kind);
        Long leaver = insertUser("last-unconfirmed-" + kind.name().toLowerCase());
        Long confirmedStayer = insertUser("confirmed-stayer-" + kind.name().toLowerCase());
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, kind.membershipScope, scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, confirmedStayer, kind.membershipScope, scopeId, RoleKind.MEMBER);
        });
        Long id = tx.execute(s -> {
            ConfirmableNotificationEntity parent = notificationRepository.save(
                    parent(kind, scopeId, null).toBuilder().unconfirmedCount(1).build());
            recipient(parent, leaver);
            recipient(parent, confirmedStayer, true);
            return parent.getId();
        });

        assertThat(membershipService.leaveByUserAndScope(
                leaver, kind.membershipScope, scopeId, LeaveReason.SELF, null)).isTrue();

        assertThat(jdbc.queryForObject("SELECT status FROM confirmable_notifications WHERE id = ?", String.class, id))
                .isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject(
                "SELECT unconfirmed_count FROM confirmable_notifications WHERE id = ?", Integer.class, id)).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("脱退時の除外: 確認済みの人が抜けても未確認数は減らず、ACTIVE のまま")
    void 確認済みの人が抜けても未確認数は減らない(Kind kind) {
        Long scopeId = insertScope(kind);
        Long confirmedLeaver = insertUser("confirmed-leaver-" + kind.name().toLowerCase());
        Long unconfirmedStayer = insertUser("unconfirmed-stayer-" + kind.name().toLowerCase());
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, confirmedLeaver, kind.membershipScope, scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, unconfirmedStayer, kind.membershipScope, scopeId,
                    RoleKind.MEMBER);
        });
        Long id = tx.execute(s -> {
            ConfirmableNotificationEntity parent = notificationRepository.save(
                    parent(kind, scopeId, null).toBuilder().unconfirmedCount(1).build());
            recipient(parent, confirmedLeaver, true);
            recipient(parent, unconfirmedStayer);
            return parent.getId();
        });

        assertThat(membershipService.leaveByUserAndScope(
                confirmedLeaver, kind.membershipScope, scopeId, LeaveReason.SELF, null)).isTrue();

        assertThat(jdbc.queryForObject("SELECT status FROM confirmable_notifications WHERE id = ?", String.class, id))
                .isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject(
                "SELECT unconfirmed_count FROM confirmable_notifications WHERE id = ?", Integer.class, id))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM confirmable_notification_recipients "
                        + "WHERE confirmable_notification_id = ? AND user_id = ? AND excluded_at IS NOT NULL",
                Integer.class, id, confirmedLeaver)).as("確認済みでも脱退者の行は除外扱い").isEqualTo(1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 上位の組織スコープの確認通知（マスター裁定「抜けたら消える」）
    // 構成: 組織 root の配下に組織 child、child にチームが ACTIVE 所属。確認通知は root 宛て（ORGANIZATION(root) ターゲット）。
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("(a) 組織の配下のチームにだけいる人がそのチームを抜けると、上位の組織宛ての ACTIVE の通知は 404・両方の行が消え・未確認数が減る")
    void 配下チームだけの人がチームを抜けると上位組織の通知が消える() throws Exception {
        Tree tree = insertTree(1);
        Long teamId = tree.teams().get(0);
        Long leaver = insertUser("upper-leave");
        Long stayer = insertUser("upper-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            // 本番と同じく、組織の ADMIN は memberships と user_roles の両方を持つ。
            MembershipTestHelper.insertMembership(em, stayer, Kind.ORG.membershipScope, tree.rootOrg(), RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, stayer, "ADMIN", null, tree.rootOrg());
        });
        Delivered d = tx.execute(s -> deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.ACTIVE, leaver, stayer));

        MvcResult before = perform(leaver, get(BASE + d.parentId()));
        assertThat(before.getResponse().getStatus()).as("脱退前は配下チーム経由で読める: " + body(before)).isEqualTo(200);
        assertThat(inboxRefs(leaver)).contains(
                new InboxItemRef(InboxSourceType.CONFIRMABLE, d.leaverRecipientId()),
                new InboxItemRef(InboxSourceType.NOTIFICATION, d.leaverRowId()));

        assertThat(membershipService.leaveByUserAndScope(
                leaver, Kind.TEAM.membershipScope, teamId, LeaveReason.SELF, null)).isTrue();

        MvcResult missing = perform(leaver, get(BASE + MISSING_ID));
        MvcResult after = perform(leaver, get(BASE + d.parentId()));
        assertThat(after.getResponse().getStatus()).as(body(after)).isEqualTo(404);
        assertThat(json(after).path("error").path("code").asText())
                .isEqualTo(json(missing).path("error").path("code").asText());
        assertThat(json(after).path("error").path("message").asText())
                .isEqualTo(json(missing).path("error").path("message").asText());
        MvcResult confirm = perform(leaver, post(BASE + d.parentId() + "/confirm"));
        assertThat(confirm.getResponse().getStatus()).as(body(confirm)).isEqualTo(404);

        assertThat(inboxRefs(leaver)).doesNotContain(
                new InboxItemRef(InboxSourceType.CONFIRMABLE, d.leaverRecipientId()),
                new InboxItemRef(InboxSourceType.NOTIFICATION, d.leaverRowId()));
        assertThat(countRows(d.leaverRowId())).as("ベルの通知の行は消える").isZero();
        assertThat(jdbc.queryForObject(
                "SELECT unconfirmed_count FROM confirmable_notifications WHERE id = ?", Integer.class, d.parentId()))
                .as("親の未確認数は脱退者の分だけ減る").isEqualTo(1);

        // 組織に直接いる人には影響しない。
        assertThat(countRows(d.stayerRowId())).isEqualTo(1);
        MvcResult stayerView = perform(stayer, get(BASE + d.parentId()));
        assertThat(stayerView.getResponse().getStatus()).as(body(stayerView)).isEqualTo(200);
    }

    @Test
    @DisplayName("(b) 配下のチームを2つ掛け持ちしている人が1つだけ抜けても、上位の組織宛ての通知は 200 のまま")
    void 配下チームを掛け持ちする人が1つ抜けても上位組織の通知は残る() throws Exception {
        Tree tree = insertTree(2);
        Long user = insertUser("upper-two-teams");
        Long other = insertUser("upper-two-teams-other");
        tx.executeWithoutResult(s -> {
            for (Long teamId : tree.teams()) {
                MembershipTestHelper.insertMembership(em, user, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertMembership(em, other, Kind.ORG.membershipScope, tree.rootOrg(), RoleKind.MEMBER);
        });
        Delivered d = tx.execute(s -> deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.ACTIVE, user, other));

        assertThat(membershipService.leaveByUserAndScope(
                user, Kind.TEAM.membershipScope, tree.teams().get(0), LeaveReason.SELF, null)).isTrue();

        MvcResult view = perform(user, get(BASE + d.parentId()));
        assertThat(view.getResponse().getStatus()).as("別のチーム経由でまだ宛先: " + body(view)).isEqualTo(200);
        assertThat(inboxRefs(user)).contains(
                new InboxItemRef(InboxSourceType.CONFIRMABLE, d.leaverRecipientId()),
                new InboxItemRef(InboxSourceType.NOTIFICATION, d.leaverRowId()));
        assertThat(jdbc.queryForObject(
                "SELECT unconfirmed_count FROM confirmable_notifications WHERE id = ?", Integer.class, d.parentId()))
                .isEqualTo(2);
        MvcResult confirm = perform(user, post(BASE + d.parentId() + "/confirm"));
        assertThat(confirm.getResponse().getStatus()).as("確認できる: " + body(confirm)).isEqualTo(204);
    }

    @Test
    @DisplayName("(c) 上位の組織宛ての通知が取り消された後に、配下のチームにだけいる人がそのチームを抜けると、詳細 API が 404")
    void 取り消し後に配下チームを抜けると上位組織の通知は404() throws Exception {
        Tree tree = insertTree(1);
        Long teamId = tree.teams().get(0);
        Long leaver = insertUser("upper-cancel-leave");
        Long stayer = insertUser("upper-cancel-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, Kind.ORG.membershipScope, tree.rootOrg(), RoleKind.MEMBER);
        });
        Delivered d = tx.execute(s ->
                deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.CANCELLED, leaver, stayer));
        ageRecipients(List.of(d.parentId()), 2);

        MvcResult before = perform(leaver, get(BASE + d.parentId()));
        assertThat(before.getResponse().getStatus()).as("脱退前は 200: " + body(before)).isEqualTo(200);

        assertThat(membershipService.leaveByUserAndScope(
                leaver, Kind.TEAM.membershipScope, teamId, LeaveReason.SELF, null)).isTrue();

        MvcResult missing = perform(leaver, get(BASE + MISSING_ID));
        MvcResult after = perform(leaver, get(BASE + d.parentId()));
        assertThat(after.getResponse().getStatus()).as(body(after)).isEqualTo(404);
        assertThat(json(after).path("error").path("code").asText())
                .isEqualTo(json(missing).path("error").path("code").asText());
        MvcResult confirm = perform(leaver, post(BASE + d.parentId() + "/confirm"));
        assertThat(confirm.getResponse().getStatus()).as("取り消し済みの confirm も 404: " + body(confirm))
                .isEqualTo(404);
        assertThat(json(confirm).path("error").path("code").asText())
                .isEqualTo(ConfirmableNotificationErrorCode.NOT_FOUND.getCode());
        assertThat(countRows(d.leaverRowId())).as("取り消し済みでもベルの通知の行は消える").isZero();
        // 取り消し済みの親の記録（受信者行）は書き換えない。
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM confirmable_notification_recipients "
                        + "WHERE confirmable_notification_id = ? AND user_id = ? AND excluded_at IS NULL",
                Integer.class, d.parentId(), leaver)).isEqualTo(1);
        MvcResult stayerView = perform(stayer, get(BASE + d.parentId()));
        assertThat(stayerView.getResponse().getStatus()).as(body(stayerView)).isEqualTo(200);
    }

    @Test
    @DisplayName("(d) 配下のチームを抜けた後に上位の組織宛てで送った通知は、その人には届かない")
    void 配下チームを抜けた後の上位組織の配信は届かない() {
        Tree tree = insertTree(2);
        Long leaver = insertUser("upper-send-leave");
        Long stayer = insertUser("upper-send-stay");
        Long sender = insertUser("upper-send-sender");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, Kind.TEAM.membershipScope, tree.teams().get(0),
                    RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, Kind.TEAM.membershipScope, tree.teams().get(1),
                    RoleKind.MEMBER);
        });
        Long beforeLeave = tx.execute(s -> orgWideParent(tree.rootOrg(), sender));
        assertThat(fanout(beforeLeave)).as("脱退前は配下チーム経由で届く").contains(leaver, stayer);

        assertThat(membershipService.leaveByUserAndScope(
                leaver, Kind.TEAM.membershipScope, tree.teams().get(0), LeaveReason.SELF, null)).isTrue();

        Long afterLeave = tx.execute(s -> orgWideParent(tree.rootOrg(), sender));
        List<Long> recipients = fanout(afterLeave);
        assertThat(recipients).as("残る人には届く").contains(stayer);
        assertThat(recipients).as("抜けた人には届かない").doesNotContain(leaver);
    }

    @Test
    @DisplayName("(e) 本番の除名経路: チームの DEPUTY_ADMIN（user_roles と memberships）を除名すると、上位の組織宛ての通知が消える")
    void 本番の除名経路で上位組織の通知が消える() throws Exception {
        Tree tree = insertTree(1);
        Long teamId = tree.teams().get(0);
        Long leaver = insertUser("upper-remove-leave");
        Long admin = insertUser("upper-remove-admin");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, leaver, "DEPUTY_ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, admin, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);
        });
        Delivered d = tx.execute(s -> deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.ACTIVE, leaver, admin));

        MvcResult before = perform(leaver, get(BASE + d.parentId()));
        assertThat(before.getResponse().getStatus()).as(body(before)).isEqualTo(200);

        // 本番の除名（user_roles の削除と membership の leave を同じトランザクションで行う）。
        roleService.removeMember(teamId, "TEAM", leaver, admin);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_roles WHERE user_id = ? AND team_id = ?",
                Integer.class, leaver, teamId)).as("user_roles は消えている").isZero();

        MvcResult after = perform(leaver, get(BASE + d.parentId()));
        assertThat(after.getResponse().getStatus()).as(body(after)).isEqualTo(404);
        assertThat(countRows(d.leaverRowId())).isZero();
        assertThat(excludedCount(d.parentId(), leaver)).isEqualTo(1);
        assertThat(unconfirmedCount(d.parentId())).isEqualTo(1);
        // user_roles（ADMIN）と memberships でチームに残る人は宛先のまま。
        MvcResult adminView = perform(admin, get(BASE + d.parentId()));
        assertThat(adminView.getResponse().getStatus()).as(body(adminView)).isEqualTo(200);
        assertThat(countRows(d.stayerRowId())).isEqualTo(1);
    }

    @Test
    @DisplayName("(f) チームが組織から外れた後にそのチームを抜けた人は巻き込まない（除外もベルの行の削除もせず、詳細は 200）")
    void 脱退と関係なく宛先から外れた人は巻き込まない() throws Exception {
        Tree tree = insertTree(1);
        Long teamId = tree.teams().get(0);
        Long leaver = insertUser("upper-detached-leave");
        Long stayer = insertUser("upper-detached-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, Kind.ORG.membershipScope, tree.rootOrg(), RoleKind.MEMBER);
        });
        Delivered d = tx.execute(s -> deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.ACTIVE, leaver, stayer));

        detachTeam(teamId);
        roleService.leaveScope(leaver, teamId, "TEAM");

        MvcResult view = perform(leaver, get(BASE + d.parentId()));
        assertThat(view.getResponse().getStatus()).as("脱退と関係のない理由で外れた: " + body(view)).isEqualTo(200);
        assertThat(countRows(d.leaverRowId())).as("ベルの通知の行は残る").isEqualTo(1);
        assertThat(excludedCount(d.parentId(), leaver)).isZero();
        assertThat(unconfirmedCount(d.parentId())).isEqualTo(2);
    }

    @Test
    @DisplayName("(g) 組織から配下のチームを直接宛先にした通知は、組織に所属したままでもそのチームを抜けると消える")
    void TEAMターゲットの組織通知はチームを抜けると消える() throws Exception {
        Tree tree = insertTree(1);
        Long teamId = tree.teams().get(0);
        Long leaver = insertUser("upper-teamtarget-leave");
        Long stayer = insertUser("upper-teamtarget-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, Kind.ORG.membershipScope, tree.rootOrg(), RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, leaver, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
        });
        Delivered d = tx.execute(s -> deliverUpper(tree.rootOrg(), ConfirmableNotificationStatus.ACTIVE,
                ConfirmableTargetType.TEAM, teamId, leaver, stayer));

        roleService.leaveScope(leaver, teamId, "TEAM");

        MvcResult after = perform(leaver, get(BASE + d.parentId()));
        assertThat(after.getResponse().getStatus()).as("組織への所属は経路にならない: " + body(after)).isEqualTo(404);
        assertThat(countRows(d.leaverRowId())).isZero();
        assertThat(excludedCount(d.parentId(), leaver)).isEqualTo(1);
        MvcResult stayerView = perform(stayer, get(BASE + d.parentId()));
        assertThat(stayerView.getResponse().getStatus()).as(body(stayerView)).isEqualTo(200);
    }

    @Test
    @DisplayName("(h) 子の組織だけを抜けると、上位の組織宛ての通知が消える")
    void 子の組織だけを抜けると上位組織の通知が消える() throws Exception {
        Tree tree = insertTree(0);
        Long leaver = insertUser("upper-child-leave");
        Long stayer = insertUser("upper-child-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, Kind.ORG.membershipScope, tree.childOrg(), RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, Kind.ORG.membershipScope, tree.childOrg(), RoleKind.MEMBER);
        });
        Delivered d = tx.execute(s -> deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.ACTIVE, leaver, stayer));

        roleService.leaveScope(leaver, tree.childOrg(), "ORGANIZATION");

        MvcResult after = perform(leaver, get(BASE + d.parentId()));
        assertThat(after.getResponse().getStatus()).as(body(after)).isEqualTo(404);
        assertThat(countRows(d.leaverRowId())).isZero();
        assertThat(excludedCount(d.parentId(), leaver)).isEqualTo(1);
        assertThat(unconfirmedCount(d.parentId())).isEqualTo(1);
        MvcResult stayerView = perform(stayer, get(BASE + d.parentId()));
        assertThat(stayerView.getResponse().getStatus()).as(body(stayerView)).isEqualTo(200);
    }

    @Test
    @DisplayName("(i) 組織には SUPPORTER として残り、配下のチームだけを抜けると（純 SUPPORTER は宛先外なので）消える")
    void 応援者として残りチームだけを抜けると消える() throws Exception {
        Tree tree = insertTree(1);
        Long teamId = tree.teams().get(0);
        Long leaver = insertUser("upper-supporter-leave");
        Long stayer = insertUser("upper-supporter-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, Kind.ORG.membershipScope, tree.rootOrg(),
                    RoleKind.SUPPORTER);
            MembershipTestHelper.insertMembership(em, leaver, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, Kind.ORG.membershipScope, tree.rootOrg(), RoleKind.MEMBER);
        });
        Delivered d = tx.execute(s -> deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.ACTIVE, leaver, stayer));

        roleService.leaveScope(leaver, teamId, "TEAM");

        MvcResult after = perform(leaver, get(BASE + d.parentId()));
        assertThat(after.getResponse().getStatus()).as("純 SUPPORTER は宛先外: " + body(after)).isEqualTo(404);
        assertThat(countRows(d.leaverRowId())).isZero();
        assertThat(excludedCount(d.parentId(), leaver)).isEqualTo(1);
    }

    @Test
    @DisplayName("(j) 上位の組織宛ての通知で最後の未確認者が配下のチームを抜けると、unconfirmed_count が 0 になり COMPLETED へ移る")
    void 上位組織の通知で最後の未確認者が抜けると完了() {
        Tree tree = insertTree(1);
        Long teamId = tree.teams().get(0);
        Long leaver = insertUser("upper-last-leave");
        Long confirmedStayer = insertUser("upper-last-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, leaver, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, confirmedStayer, Kind.ORG.membershipScope, tree.rootOrg(),
                    RoleKind.MEMBER);
        });
        Long id = tx.execute(s -> {
            ConfirmableNotificationEntity parent = notificationRepository.save(
                    parent(Kind.ORG, tree.rootOrg(), null).toBuilder().unconfirmedCount(1).build());
            targetRepository.save(ConfirmableNotificationTargetEntity.builder()
                    .confirmableNotificationId(parent.getId())
                    .targetType(ConfirmableTargetType.ORGANIZATION)
                    .targetId(tree.rootOrg())
                    .build());
            recipient(parent, leaver);
            recipient(parent, confirmedStayer, true);
            return parent.getId();
        });

        roleService.leaveScope(leaver, teamId, "TEAM");

        assertThat(jdbc.queryForObject("SELECT status FROM confirmable_notifications WHERE id = ?", String.class, id))
                .isEqualTo("COMPLETED");
        assertThat(unconfirmedCount(id)).isZero();
    }

    @Test
    @DisplayName("(k) 再加入: 取り消しの上位組織の通知は再び読める（ベルの行は消えたまま）。ACTIVE だった通知は除外済みで 404 のまま")
    void 再加入すると取り消しの上位組織の通知は再び読める() throws Exception {
        Tree tree = insertTree(1);
        Long teamId = tree.teams().get(0);
        Long user = insertUser("upper-rejoin");
        Long stayer = insertUser("upper-rejoin-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, user, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, Kind.ORG.membershipScope, tree.rootOrg(), RoleKind.MEMBER);
        });
        Delivered cancelled = tx.execute(s ->
                deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.CANCELLED, user, stayer));
        Delivered active = tx.execute(s ->
                deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.ACTIVE, user, stayer));
        ageRecipients(List.of(cancelled.parentId(), active.parentId()), 2);

        roleService.leaveScope(user, teamId, "TEAM");
        assertThat(perform(user, get(BASE + cancelled.parentId())).getResponse().getStatus()).isEqualTo(404);
        assertThat(perform(user, get(BASE + active.parentId())).getResponse().getStatus()).isEqualTo(404);
        // 再加入の行と同じ joined_at にならないよう、脱退した在籍を過去へずらす（本番の一意索引に反する行を残さない）。
        ageLeave(user, Kind.TEAM, teamId, 1);

        tx.executeWithoutResult(s ->
                MembershipTestHelper.insertMembership(em, user, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER));

        MvcResult reread = perform(user, get(BASE + cancelled.parentId()));
        assertThat(reread.getResponse().getStatus()).as("再加入で再び宛先になれる: " + body(reread)).isEqualTo(200);
        assertThat(countRows(cancelled.leaverRowId())).as("ベルの行は消えたまま").isZero();
        MvcResult activeView = perform(user, get(BASE + active.parentId()));
        assertThat(activeView.getResponse().getStatus()).as("除外した受信者行は戻さない: " + body(activeView))
                .isEqualTo(404);
    }

    @Test
    @DisplayName("(l) 抜けたチームが後で組織から外れると、取り消しの上位組織の通知は再び読める（ベルの行は消えたまま）")
    void 抜けたチームが組織から外れると取り消しの上位組織の通知は再び読める() throws Exception {
        Tree tree = insertTree(1);
        Long teamId = tree.teams().get(0);
        Long user = insertUser("upper-detach-after");
        Long stayer = insertUser("upper-detach-after-stay");
        tx.executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, user, Kind.TEAM.membershipScope, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, stayer, Kind.ORG.membershipScope, tree.rootOrg(), RoleKind.MEMBER);
        });
        Delivered cancelled = tx.execute(s ->
                deliverOrgWide(tree.rootOrg(), ConfirmableNotificationStatus.CANCELLED, user, stayer));
        ageRecipients(List.of(cancelled.parentId()), 2);

        roleService.leaveScope(user, teamId, "TEAM");
        assertThat(perform(user, get(BASE + cancelled.parentId())).getResponse().getStatus()).isEqualTo(404);

        detachTeam(teamId);

        MvcResult reread = perform(user, get(BASE + cancelled.parentId()));
        assertThat(reread.getResponse().getStatus()).as("抜けたチームが経路でなくなる: " + body(reread)).isEqualTo(200);
        assertThat(countRows(cancelled.leaverRowId())).isZero();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 組織 root の配下に組織 child、child に ACTIVE 所属するチーム群。 */
    private record Tree(Long rootOrg, Long childOrg, List<Long> teams) {
    }

    private Tree insertTree(int teamCount) {
        Long root = insertScope(Kind.ORG);
        Long child = insertScope(Kind.ORG);
        jdbc.update("UPDATE organizations SET parent_organization_id = ? WHERE id = ?", root, child);
        List<Long> teams = new ArrayList<>();
        for (int i = 0; i < teamCount; i++) {
            Long team = insertScope(Kind.TEAM);
            jdbc.update("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                    + "VALUES (?, ?, 'ACTIVE', NOW(), NOW())", team, child);
            teams.add(team);
        }
        return new Tree(root, child, List.copyOf(teams));
    }

    /** 組織 root 宛て（ORGANIZATION(root) ターゲット）の ACTIVE の親とターゲットを置く。 */
    private Long orgWideParent(Long rootOrg, Long sender) {
        ConfirmableNotificationEntity parent = notificationRepository.save(parent(Kind.ORG, rootOrg, sender));
        targetRepository.save(ConfirmableNotificationTargetEntity.builder()
                .confirmableNotificationId(parent.getId())
                .targetType(ConfirmableTargetType.ORGANIZATION)
                .targetId(rootOrg)
                .build());
        return parent.getId();
    }

    /** 組織 root 宛ての親（指定状態）・ターゲット・2 人分の受信者行とベルの通知の行を置く。 */
    private Delivered deliverOrgWide(Long rootOrg, ConfirmableNotificationStatus status, Long leaver, Long stayer) {
        return deliverUpper(rootOrg, status, ConfirmableTargetType.ORGANIZATION, rootOrg, leaver, stayer);
    }

    /** 組織 root スコープの親（指定状態）・指定ターゲット・2 人分の受信者行とベルの通知の行を置く。 */
    private Delivered deliverUpper(Long rootOrg, ConfirmableNotificationStatus status, ConfirmableTargetType targetType,
            Long targetId, Long leaver, Long stayer) {
        ConfirmableNotificationEntity parent = notificationRepository.save(
                parent(Kind.ORG, rootOrg, null).toBuilder().status(status).build());
        targetRepository.save(ConfirmableNotificationTargetEntity.builder()
                .confirmableNotificationId(parent.getId())
                .targetType(targetType)
                .targetId(targetId)
                .build());
        ConfirmableNotificationRecipientEntity leaverRecipient = recipient(parent, leaver);
        recipient(parent, stayer);
        Long leaverRow = bellRow(Kind.ORG, rootOrg, leaver, parent.getId());
        Long stayerRow = bellRow(Kind.ORG, rootOrg, stayer, parent.getId());
        return new Delivered(parent.getId(), leaverRecipient.getId(), leaverRow, stayerRow);
    }

    /** チームを組織から外す（チーム−組織の所属行を消す。脱退と関係のない、宛先の経路の変化）。 */
    private void detachTeam(Long teamId) {
        jdbc.update("DELETE FROM team_org_memberships WHERE team_id = ?", teamId);
    }

    private int excludedCount(Long parentId, Long user) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM confirmable_notification_recipients "
                + "WHERE confirmable_notification_id = ? AND user_id = ? AND excluded_at IS NOT NULL",
                Integer.class, parentId, user);
        return n == null ? 0 : n;
    }

    private int unconfirmedCount(Long parentId) {
        Integer n = jdbc.queryForObject("SELECT unconfirmed_count FROM confirmable_notifications WHERE id = ?",
                Integer.class, parentId);
        return n == null ? 0 : n;
    }

    private List<Long> fanout(Long parentId) {
        return recipientSource.nextPage(
                        new FanoutPageRequest(String.valueOf(parentId), 0L, 1_000, false, 0, 1)).stream()
                .map(FanoutRecipient::userId)
                .toList();
    }

    private List<InboxItemRef> inboxRefs(Long user) {
        return inboxAggregationService.getInbox(user, "ALL", null, null, null, 0, 50).items().stream()
                .flatMap(card -> card.groupMembers().stream())
                .toList();
    }

    private int countRows(Long notificationRowId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE id = ?", Integer.class,
                notificationRowId);
        return n == null ? 0 : n;
    }

    private ConfirmableNotificationEntity parent(Kind kind, Long scopeId, Long createdBy) {
        return ConfirmableNotificationEntity.builder()
                .scopeType(kind.entityScope)
                .scopeId(scopeId)
                .title("脱退テスト 確認通知")
                .body("本文")
                .priority(ConfirmableNotificationPriority.NORMAL)
                .status(ConfirmableNotificationStatus.ACTIVE)
                .unconfirmedVisibility(UnconfirmedVisibility.CREATOR_AND_ADMIN)
                .createdBy(createdBy == null ? null : em.getReference(UserEntity.class, createdBy))
                .totalRecipientCount(2)
                .unconfirmedCount(2)
                .build();
    }

    /** 配信と同じ受信者行（2 人分）とベルの通知の行（2 人分）を置く。 */
    private Delivered deliver(Kind kind, Long scopeId, Long leaver, Long stayer) {
        ConfirmableNotificationEntity parent = notificationRepository.save(parent(kind, scopeId, null));
        ConfirmableNotificationRecipientEntity leaverRecipient = recipient(parent, leaver);
        recipient(parent, stayer);
        Long leaverRow = bellRow(kind, scopeId, leaver, parent.getId());
        Long stayerRow = bellRow(kind, scopeId, stayer, parent.getId());
        return new Delivered(parent.getId(), leaverRecipient.getId(), leaverRow, stayerRow);
    }

    /** 指定状態の親と、2 人分の受信者行を置く。 */
    private Long deliverWithStatus(Kind kind, Long scopeId, Long leaver, Long stayer,
            ConfirmableNotificationStatus status) {
        ConfirmableNotificationEntity parent = parent(kind, scopeId, null);
        parent = notificationRepository.save(parent.toBuilder().status(status).build());
        recipient(parent, leaver);
        recipient(parent, stayer);
        return parent.getId();
    }

    /** 指定状態の親と、指定ユーザー 1 人分の受信者行を置く。 */
    private Long deliverTo(Kind kind, Long scopeId, ConfirmableNotificationStatus status, Long user) {
        ConfirmableNotificationEntity parent = notificationRepository.save(parent(kind, scopeId, null).toBuilder()
                .status(status).totalRecipientCount(1).unconfirmedCount(1).build());
        recipient(parent, user);
        return parent.getId();
    }

    /**
     * 受信者行の届いた時刻を {@code minutes} 分前へずらす（脱退より前に届いたことを、秒精度の DATETIME でも
     * 決定的に表すため）。
     */
    private void ageRecipients(List<Long> parentIds, int minutes) {
        for (Long id : parentIds) {
            jdbc.update("UPDATE confirmable_notification_recipients SET created_at = created_at - INTERVAL ? MINUTE "
                    + "WHERE confirmable_notification_id = ?", minutes, id);
        }
    }

    /**
     * 脱退済みの在籍行を、加入時刻（joined_at）と脱退時刻（left_at）ごと {@code minutes} 分前へずらす（脱退の後に届く行と
     * 秒単位で重ならないようにする）。
     *
     * <p>joined_at も同じだけずらすのは、加入 → 脱退 → 再加入を同じ秒で行うと、脱退の行と再加入の行が
     * 本番の一意索引 {@code uq_memberships_history (user_id, scope_type, scope_id, joined_at)} の下ではあり得ない
     * 同じ (user, scope, joined_at) の 2 行になり、同じ JVM で後に走る IT（本番の索引を写して作る
     * {@code RoleChangeMembershipKindIT}）を Duplicate entry で落とすため。left_at だけをずらすと
     * left_at &lt; joined_at という本番では起きない行にもなる。確認通知の判定は在籍の有無と、受信時刻と最終脱退時刻
     * （left_at の最大値）の前後で決まり、joined_at は使わない。left_at と同じだけずらすので前後関係は保たれ、
     * 試験の意味は変わらない。</p>
     */
    private void ageLeave(Long user, Kind kind, Long scopeId, int minutes) {
        jdbc.update("UPDATE memberships SET joined_at = joined_at - INTERVAL ? MINUTE, "
                        + "left_at = left_at - INTERVAL ? MINUTE "
                        + "WHERE user_id = ? AND scope_type = ? AND scope_id = ? AND left_at IS NOT NULL",
                minutes, minutes, user, kind.membershipScope.name(), scopeId);
    }

    private ConfirmableNotificationRecipientEntity recipient(ConfirmableNotificationEntity parent, Long user) {
        return recipient(parent, user, false);
    }

    private ConfirmableNotificationRecipientEntity recipient(ConfirmableNotificationEntity parent, Long user,
            boolean confirmed) {
        ConfirmableNotificationRecipientEntity r = ConfirmableNotificationRecipientEntity.builder()
                .confirmableNotification(parent)
                .user(em.getReference(UserEntity.class, user))
                .confirmToken(UUID.randomUUID().toString())
                .isConfirmed(confirmed)
                .build();
        em.persist(r);
        em.flush();
        return r;
    }

    /** ConfirmableFanoutChunkSink#insertAppNotifications と同じ値の通知の行。 */
    private Long bellRow(Kind kind, Long scopeId, Long user, Long parentId) {
        NotificationEntity row = NotificationEntity.builder()
                .userId(user)
                .organizationId(kind == Kind.ORG ? scopeId : null)
                .notificationType("CONFIRMABLE_NOTIFICATION")
                .priority(NotificationPriority.NORMAL)
                .title("脱退テスト 確認通知")
                .body("本文")
                .sourceType("CONFIRMABLE_NOTIFICATION")
                .sourceId(parentId)
                .scopeType(kind == Kind.ORG ? NotificationScopeType.ORGANIZATION : NotificationScopeType.TEAM)
                .scopeId(scopeId)
                .isRead(false)
                .build();
        em.persist(row);
        em.flush();
        return row.getId();
    }

    private MvcResult perform(Long actor, MockHttpServletRequestBuilder request) throws Exception {
        request.header("Accept-Language", "ja");
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("USER")));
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

    private Long insertScope(Kind kind) {
        String unique = "脱退確認 " + UUID.randomUUID();
        if (kind == Kind.TEAM) {
            jdbc.update("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                    + "created_at, updated_at) VALUES (?, 'PUBLIC', 1, 0, 0, "
                    + "CONCAT('lv-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())", unique);
            return jdbc.queryForObject("SELECT id FROM teams WHERE name = ?", Long.class, unique);
        }
        jdbc.update("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                + "supporter_enabled, version, slug, created_at, updated_at) "
                + "VALUES (?, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                + "CONCAT('lv-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())", unique);
        return jdbc.queryForObject("SELECT id FROM organizations WHERE name = ?", Long.class, unique);
    }

    private Long insertUser(String prefix) {
        String email = prefix + "-" + SEQ.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 8)
                + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(jdbc, email);
        jdbc.update("INSERT INTO users ("
                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                + "is_searchable, handle_searchable, contact_approval_required, "
                + "online_visibility, dm_receive_from, encryption_key_version, "
                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                + "care_notification_enabled, offline_only, created_at, updated_at) "
                + "VALUES (?, ?, '脱退', 'テスト', '脱退', 'ACTIVE', "
                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())",
                emailColumns.ciphertext(), emailColumns.lookup());
        return jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?",
                Long.class, emailColumns.lookup());
    }
}
