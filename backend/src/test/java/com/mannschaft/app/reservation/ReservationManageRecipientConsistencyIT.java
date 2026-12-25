package com.mannschaft.app.reservation;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.reservation.service.ReservationManageAccessGate;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261225-0240 試練（AC-7）: 予約管理の門と、予約通知・テンプレ警告の宛先が<b>同じ人</b>を指すことの総当たり（実 MySQL）。
 *
 * <p>どの人の組み合わせでも {@code canManage(u, t)} ⇔
 * {@code u ∈ ScopeContentAccessGate#listActiveTeamAdminRecipients(t, MANAGE_RESERVATIONS)} が成り立つ。
 * 予約通知（{@code ReservationAdminNotificationEventListener}）とテンプレ警告（{@code ReservationGenerationStaffGuard}）の宛先は
 * この基準で決まる（宛先に入る人は管理画面を開けて、管理画面を開ける人には通知が届く）。</p>
 *
 * <p>役割 × 状態は {@code ReservationStaffMatrixIT} と同じ作り方（在籍の脱退・アーカイブ、利用者の凍結・退会手続き中・論理削除）。
 * 期待値は「ADMIN か、当該チームの権限グループで MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN」かつ「状態が ACTIVE」。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261225-0240 予約管理の門と通知の宛先の一致（役割 × 状態）")
class ReservationManageRecipientConsistencyIT extends AbstractMySqlIntegrationTest {

    private static final String MANAGE_RESERVATIONS = "MANAGE_RESERVATIONS";

    /** 役割と、管理者として期待するか。 */
    enum Role {
        ADMIN(true, true),
        DEPUTY_WITH_PERMISSION(true, true),
        DEPUTY_WITHOUT_PERMISSION(true, false),
        DEPUTY_WITH_DELETED_GROUP(true, false),
        DEPUTY_WITH_OTHER_TEAM_PERMISSION(true, false),
        DEPUTY_WITH_ORG_PERMISSION(true, false),
        DEPUTY_WITH_MEMBER_TARGET_GROUP(true, false),
        MEMBER(true, false),
        MEMBER_WITH_PERMISSION_GROUP(true, false),
        SUPPORTER(true, false),
        SUPPORTER_WITH_ADMIN(true, false),
        SUPPORTER_WITH_PERMITTED_DEPUTY(true, false),
        ROLE_ONLY_ADMIN(false, false),
        ROLE_ONLY_PERMITTED_DEPUTY(false, false),
        SYSTEM_ADMIN(false, false),
        SYSTEM_ADMIN_TEAM_MEMBER(true, false),
        OTHER_TEAM_ADMIN(true, false),
        ORG_ADMIN(true, false);

        final boolean hasMembership;
        final boolean manager;

        Role(boolean hasMembership, boolean manager) {
            this.hasMembership = hasMembership;
            this.manager = manager;
        }
    }

    enum State {
        ACTIVE, LEFT, ARCHIVED_MEMBERSHIP, FROZEN, WITHDRAWING, SOFT_DELETED;

        boolean needsMembership() {
            return this == LEFT || this == ARCHIVED_MEMBERSHIP;
        }
    }

    @Autowired private ReservationManageAccessGate gate;
    @Autowired private ScopeContentAccessGate scopeContentAccessGate;
    @PersistenceContext private EntityManager em;

    private Long team;
    private Long otherTeam;
    private Long org;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        team = insertTeam("RSVRCPT A " + suffix);
        otherTeam = insertTeam("RSVRCPT B " + suffix);
        org = insertOrganization("RSVRCPT O " + suffix);
        em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, "
                        + "created_at) VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                .setParameter("t", team).setParameter("o", org).executeUpdate();
    }

    @Test
    @DisplayName("AC-7: 役割 × 状態の全組み合わせで canManage ⇔ 宛先に入る（期待値どおり）")
    void gateAndRecipientsAgree() {
        Map<String, Long> subjects = new LinkedHashMap<>();
        Map<String, Boolean> expected = new LinkedHashMap<>();
        for (Role role : Role.values()) {
            for (State state : State.values()) {
                if (state.needsMembership() && !role.hasMembership) {
                    continue;
                }
                String label = role + " × " + state;
                subjects.put(label, createSubject(role, state));
                expected.put(label, role.manager && state == State.ACTIVE);
            }
        }
        em.flush();
        em.clear();

        List<Long> recipients = scopeContentAccessGate.listActiveTeamAdminRecipients(team, MANAGE_RESERVATIONS);
        Map<String, Boolean> byGate = new LinkedHashMap<>();
        Map<String, Boolean> byRecipients = new LinkedHashMap<>();
        subjects.forEach((label, id) -> {
            byGate.put(label, gate.canManage(id, team));
            byRecipients.put(label, recipients.contains(id));
        });

        assertThat(byGate).as("門の判定").isEqualTo(expected);
        assertThat(byRecipients).as("通知の宛先").isEqualTo(expected);
    }

    @Test
    @DisplayName("AC-7: 他チームの宛先には入らず、他チームでは門も通らない")
    void otherTeamIsIsolated() {
        Map<Role, Long> ids = new EnumMap<>(Role.class);
        for (Role role : List.of(Role.ADMIN, Role.DEPUTY_WITH_PERMISSION)) {
            ids.put(role, createSubject(role, State.ACTIVE));
        }
        em.flush();
        em.clear();

        List<Long> otherRecipients = scopeContentAccessGate.listActiveTeamAdminRecipients(otherTeam,
                MANAGE_RESERVATIONS);
        ids.forEach((role, id) -> {
            assertThat(gate.canManage(id, otherTeam)).as(role.name()).isFalse();
            assertThat(otherRecipients).as(role.name()).doesNotContain(id);
        });
    }

    private Long createSubject(Role role, State state) {
        Long id = insertUser("rsvrcpt-" + role.name().toLowerCase() + "-" + state.name().toLowerCase() + "-"
                + UUID.randomUUID().toString().substring(0, 6));
        ScopeType membershipScope = ScopeType.TEAM;
        Long membershipScopeId = team;
        switch (role) {
            case ADMIN -> {
                member(id, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", team, null);
            }
            case DEPUTY_WITH_PERMISSION -> {
                deputy(id);
                MembershipTestHelper.grantTeamDeputyPermission(em, id, team, MANAGE_RESERVATIONS);
            }
            case DEPUTY_WITHOUT_PERMISSION -> deputy(id);
            case DEPUTY_WITH_DELETED_GROUP -> {
                deputy(id);
                Long groupId = MembershipTestHelper.assignPermissionGroup(em, id, team, null, "DEPUTY_ADMIN",
                        MANAGE_RESERVATIONS);
                em.createNativeQuery("UPDATE permission_groups SET deleted_at = NOW() WHERE id = :gid")
                        .setParameter("gid", groupId).executeUpdate();
            }
            case DEPUTY_WITH_OTHER_TEAM_PERMISSION -> {
                deputy(id);
                MembershipTestHelper.assignPermissionGroup(em, id, otherTeam, null, "DEPUTY_ADMIN",
                        MANAGE_RESERVATIONS);
            }
            case DEPUTY_WITH_ORG_PERMISSION -> {
                deputy(id);
                MembershipTestHelper.assignPermissionGroup(em, id, null, org, "DEPUTY_ADMIN", MANAGE_RESERVATIONS);
            }
            case DEPUTY_WITH_MEMBER_TARGET_GROUP -> {
                deputy(id);
                MembershipTestHelper.assignPermissionGroup(em, id, team, null, "MEMBER", MANAGE_RESERVATIONS);
            }
            case MEMBER -> member(id, RoleKind.MEMBER);
            case MEMBER_WITH_PERMISSION_GROUP -> {
                member(id, RoleKind.MEMBER);
                MembershipTestHelper.assignPermissionGroup(em, id, team, null, "MEMBER", MANAGE_RESERVATIONS);
            }
            case SUPPORTER -> member(id, RoleKind.SUPPORTER);
            case SUPPORTER_WITH_ADMIN -> {
                member(id, RoleKind.SUPPORTER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", team, null);
            }
            case SUPPORTER_WITH_PERMITTED_DEPUTY -> {
                member(id, RoleKind.SUPPORTER);
                MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", team, null);
                MembershipTestHelper.grantTeamDeputyPermission(em, id, team, MANAGE_RESERVATIONS);
            }
            case ROLE_ONLY_ADMIN -> MembershipTestHelper.insertUserRole(em, id, "ADMIN", team, null);
            case ROLE_ONLY_PERMITTED_DEPUTY -> {
                MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", team, null);
                MembershipTestHelper.grantTeamDeputyPermission(em, id, team, MANAGE_RESERVATIONS);
            }
            case SYSTEM_ADMIN -> MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
            case SYSTEM_ADMIN_TEAM_MEMBER -> {
                member(id, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
            }
            case OTHER_TEAM_ADMIN -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, otherTeam, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", otherTeam, null);
                membershipScopeId = otherTeam;
            }
            case ORG_ADMIN -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", null, org);
                membershipScope = ScopeType.ORGANIZATION;
                membershipScopeId = org;
            }
            default -> throw new IllegalStateException(role.name());
        }
        switch (state) {
            case ACTIVE -> { }
            case LEFT -> em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                            + "WHERE user_id = :uid AND scope_type = :st AND scope_id = :sid")
                    .setParameter("uid", id).setParameter("st", membershipScope.name())
                    .setParameter("sid", membershipScopeId).executeUpdate();
            case ARCHIVED_MEMBERSHIP -> em.createNativeQuery("UPDATE memberships SET archived_at = UTC_TIMESTAMP(), "
                            + "archive_reason = 'RELOCATED', archive_expires_at = DATE_ADD(UTC_TIMESTAMP(), INTERVAL 1 YEAR) "
                            + "WHERE user_id = :uid AND scope_type = :st AND scope_id = :sid")
                    .setParameter("uid", id).setParameter("st", membershipScope.name())
                    .setParameter("sid", membershipScopeId).executeUpdate();
            case FROZEN -> updateUser(id, "UPDATE users SET status = 'FROZEN' WHERE id = :uid");
            case WITHDRAWING -> updateUser(id, "UPDATE users SET deleted_at = NOW() WHERE id = :uid");
            case SOFT_DELETED -> updateUser(id, "UPDATE users SET status = 'ARCHIVED', deleted_at = NOW() WHERE id = :uid");
            default -> throw new IllegalStateException(state.name());
        }
        return id;
    }

    private void member(Long id, RoleKind kind) {
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, team, kind);
    }

    private void deputy(Long id) {
        member(id, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", team, null);
    }

    private void updateUser(Long userId, String sql) {
        em.createNativeQuery(sql).setParameter("uid", userId).executeUpdate();
    }

    private Long insertUser(String key) {
        String email = key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'RSVRCPT', 'テスト', 'RSVRCPT テスト', 'ACTIVE', "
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

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('r-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('r-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
