package com.mannschaft.app.common.visibility;

import com.mannschaft.app.common.TeamRecipientAccessQuery;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261216-1048: 担当者の判定（{@link TeamRecipientAccessQuery#findActiveTeamStaff}）と宛先用の在籍判定
 * （{@link TeamRecipientAccessQuery#findActiveMemberKindMembers}）の<b>在籍条件</b>が同じであることを、1 つの状態表で固定する。
 *
 * <p>状態ごとに「チームの ADMIN」「SERVE_AS_STAFF を MEMBER 向けグループで持つ MEMBER」「ロール・権限の無い MEMBER」を作り、
 * 在籍判定はロールに依らず状態だけで決まること、担当者の判定は「在籍判定が真 かつ ロール・権限の腕が真」と一致することを確かめる。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1048 担当者の判定と宛先用の在籍判定の在籍条件が一致する")
class TeamRecipientAccessQueryMembershipParityIT extends AbstractMySqlIntegrationTest {

    enum State {
        ACTIVE(true), LEFT(false), ARCHIVED_MEMBERSHIP(false), SUPPORTER_ROW(false), FROZEN(false),
        WITHDRAWING(false), SOFT_DELETED(false);

        final boolean activeMemberKind;

        State(boolean activeMemberKind) {
            this.activeMemberKind = activeMemberKind;
        }
    }

    enum Kind { ADMIN, STAFF_PERMISSION_MEMBER, PLAIN_MEMBER }

    @Autowired private TeamRecipientAccessQuery query;
    @PersistenceContext private EntityManager em;

    @Test
    @DisplayName("状態表: 在籍判定は状態だけで決まり、担当者の判定は在籍判定∧（ADMIN/DEPUTY_ADMIN か SERVE_AS_STAFF）に一致する")
    void membershipConditionsAreShared() {
        Long teamId = insertTeam("RAPARITY " + UUID.randomUUID().toString().substring(0, 8));
        Map<Long, String> labels = new LinkedHashMap<>();
        List<Long> expectedMember = new ArrayList<>();
        List<Long> expectedStaff = new ArrayList<>();
        for (State state : State.values()) {
            for (Kind kind : Kind.values()) {
                Long id = create(teamId, kind, state);
                labels.put(id, kind + " × " + state);
                if (state.activeMemberKind) {
                    expectedMember.add(id);
                    if (kind != Kind.PLAIN_MEMBER) {
                        expectedStaff.add(id);
                    }
                }
            }
        }
        em.flush();
        em.clear();

        List<Long> all = new ArrayList<>(labels.keySet());
        assertThat(query.findActiveMemberKindMembers(teamId, all)).as("在籍判定")
                .containsExactlyInAnyOrderElementsOf(expectedMember);
        assertThat(query.findActiveTeamStaff(teamId, all)).as("担当者の判定")
                .containsExactlyInAnyOrderElementsOf(expectedStaff);
        assertThat(query.findActiveMemberKindMembers(teamId, List.of())).isEmpty();
        assertThat(query.findActiveMemberKindMembers(null, all)).isEmpty();

        // CMP-261225-0240: 向きを変えた一括判定（利用者 1 人 × チーム群）も同じ在籍条件。別チームの在籍は数えない
        Long otherTeamId = insertTeam("RAPARITY B " + UUID.randomUUID().toString().substring(0, 8));
        for (Long id : all) {
            boolean expected = expectedMember.contains(id);
            assertThat(query.findActiveMemberKindTeams(id, List.of(teamId, otherTeamId)))
                    .as("チーム群の在籍判定: " + labels.get(id))
                    .isEqualTo(expected ? java.util.Set.of(teamId) : java.util.Set.of());
        }
        assertThat(query.findActiveMemberKindTeams(all.get(0), List.of())).isEmpty();
        assertThat(query.findActiveMemberKindTeams(null, List.of(teamId))).isEmpty();
    }

    private Long create(Long teamId, Kind kind, State state) {
        Long id = insertUser("raparity-" + kind.name().toLowerCase() + "-" + state.name().toLowerCase());
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamId,
                state == State.SUPPORTER_ROW ? RoleKind.SUPPORTER : RoleKind.MEMBER);
        switch (kind) {
            case ADMIN -> MembershipTestHelper.insertUserRole(em, id, "ADMIN", teamId, null);
            case STAFF_PERMISSION_MEMBER ->
                    MembershipTestHelper.assignPermissionGroup(em, id, teamId, null, "MEMBER", "SERVE_AS_STAFF");
            case PLAIN_MEMBER -> { }
            default -> throw new IllegalStateException(kind.name());
        }
        switch (state) {
            case ACTIVE, SUPPORTER_ROW -> { }
            case LEFT -> update(id, "UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' WHERE user_id = :uid");
            case ARCHIVED_MEMBERSHIP -> update(id, "UPDATE memberships SET archived_at = UTC_TIMESTAMP(), "
                    + "archive_reason = 'RELOCATED', archive_expires_at = DATE_ADD(UTC_TIMESTAMP(), INTERVAL 1 YEAR) "
                    + "WHERE user_id = :uid");
            case FROZEN -> update(id, "UPDATE users SET status = 'FROZEN' WHERE id = :uid");
            case WITHDRAWING -> update(id, "UPDATE users SET deleted_at = NOW() WHERE id = :uid");
            case SOFT_DELETED -> update(id, "UPDATE users SET status = 'ARCHIVED', deleted_at = NOW() WHERE id = :uid");
            default -> throw new IllegalStateException(state.name());
        }
        return id;
    }

    private void update(Long userId, String sql) {
        em.createNativeQuery(sql).setParameter("uid", userId).executeUpdate();
    }

    private Long insertUser(String key) {
        String email = key + "-" + UUID.randomUUID().toString().substring(0, 6) + "@example.com";
        MembershipTestHelper.UserEmailColumns columns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:ciphertext, :lookup, 'RAPARITY', 'テスト', 'RAPARITY テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("ciphertext", columns.ciphertext())
                .setParameter("lookup", columns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('r-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }
}
