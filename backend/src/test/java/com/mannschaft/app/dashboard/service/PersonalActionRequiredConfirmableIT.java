package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.dashboard.dto.ActionRequiredSummaryResponse;
import com.mannschaft.app.dashboard.dto.PersonalActionRequiredResponse;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.schedule.AttendanceStatus;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleAttendanceEntity;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261002-1602 不具合2（試練 / red 先行）: 「要対応」（個人横断 {@link PersonalActionRequiredService}・
 * スコープ別 {@link ScopeActionRequiredFacade}）に確認通知が出ることの実 MySQL IT。
 *
 * <p>ファサードは {@code CompletableFuture} で別スレッドから読むため、フィクスチャは独立 commit し、
 * {@link AfterEach} で今回作った行だけを消す（{@code PersonalActionRequiredBatchQueryIT} と同じ流儀）。
 * MEMBER は memberships 経由で作り、roles / user_roles には書かない。</p>
 *
 * <ul>
 *   <li>AC2-1/2-2: チーム・組織の未確認の確認通知が、個人横断に {@code item_type=CONFIRMABLE} で出る。</li>
 *   <li>AC2-3: 確認通知しかないスコープでも出る（候補の絞り込みで落ちない）。件数はスコープごとに 3 件まで・締切の近い順。</li>
 *   <li>AC2-4（BE 部分）: 確認すると消え、件数（スコープ別の confirmable・合計）も減る。</li>
 *   <li>AC2-5: 他人宛て・除外・取り消し・期限切れ・確認済みは出ない。</li>
 *   <li>AC2-6: 非所属（他テナント）のスコープの確認通知は、受信者行があっても出ない。</li>
 *   <li>AC2-8: 既存の出席確認は後退しない（同じスコープで並んで出る）。</li>
 *   <li>AC2-9（BE 部分）: スコープ別の集計（パネルのウィジェット・バッジの元）に confirmable と合計が載る。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("要対応に確認通知が出る（CMP-261002-1602 試練）")
class PersonalActionRequiredConfirmableIT extends AbstractMySqlIntegrationTest {

    @PersistenceContext private EntityManager em;
    @Autowired private PersonalActionRequiredService personalService;
    @Autowired private ScopeActionRequiredFacade scopeFacade;
    @Autowired private PlatformTransactionManager txManager;

    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> teamIds = new ArrayList<>();
    private final List<Long> orgIds = new ArrayList<>();
    private final List<Long> notificationIds = new ArrayList<>();
    private final List<Long> scheduleIds = new ArrayList<>();

    private Long user;
    private Long other;
    private Long teamA;      // 確認通知 1 件 + 出席確認 1 件 + 出してはいけない行
    private Long orgA;       // 確認通知 1 件
    private Long teamOnly;   // 確認通知だけ 5 件（締切バラバラ）
    private Long teamX;      // 非所属（other だけが所属）。user の受信者行はある
    private Long orgX;       // 非所属の組織。user の受信者行はある

    private Long nTeamA;
    private Long nOrgA;
    private Long nX;
    private Long nOrgX;
    private Long attendanceScheduleId;
    private final List<Long> noiseIds = new ArrayList<>();
    private Long d1;
    private Long d2;
    private Long d3;
    private final LocalDateTime now = LocalDateTime.now().withNano(0);

    @BeforeEach
    void 独立commitでフィクスチャを置く() {
        tx(() -> {
            user = insertUser("ar-user");
            other = insertUser("ar-other");
            teamA = team();
            orgA = org();
            teamOnly = team();
            teamX = team();
            orgX = org();
            member(user, ScopeType.TEAM, teamA);
            member(user, ScopeType.ORGANIZATION, orgA);
            member(user, ScopeType.TEAM, teamOnly);
            member(other, ScopeType.TEAM, teamA);
            member(other, ScopeType.TEAM, teamX);
            member(other, ScopeType.ORGANIZATION, orgX);

            nTeamA = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamA,
                    ConfirmableNotificationStatus.ACTIVE, now.plusDays(7));
            recipient(nTeamA, user, false, false);
            nOrgA = notif(com.mannschaft.app.membership.ScopeType.ORGANIZATION, orgA,
                    ConfirmableNotificationStatus.ACTIVE, null);
            recipient(nOrgA, user, false, false);

            // 出してはいけない行（teamA）
            Long cancelled = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamA,
                    ConfirmableNotificationStatus.CANCELLED, null);
            recipient(cancelled, user, false, false);
            Long expired = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamA,
                    ConfirmableNotificationStatus.EXPIRED, null);
            recipient(expired, user, false, false);
            Long confirmed = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamA,
                    ConfirmableNotificationStatus.ACTIVE, null);
            recipient(confirmed, user, true, false);
            Long excluded = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamA,
                    ConfirmableNotificationStatus.ACTIVE, null);
            recipient(excluded, user, false, true);
            Long othersOnly = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamA,
                    ConfirmableNotificationStatus.ACTIVE, null);
            recipient(othersOnly, other, false, false);
            noiseIds.addAll(List.of(cancelled, expired, confirmed, excluded, othersOnly));

            // 確認通知だけのチーム（締切 +3, +1, なし, +2, +5）
            Long n3 = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamOnly,
                    ConfirmableNotificationStatus.ACTIVE, now.plusDays(3));
            Long n1 = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamOnly,
                    ConfirmableNotificationStatus.ACTIVE, now.plusDays(1));
            Long nNone = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamOnly,
                    ConfirmableNotificationStatus.ACTIVE, null);
            Long n2 = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamOnly,
                    ConfirmableNotificationStatus.ACTIVE, now.plusDays(2));
            Long n5 = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamOnly,
                    ConfirmableNotificationStatus.ACTIVE, now.plusDays(5));
            for (Long n : List.of(n3, n1, nNone, n2, n5)) {
                recipient(n, user, false, false);
            }
            d1 = n1;
            d2 = n2;
            d3 = n3;

            // 非所属スコープ（他テナント）の受信者行（例: 脱退前に配信された）
            nX = notif(com.mannschaft.app.membership.ScopeType.TEAM, teamX, ConfirmableNotificationStatus.ACTIVE, null);
            recipient(nX, user, false, false);
            nOrgX = notif(com.mannschaft.app.membership.ScopeType.ORGANIZATION, orgX,
                    ConfirmableNotificationStatus.ACTIVE, null);
            recipient(nOrgX, user, false, false);

            // 既存区分の非後退: teamA に未回答の出席確認 1 件
            attendanceScheduleId = pendingAttendance(teamA, user);
        });
    }

    @AfterEach
    void 今回作った行だけを消す() {
        tx(() -> {
            for (Long id : notificationIds) {
                em.createNativeQuery("DELETE FROM confirmable_notification_recipients WHERE confirmable_notification_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM confirmable_notifications WHERE id = :id")
                        .setParameter("id", id).executeUpdate();
            }
            for (Long id : scheduleIds) {
                em.createNativeQuery("DELETE FROM schedule_attendances WHERE schedule_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM schedules WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : userIds) {
                em.createNativeQuery("DELETE FROM memberships WHERE user_id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : teamIds) {
                em.createNativeQuery("DELETE FROM teams WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : orgIds) {
                em.createNativeQuery("DELETE FROM organizations WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : userIds) {
                em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", id).executeUpdate();
            }
        });
    }

    @Test
    @DisplayName("AC2-1/2-2/2-3/2-5/2-6/2-8: 個人横断にチーム・組織・確認通知だけのチームの確認通知が出て、出してはいけない行は出ない")
    void 個人横断に確認通知が出る() {
        PersonalActionRequiredResponse response = personalService.getPersonalActionRequired(user);

        List<PersonalActionRequiredResponse.ActionItem> confirmables = response.items().stream()
                .filter(item -> "CONFIRMABLE".equals(item.itemType())).toList();

        assertThat(confirmables).filteredOn(item -> teamA.equals(item.scopeId()) && "TEAM".equals(item.scopeType()))
                .as("AC2-1: チームの未確認の確認通知が出る")
                .extracting(PersonalActionRequiredResponse.ActionItem::itemId)
                .containsExactly(String.valueOf(nTeamA));
        assertThat(confirmables)
                .filteredOn(item -> orgA.equals(item.scopeId()) && "ORGANIZATION".equals(item.scopeType()))
                .as("AC2-2: 組織の未確認の確認通知が出る")
                .extracting(PersonalActionRequiredResponse.ActionItem::itemId)
                .containsExactly(String.valueOf(nOrgA));
        assertThat(confirmables).filteredOn(item -> teamOnly.equals(item.scopeId()) && "TEAM".equals(item.scopeType()))
                .as("AC2-3: 確認通知しかないチームでも出る（3 件まで・締切の近い順）")
                .extracting(PersonalActionRequiredResponse.ActionItem::itemId)
                .containsExactly(String.valueOf(d1), String.valueOf(d2), String.valueOf(d3));

        List<String> allIds = confirmables.stream().map(PersonalActionRequiredResponse.ActionItem::itemId).toList();
        assertThat(allIds).as("AC2-5: 取り消し・期限切れ・確認済み・除外・他人宛ては出ない")
                .doesNotContainAnyElementsOf(noiseIds.stream().map(String::valueOf).toList());
        assertThat(allIds).as("AC2-6: 非所属スコープの確認通知は出ない")
                .doesNotContain(String.valueOf(nX), String.valueOf(nOrgX));
        assertThat(response.items()).as("AC2-6: 非所属スコープのアイテムは一切出ない")
                .noneMatch(item -> (teamX.equals(item.scopeId()) && "TEAM".equals(item.scopeType()))
                        || (orgX.equals(item.scopeId()) && "ORGANIZATION".equals(item.scopeType())));

        assertThat(response.items())
                .filteredOn(item -> "ATTENDANCE".equals(item.itemType()) && teamA.equals(item.scopeId()))
                .as("AC2-8: 既存の出席確認は後退しない")
                .extracting(PersonalActionRequiredResponse.ActionItem::itemId)
                .containsExactly(String.valueOf(attendanceScheduleId));
    }

    @Test
    @DisplayName("AC2-3/2-9: スコープ別の集計（パネル・バッジの元）に confirmable の件数・アイテム・合計が載る")
    void スコープ別集計に確認通知が載る() {
        ActionRequiredSummaryResponse onlyConfirmable = scopeFacade.getActionRequired(user, "TEAM", teamOnly);
        assertThat(onlyConfirmable.confirmable()).as("confirmable 区分が載ること").isNotNull();
        assertThat(onlyConfirmable.confirmable().unconfirmedCount()).isEqualTo(5);
        assertThat(onlyConfirmable.confirmable().items()).extracting(ActionRequiredSummaryResponse.ConfirmableItem::id)
                .containsExactly(d1, d2, d3);
        assertThat(onlyConfirmable.totalActionCount()).isEqualTo(5);

        ActionRequiredSummaryResponse mixed = scopeFacade.getActionRequired(user, "TEAM", teamA);
        assertThat(mixed.confirmable()).isNotNull();
        assertThat(mixed.confirmable().unconfirmedCount()).isEqualTo(1);
        assertThat(mixed.attendance().unansweredCount()).as("AC2-8").isEqualTo(1);
        assertThat(mixed.totalActionCount()).as("確認通知 1 + 出席確認 1").isEqualTo(2);

        ActionRequiredSummaryResponse organization = scopeFacade.getActionRequired(user, "ORGANIZATION", orgA);
        assertThat(organization.confirmable()).isNotNull();
        assertThat(organization.confirmable().unconfirmedCount()).isEqualTo(1);
        assertThat(organization.totalActionCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC2-4: 確認すると要対応から消え、スコープ別の件数と合計も減る")
    void 確認すると消えて件数が減る() {
        tx(() -> em.createNativeQuery("UPDATE confirmable_notification_recipients "
                        + "SET is_confirmed = 1, confirmed_at = UTC_TIMESTAMP(), confirmed_via = 'APP' "
                        + "WHERE confirmable_notification_id = :id AND user_id = :uid")
                .setParameter("id", nTeamA).setParameter("uid", user).executeUpdate());

        PersonalActionRequiredResponse response = personalService.getPersonalActionRequired(user);
        assertThat(response.items()).as("確認済みは出ない")
                .noneMatch(item -> "CONFIRMABLE".equals(item.itemType())
                        && String.valueOf(nTeamA).equals(item.itemId()));
        assertThat(response.items()).as("ほかの確認通知は残る（消しすぎない）")
                .anyMatch(item -> "CONFIRMABLE".equals(item.itemType())
                        && String.valueOf(nOrgA).equals(item.itemId()));

        ActionRequiredSummaryResponse mixed = scopeFacade.getActionRequired(user, "TEAM", teamA);
        assertThat(mixed.confirmable()).isNotNull();
        assertThat(mixed.confirmable().unconfirmedCount()).isZero();
        assertThat(mixed.totalActionCount()).as("出席確認 1 だけが残る").isEqualTo(1);
    }

    @Test
    @DisplayName("AC2-6: 非所属スコープのスコープ別集計は入口で拒否される（受信者行があっても漏れない）")
    void 非所属スコープは拒否() {
        assertThatThrownBy(() -> scopeFacade.getActionRequired(user, "TEAM", teamX))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> scopeFacade.getActionRequired(user, "ORGANIZATION", orgX))
                .isInstanceOf(BusinessException.class);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void tx(Runnable action) {
        new TransactionTemplate(txManager).executeWithoutResult(status -> action.run());
    }

    private Long insertUser(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 12) + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, '要対応', 'テスト', '要対応テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        Long id = MembershipTestHelper.findUserIdByEmail(em, email);
        userIds.add(id);
        return id;
    }

    private Long team() {
        TeamEntity team = TeamEntity.builder().slug("ar-cfm-" + UUID.randomUUID().toString().substring(0, 12))
                .name("要対応確認チーム").visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(false).build();
        em.persist(team);
        em.flush();
        teamIds.add(team.getId());
        return team.getId();
    }

    private Long org() {
        OrganizationEntity org = OrganizationEntity.builder()
                .slug("ar-cfm-" + UUID.randomUUID().toString().substring(0, 12))
                .name("要対応確認組織").orgType(OrganizationEntity.OrgType.OTHER)
                .visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(false).build();
        em.persist(org);
        em.flush();
        orgIds.add(org.getId());
        return org.getId();
    }

    private void member(Long userId, ScopeType type, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, type, scopeId, RoleKind.MEMBER);
    }

    private Long notif(com.mannschaft.app.membership.ScopeType type, Long scopeId,
            ConfirmableNotificationStatus status, LocalDateTime deadline) {
        ConfirmableNotificationEntity entity = ConfirmableNotificationEntity.builder()
                .scopeType(type)
                .scopeId(scopeId)
                .title("要対応 確認通知 " + status)
                .body("本文")
                .priority(ConfirmableNotificationPriority.NORMAL)
                .status(status)
                .deadlineAt(deadline)
                .unconfirmedVisibility(UnconfirmedVisibility.CREATOR_AND_ADMIN)
                .totalRecipientCount(0)
                .build();
        em.persist(entity);
        em.flush();
        notificationIds.add(entity.getId());
        return entity.getId();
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
        em.flush();
    }

    private Long pendingAttendance(Long teamId, Long userId) {
        ScheduleEntity schedule = ScheduleEntity.builder().teamId(teamId)
                .title("未回答の予定").startAt(LocalDateTime.now().plusDays(30)).eventType(EventType.EVENT)
                .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(MinViewRole.MEMBER_PLUS)
                .status(ScheduleStatus.SCHEDULED).createdBy(userId).attendanceRequired(true).build();
        em.persist(schedule);
        em.flush();
        scheduleIds.add(schedule.getId());
        em.persist(ScheduleAttendanceEntity.builder().scheduleId(schedule.getId()).userId(userId)
                .status(AttendanceStatus.UNDECIDED).build());
        em.flush();
        return schedule.getId();
    }
}
