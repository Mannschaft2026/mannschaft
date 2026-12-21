package com.mannschaft.app.inbox;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.dto.InboxItemRef;
import com.mannschaft.app.inbox.service.InboxAggregationService;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261002-1602 不具合1（試練 / red 先行）: 統合インボックスでの確認通知の見え方（実 MySQL・実 Bean）。
 *
 * <p>配信（{@code ConfirmableFanoutChunkSink}）は 1 人の受信者に対して、確認通知の受信者行
 * （{@code confirmable_notification_recipients}）と、通知テーブルの行（{@code notifications}・
 * {@code source_type=CONFIRMABLE_NOTIFICATION}・{@code source_id=親id}・{@code action_url=親の actionUrl}）を作る。
 * 本 IT はその 2 行を実際に置き、{@link InboxAggregationService#getInbox} の結果で受け入れ条件を確かめる。</p>
 *
 * <ul>
 *   <li>AC1-1/1-2: actionUrl なしの確認通知は、チーム・組織とも {@code /confirmations/{親id}} へ移る。</li>
 *   <li>AC1-7: actionUrl がある通知は、インボックスでは actionUrl へ移る。</li>
 *   <li>AC1-9: 同じ確認通知（受信者行＋通知行）は 1 枚に畳まれ（groupCount=2）、代表の行のリンクは正しい。</li>
 *   <li>AC1-10: ACTIVE でない（取り消し・期限切れ・完了）確認通知は、確認必須（CONFIRMABLE）として出ない。</li>
 *   <li>AC1-3（インボックス部分）: 確認すると確認必須（CONFIRMABLE）から消え、残るカード（通知の行）は既読になる。</li>
 *   <li>サマリの種類別件数は、種類フィルタと同じく畳んだカードの中の種類で数える。</li>
 * </ul>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("統合インボックスの確認通知（CMP-261002-1602 試練）")
class ConfirmableInboxAggregationIT extends AbstractMySqlIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired private InboxAggregationService aggregationService;
    @Autowired private ConfirmableNotificationRepository notificationRepository;
    @Autowired private ConfirmableNotificationService confirmableNotificationService;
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

    /** 1 件の確認通知の配信結果（親・受信者行・通知行）。 */
    private record Delivered(Long parentId, Long recipientId, Long notificationRowId) {
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-1/1-2/1-9: actionUrl なしの確認通知は 1 枚に畳まれ、代表のリンクは /confirmations/{親id}")
    void actionUrlなしは1枚でリンクは確認画面(Kind kind) {
        Long user = insertUser("inbox-" + kind.name().toLowerCase());
        Long scopeId = insertScope(kind);
        MembershipTestHelper.insertMembership(em, user, kind.membershipScope, scopeId, RoleKind.MEMBER);
        Delivered d = deliver(kind, scopeId, user, ConfirmableNotificationStatus.ACTIVE, null);
        em.flush();
        em.clear();

        List<InboxItemDto> cards = cardsFor(user, d);

        assertThat(cards).as("同じ確認通知（受信者行＋通知行）は 1 枚に畳まれる（現状は名寄せされず 2 行出る）")
                .singleElement().satisfies(card -> {
                    assertThat(card.groupCount()).isEqualTo(2);
                    assertThat(card.groupMembers()).containsExactlyInAnyOrder(
                            new InboxItemRef(InboxSourceType.CONFIRMABLE, d.recipientId()),
                            new InboxItemRef(InboxSourceType.NOTIFICATION, d.notificationRowId()));
                    assertThat(card.actionUrl()).as("代表のリンクは確認画面")
                            .isEqualTo("/confirmations/" + d.parentId());
                });
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-7/1-9: actionUrl がある確認通知は 1 枚に畳まれ、リンクは actionUrl")
    void actionUrlありは1枚でリンクはactionUrl(Kind kind) {
        Long user = insertUser("inbox-url-" + kind.name().toLowerCase());
        Long scopeId = insertScope(kind);
        MembershipTestHelper.insertMembership(em, user, kind.membershipScope, scopeId, RoleKind.MEMBER);
        Delivered d = deliver(kind, scopeId, user, ConfirmableNotificationStatus.ACTIVE, "/teams/1/schedules/9");
        em.flush();
        em.clear();

        assertThat(cardsFor(user, d)).singleElement().satisfies(card -> {
            assertThat(card.groupCount()).isEqualTo(2);
            assertThat(card.actionUrl()).isEqualTo("/teams/1/schedules/9");
        });
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-10: 取り消し・期限切れ・完了の確認通知は、確認必須（CONFIRMABLE）としてインボックスに出ない")
    void ACTIVEでない確認通知は確認必須に出ない(Kind kind) {
        Long user = insertUser("inbox-status-" + kind.name().toLowerCase());
        Long scopeId = insertScope(kind);
        MembershipTestHelper.insertMembership(em, user, kind.membershipScope, scopeId, RoleKind.MEMBER);
        Delivered active = deliver(kind, scopeId, user, ConfirmableNotificationStatus.ACTIVE, null);
        Delivered cancelled = deliver(kind, scopeId, user, ConfirmableNotificationStatus.CANCELLED, null);
        Delivered expired = deliver(kind, scopeId, user, ConfirmableNotificationStatus.EXPIRED, null);
        Delivered completed = deliver(kind, scopeId, user, ConfirmableNotificationStatus.COMPLETED, null);
        em.flush();
        em.clear();

        List<InboxItemRef> confirmableRefs = allRefs(user).stream()
                .filter(ref -> ref.sourceType() == InboxSourceType.CONFIRMABLE)
                .toList();

        assertThat(confirmableRefs).as("ACTIVE の確認通知は確認必須として出る")
                .contains(new InboxItemRef(InboxSourceType.CONFIRMABLE, active.recipientId()));
        assertThat(confirmableRefs).as("ACTIVE でない確認通知は確認必須として出ない")
                .doesNotContain(
                        new InboxItemRef(InboxSourceType.CONFIRMABLE, cancelled.recipientId()),
                        new InboxItemRef(InboxSourceType.CONFIRMABLE, expired.recipientId()),
                        new InboxItemRef(InboxSourceType.CONFIRMABLE, completed.recipientId()));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-3: 確認すると、確認必須（CONFIRMABLE）の行は消え、残るカードは未読でなくなる（リマインドの行も既読）")
    void 確認すると確認必須から消えカードは未読でなくなる(Kind kind) {
        Long user = insertUser("inbox-confirm-" + kind.name().toLowerCase());
        Long scopeId = insertScope(kind);
        MembershipTestHelper.insertMembership(em, user, kind.membershipScope, scopeId, RoleKind.MEMBER);
        Delivered d = deliver(kind, scopeId, user, ConfirmableNotificationStatus.ACTIVE, null);
        // 自動リマインド（ConfirmableNotificationReminderRunner）も同じソースキーで本人に通知の行を作る。
        Long reminderRowId = insertRow(kind, scopeId, user, d.parentId(), "CONFIRMABLE_NOTIFICATION_REMINDER_1");
        // 他人宛ての同じ確認通知の行は触らない。
        Long other = insertUser("inbox-confirm-other-" + kind.name().toLowerCase());
        Long otherRowId = insertRow(kind, scopeId, other, d.parentId(), "CONFIRMABLE_NOTIFICATION");
        em.flush();
        em.clear();
        assertThat(cardsFor(user, d)).as("確認前は未読のカードが 1 枚ある")
                .singleElement().satisfies(card -> assertThat(card.state()).isEqualTo(InboxState.UNREAD));

        confirmableNotificationService.confirm(d.parentId(), user);
        em.flush();
        em.clear();

        assertThat(allRefs(user)).doesNotContain(new InboxItemRef(InboxSourceType.CONFIRMABLE, d.recipientId()));
        assertThat(cardsFor(user, d)).as("確認した通知のカードは、残っていても未読ではない（READ か、消える）")
                .allSatisfy(card -> assertThat(card.state()).isNotEqualTo(InboxState.UNREAD));
        assertThat(isRead(d.notificationRowId())).as("配信の通知行は既読").isTrue();
        assertThat(isRead(reminderRowId)).as("リマインドの通知行も既読").isTrue();
        assertThat(isRead(otherRowId)).as("他人宛ての行は既読にしない").isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("AC1-3 境界: 送信者向けの未確認アラートは、本人が受信者を兼ねて確認しても既読にしない")
    void 確認しても送信者向けアラートは既読にしない(Kind kind) {
        Long user = insertUser("inbox-confirm-sender-" + kind.name().toLowerCase());
        Long scopeId = insertScope(kind);
        MembershipTestHelper.insertMembership(em, user, kind.membershipScope, scopeId, RoleKind.MEMBER);
        Delivered d = deliver(kind, scopeId, user, ConfirmableNotificationStatus.ACTIVE, null);
        Long senderAlertRowId = insertRow(kind, scopeId, user, d.parentId(), "CONFIRMABLE_NOTIFICATION_SENDER_ALERT");
        em.flush();
        em.clear();

        confirmableNotificationService.confirm(d.parentId(), user);
        em.flush();
        em.clear();

        assertThat(isRead(d.notificationRowId())).isTrue();
        assertThat(isRead(senderAlertRowId)).as("送信者への別の知らせは残す").isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kind.class)
    @DisplayName("サマリの種類別件数は、一覧の種類フィルタと同じく、畳んだカードの中の種類で数える")
    void サマリの種類別件数は種類フィルタの件数と一致する(Kind kind) {
        Long user = insertUser("inbox-summary-" + kind.name().toLowerCase());
        Long scopeId = insertScope(kind);
        MembershipTestHelper.insertMembership(em, user, kind.membershipScope, scopeId, RoleKind.MEMBER);
        // actionUrl があると代表は通知行（NOTIFICATION）になりやすい。代表の種類だけで数えると CONFIRMABLE が 0 になる。
        deliver(kind, scopeId, user, ConfirmableNotificationStatus.ACTIVE, "/teams/1/schedules/9");
        deliver(kind, scopeId, user, ConfirmableNotificationStatus.ACTIVE, null);
        em.flush();
        em.clear();

        Map<String, Long> bySourceType = aggregationService.getSummary(user).bySourceType();
        for (InboxSourceType type : List.of(InboxSourceType.CONFIRMABLE, InboxSourceType.NOTIFICATION)) {
            long filtered = aggregationService.getInbox(user, "ALL", null, List.of(type), null, 0, 50)
                    .totalEstimated();
            assertThat(bySourceType.getOrDefault(type.name(), 0L))
                    .as("%s の件数はフィルタの件数と一致する", type).isEqualTo(filtered);
        }
        assertThat(bySourceType.get(InboxSourceType.CONFIRMABLE.name())).isEqualTo(2L);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 受信者行または通知行のどちらかを含むカード（＝この確認通知を表すカード）。 */
    private List<InboxItemDto> cardsFor(Long user, Delivered d) {
        InboxItemRef recipientRef = new InboxItemRef(InboxSourceType.CONFIRMABLE, d.recipientId());
        InboxItemRef rowRef = new InboxItemRef(InboxSourceType.NOTIFICATION, d.notificationRowId());
        return aggregationService.getInbox(user, "ALL", null, null, null, 0, 50).items().stream()
                .filter(card -> card.groupMembers().contains(recipientRef) || card.groupMembers().contains(rowRef))
                .toList();
    }

    private List<InboxItemRef> allRefs(Long user) {
        return aggregationService.getInbox(user, "ALL", null, null, null, 0, 50).items().stream()
                .flatMap(card -> card.groupMembers().stream())
                .toList();
    }

    /** 配信と同じ 2 行（受信者行・通知行）を置く。 */
    private Delivered deliver(Kind kind, Long scopeId, Long user, ConfirmableNotificationStatus status,
            String actionUrl) {
        ConfirmableNotificationEntity parent = notificationRepository.save(ConfirmableNotificationEntity.builder()
                .scopeType(kind.entityScope)
                .scopeId(scopeId)
                .title("インボックス 確認通知 " + status)
                .body("本文")
                .priority(ConfirmableNotificationPriority.NORMAL)
                .status(status)
                .actionUrl(actionUrl)
                .unconfirmedVisibility(UnconfirmedVisibility.CREATOR_AND_ADMIN)
                .totalRecipientCount(1)
                .build());
        ConfirmableNotificationRecipientEntity recipient = ConfirmableNotificationRecipientEntity.builder()
                .confirmableNotification(parent)
                .user(em.getReference(UserEntity.class, user))
                .confirmToken(UUID.randomUUID().toString())
                .isConfirmed(false)
                .build();
        em.persist(recipient);
        em.flush();

        // ConfirmableFanoutChunkSink#insertAppNotifications と同じ値で通知行を置く（フィクスチャの投入であり、
        // AFTER_COMMIT の配送結果を観測するものではない）。
        NotificationEntity row = NotificationEntity.builder()
                .userId(user)
                .organizationId(kind == Kind.ORG ? scopeId : null)
                .notificationType("CONFIRMABLE_NOTIFICATION")
                .priority(NotificationPriority.NORMAL)
                .title(parent.getTitle())
                .body("本文")
                .sourceType("CONFIRMABLE_NOTIFICATION")
                .sourceId(parent.getId())
                .scopeType(kind == Kind.ORG ? NotificationScopeType.ORGANIZATION : NotificationScopeType.TEAM)
                .scopeId(scopeId)
                .actionUrl(actionUrl)
                .isRead(false)
                .build();
        em.persist(row);
        em.flush();
        return new Delivered(parent.getId(), recipient.getId(), row.getId());
    }

    /** 同じ確認通知のソースキーで通知の行を 1 つ置く（リマインド・送信者アラート・他人宛ての再現用）。 */
    private Long insertRow(Kind kind, Long scopeId, Long user, Long parentId, String notificationType) {
        NotificationEntity row = NotificationEntity.builder()
                .userId(user)
                .organizationId(kind == Kind.ORG ? scopeId : null)
                .notificationType(notificationType)
                .priority(NotificationPriority.NORMAL)
                .title("インボックス 確認通知 " + notificationType)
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

    private boolean isRead(Long notificationRowId) {
        Object value = em.createNativeQuery("SELECT is_read FROM notifications WHERE id = :id")
                .setParameter("id", notificationRowId).getSingleResult();
        return value instanceof Boolean b ? b : ((Number) value).intValue() == 1;
    }

    private Long insertScope(Kind kind) {
        String unique = "インボックス確認 " + UUID.randomUUID();
        if (kind == Kind.TEAM) {
            em.createNativeQuery(
                            "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                    + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                    + "CONCAT('ibx-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())")
                    .setParameter("name", unique).executeUpdate();
            return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                    .setParameter("name", unique).getSingleResult()).longValue();
        }
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('ibx-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())")
                .setParameter("name", unique).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", unique).getSingleResult()).longValue();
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
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'インボックス', 'テスト', 'インボックス', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
