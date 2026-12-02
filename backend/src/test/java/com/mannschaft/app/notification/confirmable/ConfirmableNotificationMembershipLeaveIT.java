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
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("AC1-11: 取り消し・期限切れの確認通知も、脱退前は 200、脱退後は不在と同じ 404。所属し続ける人は 200 のまま")
    void 取り消しと期限切れも脱退後は404(Kind kind) throws Exception {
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
            return List.of(cancelled, expired);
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

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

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

    private ConfirmableNotificationRecipientEntity recipient(ConfirmableNotificationEntity parent, Long user) {
        ConfirmableNotificationRecipientEntity r = ConfirmableNotificationRecipientEntity.builder()
                .confirmableNotification(parent)
                .user(em.getReference(UserEntity.class, user))
                .confirmToken(UUID.randomUUID().toString())
                .isConfirmed(false)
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
        jdbc.update("INSERT INTO users ("
                + "email, last_name, first_name, display_name, status, "
                + "is_searchable, handle_searchable, contact_approval_required, "
                + "online_visibility, dm_receive_from, encryption_key_version, "
                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                + "care_notification_enabled, offline_only, created_at, updated_at) "
                + "VALUES (?, '脱退', 'テスト', '脱退', 'ACTIVE', "
                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())", email);
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }
}
