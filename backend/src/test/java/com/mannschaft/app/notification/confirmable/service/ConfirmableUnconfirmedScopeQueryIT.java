package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261002-1602 不具合2（試練 / red 先行）: 確認通知の側の「未確認」クエリ（要対応の材料）の実 MySQL IT。
 *
 * <p>正本: 陣立て書 PR1「要対応」— 確認通知の側に {@code findUnconfirmedScopeIds} と
 * {@code getUnconfirmedForUserInScope} を足す。投影で取り、COUNT で数える。件数はスコープごとに 3 件まで、
 * 締切の近い順（締切なしは最後）。</p>
 *
 * <ul>
 *   <li>AC2-1/2-2/2-3: 本人宛て・ACTIVE・未確認・未除外の確認通知があるチーム・組織が候補になり、件数とアイテムが返る。</li>
 *   <li>AC2-5: 他人宛て・除外・取り消し・期限切れ・完了・確認済みは数えない・出さない。</li>
 *   <li>AC2-6: スコープ種別と ID の両方で絞る（同じ数値 ID の別種別スコープを混ぜない）。</li>
 * </ul>
 *
 * <p>候補投影は「所属集合の中の候補」であり認可を代替しない（所属の絞り込みは呼び出し側）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("確認通知の未確認クエリ（要対応の材料・CMP-261002-1602 試練）")
class ConfirmableUnconfirmedScopeQueryIT extends AbstractMySqlIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired private ConfirmableNotificationQueryService queryService;
    @Autowired private ConfirmableNotificationRepository notificationRepository;
    @PersistenceContext private EntityManager em;

    private Long user;
    private Long other;
    private Long teamA;       // 未確認あり（5 件・締切バラバラ）＋除外対象の雑多な行
    private Long teamB;       // 雑多な行（除外・取り消し・期限切れ・完了・確認済み・他人宛て）だけ
    private Long orgA;        // 未確認あり（1 件）
    private Long orgSameAsTeamB; // teamB と同じ数値 ID の ORGANIZATION スコープ（未確認 1 件）
    private final LocalDateTime now = LocalDateTime.now().withNano(0);

    private Long d1;   // teamA 締切 +1 日
    private Long d2;   // teamA 締切 +2 日
    private Long d3;   // teamA 締切 +3 日
    private Long d5;   // teamA 締切 +5 日
    private Long dNone; // teamA 締切なし

    @BeforeEach
    void setUp() {
        user = insertUser("uq-user");
        other = insertUser("uq-other");
        teamA = insertTeam();
        teamB = insertTeam();
        // teams と organizations は採番が独立しているため、orgA が teamB と同じ数値 ID になりうる。
        // そうなると「orgA」と「teamB と同じ数値 ID の組織スコープ」が同じスコープになり、AC2-2 の 2 スコープを区別できない。
        do {
            orgA = insertOrganization();
        } while (orgA.equals(teamB));
        orgSameAsTeamB = teamB; // 種別違いの同一数値 ID（scope_id は種別をまたいで重なりうる）

        // teamA: 本人宛て・ACTIVE・未確認・未除外が 5 件（締切 +3, +1, なし, +2, +5 の順に作る）
        d3 = notif(ScopeType.TEAM, teamA, ConfirmableNotificationStatus.ACTIVE, now.plusDays(3));
        d1 = notif(ScopeType.TEAM, teamA, ConfirmableNotificationStatus.ACTIVE, now.plusDays(1));
        dNone = notif(ScopeType.TEAM, teamA, ConfirmableNotificationStatus.ACTIVE, null);
        d2 = notif(ScopeType.TEAM, teamA, ConfirmableNotificationStatus.ACTIVE, now.plusDays(2));
        d5 = notif(ScopeType.TEAM, teamA, ConfirmableNotificationStatus.ACTIVE, now.plusDays(5));
        for (Long n : List.of(d3, d1, dNone, d2, d5)) {
            recipient(n, user, false, false);
        }
        noise(ScopeType.TEAM, teamA);

        // teamB: 数えてはいけない行だけ
        noise(ScopeType.TEAM, teamB);

        // orgA: 1 件
        Long o1 = notif(ScopeType.ORGANIZATION, orgA, ConfirmableNotificationStatus.ACTIVE, now.plusDays(4));
        recipient(o1, user, false, false);

        // teamB と同じ数値 ID の ORGANIZATION スコープに 1 件（TEAM の問い合わせに混ざってはいけない）
        Long cross = notif(ScopeType.ORGANIZATION, orgSameAsTeamB, ConfirmableNotificationStatus.ACTIVE, null);
        recipient(cross, user, false, false);

        em.flush();
        em.clear();
    }

    /** 数えてはいけない行: 除外・取り消し・期限切れ・完了・確認済み・他人宛て。 */
    private void noise(ScopeType type, Long scopeId) {
        Long excluded = notif(type, scopeId, ConfirmableNotificationStatus.ACTIVE, null);
        recipient(excluded, user, false, true);
        Long cancelled = notif(type, scopeId, ConfirmableNotificationStatus.CANCELLED, null);
        recipient(cancelled, user, false, false);
        Long expired = notif(type, scopeId, ConfirmableNotificationStatus.EXPIRED, null);
        recipient(expired, user, false, false);
        Long completed = notif(type, scopeId, ConfirmableNotificationStatus.COMPLETED, null);
        recipient(completed, user, false, false);
        Long confirmed = notif(type, scopeId, ConfirmableNotificationStatus.ACTIVE, null);
        recipient(confirmed, user, true, false);
        Long othersOnly = notif(type, scopeId, ConfirmableNotificationStatus.ACTIVE, null);
        recipient(othersOnly, other, false, false);
    }

    @Test
    @DisplayName("AC2-1/2-3/2-5/2-6: TEAM の候補は未確認があるチームだけ（雑多な行しかないチーム・同じ数値IDの組織は入らない）")
    void findUnconfirmedScopeIds_team() {
        List<Long> ids = queryService.findUnconfirmedScopeIds("TEAM", List.of(teamA, teamB), user);
        assertThat(ids).containsExactly(teamA);
    }

    @Test
    @DisplayName("AC2-2: ORGANIZATION の候補も同じく求まる（種別ごとに絞る）")
    void findUnconfirmedScopeIds_organization() {
        List<Long> ids = queryService.findUnconfirmedScopeIds("ORGANIZATION", List.of(orgA, orgSameAsTeamB), user);
        assertThat(ids).containsExactlyInAnyOrder(orgA, orgSameAsTeamB);
    }

    @Test
    @DisplayName("AC2-5: 他人の候補には本人宛ての行が混ざらない")
    void findUnconfirmedScopeIds_otherUser() {
        // teamA・teamB の雑多な行には other 宛ての ACTIVE・未確認（othersOnly）があるため、本人宛ての行だけがある
        // スコープ（orgA）で確かめる。
        assertThat(queryService.findUnconfirmedScopeIds("ORGANIZATION", List.of(orgA), other))
                .as("本人宛ての行しかない組織は、other の候補に入らない").isEmpty();
        assertThat(queryService.findUnconfirmedScopeIds("TEAM", List.of(teamB), other))
                .as("他人宛ての ACTIVE・未確認は other の候補には入る").containsExactly(teamB);
    }

    @Test
    @DisplayName("空の候補集合は空を返す")
    void findUnconfirmedScopeIds_empty() {
        assertThat(queryService.findUnconfirmedScopeIds("TEAM", List.of(), user)).isEmpty();
    }

    @Test
    @DisplayName("AC2-1/2-5: 件数は COUNT で 5 件、アイテムは締切の近い順に 3 件（締切なしは最後）")
    void getUnconfirmedForUserInScope_countAndOrder() {
        ConfirmableNotificationQueryService.UnconfirmedConfirmables result =
                queryService.getUnconfirmedForUserInScope("TEAM", teamA, user, 3);

        assertThat(result.unconfirmedCount()).isEqualTo(5);
        assertThat(result.items()).extracting(ConfirmableNotificationQueryService.UnconfirmedConfirmableItem::id)
                .containsExactly(d1, d2, d3);
        assertThat(result.items().get(0)).satisfies(item -> {
            assertThat(item.title()).isEqualTo("未確認クエリ " + ConfirmableNotificationStatus.ACTIVE);
            assertThat(item.priority()).isEqualTo(ConfirmableNotificationPriority.HIGH);
            // 締切はエンティティの壁時計（基準ゾーン Asia/Tokyo）を瞬間（OffsetDateTime）にしたもの。
            assertThat(item.deadlineAt().toInstant()).isEqualTo(now.plusDays(1)
                    .atZone(com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant());
            assertThat(item.createdAt()).isNotNull();
        });
    }

    @Test
    @DisplayName("締切なしは最後（limit を広げると +5 日の次に締切なしが来る）")
    void getUnconfirmedForUserInScope_nullDeadlineLast() {
        ConfirmableNotificationQueryService.UnconfirmedConfirmables result =
                queryService.getUnconfirmedForUserInScope("TEAM", teamA, user, 10);

        assertThat(result.items()).extracting(ConfirmableNotificationQueryService.UnconfirmedConfirmableItem::id)
                .containsExactly(d1, d2, d3, d5, dNone);
    }

    @Test
    @DisplayName("AC2-5: 除外・取り消し・期限切れ・完了・確認済み・他人宛てしかないチームは 0 件")
    void getUnconfirmedForUserInScope_noiseOnly() {
        ConfirmableNotificationQueryService.UnconfirmedConfirmables result =
                queryService.getUnconfirmedForUserInScope("TEAM", teamB, user, 3);

        assertThat(result.unconfirmedCount()).isZero();
        assertThat(result.items()).isEmpty();
    }

    @Test
    @DisplayName("AC2-2/2-6: 組織の問い合わせは組織の行だけ（同じ数値 ID のチームの行は混ざらない）")
    void getUnconfirmedForUserInScope_organizationDoesNotMixTeam() {
        ConfirmableNotificationQueryService.UnconfirmedConfirmables result =
                queryService.getUnconfirmedForUserInScope("ORGANIZATION", orgSameAsTeamB, user, 3);

        assertThat(result.unconfirmedCount()).isEqualTo(1);
        assertThat(result.items()).hasSize(1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private Long notif(ScopeType type, Long scopeId, ConfirmableNotificationStatus status, LocalDateTime deadline) {
        return notificationRepository.save(ConfirmableNotificationEntity.builder()
                .scopeType(type)
                .scopeId(scopeId)
                .title("未確認クエリ " + status)
                .body("本文")
                .priority(ConfirmableNotificationPriority.HIGH)
                .status(status)
                .deadlineAt(deadline)
                .unconfirmedVisibility(UnconfirmedVisibility.CREATOR_AND_ADMIN)
                .totalRecipientCount(0)
                .build()).getId();
    }

    private void recipient(Long notificationId, Long userId, boolean confirmed, boolean excluded) {
        em.persist(ConfirmableNotificationRecipientEntity.builder()
                .confirmableNotification(em.getReference(ConfirmableNotificationEntity.class, notificationId))
                .user(em.getReference(UserEntity.class, userId))
                .confirmToken(UUID.randomUUID().toString())
                .isConfirmed(confirmed)
                .confirmedAt(confirmed ? LocalDateTime.now() : null)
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
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, '未確認', 'テスト', '未確認クエリ', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam() {
        String unique = "未確認クエリ チーム " + UUID.randomUUID();
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('uq-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())")
                .setParameter("name", unique).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", unique).getSingleResult()).longValue();
    }

    private Long insertOrganization() {
        String unique = "未確認クエリ 組織 " + UUID.randomUUID();
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('uq-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())")
                .setParameter("name", unique).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", unique).getSingleResult()).longValue();
    }
}
