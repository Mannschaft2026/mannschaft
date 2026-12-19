package com.mannschaft.app.payment;

import com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate;
import com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate.EligibilitySubject;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.ArrayList;
import java.util.List;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.assertThat;

/** 実DBの単発判定を正本として一括判定の同値性と SQL 本数を検証する。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PaymentBeneficiaryBatchEquivalenceIT extends AbstractMySqlIntegrationTest {
    @Autowired private PaymentBeneficiaryEligibilityGate gate;
    @PersistenceContext private EntityManager em;
    private Long team, org, team2, org2, descendantTeam, member, supporter, directOrg, descendant, inactive, outsider;

    @BeforeEach void seed() {
        insertRole("ADMIN", "管理者", 2, true);
        insertRole("MEMBER", "メンバー", 4, false);
        insertRole("SUPPORTER", "支援者", 5, false);
        team = insertTeam("AC07 batch team");
        org = insertOrganization("AC07 batch org");
        team2 = insertTeam("AC07 second team");
        org2 = insertOrganization("AC07 second org");
        descendantTeam = insertTeam("AC07 descendant team");
        insertTeamOrgMembership(descendantTeam, org);
        member = insertUser("ac07.member@example.com", "会員", "一");
        supporter = insertUser("ac07.supporter@example.com", "支援", "二");
        directOrg = insertUser("ac07.org@example.com", "組織", "三");
        descendant = insertUser("ac07.desc@example.com", "配下", "四");
        inactive = insertUser("ac07.inactive@example.com", "休止", "五");
        outsider = insertUser("ac07.outsider@example.com", "外部", "六");
        insertMembership(member,"TEAM",team,"MEMBER");
        insertMembership(supporter,"TEAM",team,"SUPPORTER");
        insertMembership(directOrg,"ORGANIZATION",org,"MEMBER");
        insertUserRole(directOrg,roleId("MEMBER"),null,org);
        insertMembership(descendant,"TEAM",descendantTeam,"MEMBER");
        insertUserRole(descendant,roleId("MEMBER"),descendantTeam,null);
        insertMembership(inactive,"TEAM",team,"MEMBER");
        em.createNativeQuery("UPDATE users SET deleted_at=NOW() WHERE id=:id").setParameter("id",inactive).executeUpdate();
        em.flush(); em.clear();
    }
    private List<EligibilitySubject> subjects() {
        List<EligibilitySubject> rows = new ArrayList<>();
        for (Long user : List.of(member, supporter, directOrg, descendant, inactive, outsider)) {
            rows.add(new EligibilitySubject(user, team, null));
            rows.add(new EligibilitySubject(user, null, org));
        }
        rows.add(new EligibilitySubject(member, null, null));
        return rows;
    }
    private void assertMatchesSingles(List<EligibilitySubject> rows) {
        var batch = gate.isBeneficiaryEligibleBatch(rows);
        assertThat(batch).hasSize(rows.size());
        for (var row : rows) {
            assertThat(batch.get(row)).as("user=%s team=%s org=%s", row.userId(), row.teamId(), row.organizationId())
                    .isEqualTo(gate.isBeneficiaryEligible(row.userId(), row.teamId(), row.organizationId()));
        }
    }
    @Test void mixedScopesMatchSinglesAndRecheckAfterChanges() {
        var rows = subjects();
        assertMatchesSingles(rows);
        insertBeneficiarySetting(team,null,false);
        insertBeneficiarySetting(null,org,false);
        em.createNativeQuery("UPDATE memberships SET left_at=NOW() WHERE user_id=:uid AND scope_type='TEAM' AND scope_id=:sid")
                .setParameter("uid", member).setParameter("sid",team).executeUpdate();
        em.createNativeQuery("UPDATE roles SET priority=1 WHERE name='SUPPORTER'").executeUpdate();
        em.flush(); em.clear();
        assertMatchesSingles(rows);
    }
    @Test void mixedScopeSqlCountDoesNotGrowWithCandidates() {
        List<EligibilitySubject> small = List.of(new EligibilitySubject(member,team,null), new EligibilitySubject(member,null,org));
        List<EligibilitySubject> large = new ArrayList<>(subjects());
        large.add(new EligibilitySubject(member, team2, null));
        large.add(new EligibilitySubject(member, null, org2));
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean enabled = stats.isStatisticsEnabled();
        try {
            stats.setStatisticsEnabled(true);
            em.flush(); em.clear(); stats.clear();
            gate.isBeneficiaryEligibleBatch(small);
            long smallCount = stats.getPrepareStatementCount();
            em.clear(); stats.clear();
            gate.isBeneficiaryEligibleBatch(large);
            long largeCount = stats.getPrepareStatementCount();
            assertThat(smallCount).isPositive();
            assertThat(largeCount).isLessThanOrEqualTo(smallCount);
        } finally { stats.setStatisticsEnabled(enabled); }
    }

    private void insertRole(String name, String displayName, int priority, boolean isSystem) {
        // 冪等化: roles はグローバル参照テーブルのため、既存なら再利用し二重INSERTしない
        // （同一 name の重複INSERTは roles の UNIQUE 制約違反になる。CI shard 再編成で
        // 同一 JVM 内の同居テストが変わり得るため、盲目的 INSERT は禁止）。
        Number existingRoleCount = (Number) em.createNativeQuery("SELECT COUNT(*) FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult();
        if (existingRoleCount.longValue() > 0) {
            return;
        }
        em.createNativeQuery(
                "INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                        + "VALUES (:name, :dn, :pri, :sys, NOW(), NOW())")
                .setParameter("name", name).setParameter("dn", displayName)
                .setParameter("pri", priority).setParameter("sys", isSystem ? 1 : 0)
                .executeUpdate();
    }

    private Long roleId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private Long insertUser(String email, String lastName, String firstName) {
        em.createNativeQuery(
                "INSERT INTO users (email, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, "
                        + "locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :ln, :fn, :dn, 'ACTIVE', 1, 1, 1, "
                        + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", email).setParameter("ln", lastName)
                .setParameter("fn", firstName).setParameter("dn", lastName + " " + firstName)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                        + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at) "
                        + "VALUES (:name, 'PUBLIC', 1, 0, 0, CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private void insertTeamOrgMembership(Long teamIdParam, Long orgIdParam) {
        em.createNativeQuery(
                "INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                        + "VALUES (:tid, :oid, 'ACTIVE', NOW(), NOW())")
                .setParameter("tid", teamIdParam).setParameter("oid", orgIdParam).executeUpdate();
    }

    private void insertUserRole(Long uid, Long roleIdParam, Long teamIdParam, Long orgIdParam) {
        em.createNativeQuery(
                "INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
                        + "VALUES (:uid, :rid, :tid, :oid, NOW(), NOW())")
                .setParameter("uid", uid).setParameter("rid", roleIdParam)
                .setParameter("tid", teamIdParam).setParameter("oid", orgIdParam).executeUpdate();
    }

    private void insertMembership(Long uid, String scopeType, Long scopeId, String roleKind) {
        em.createNativeQuery(
                "INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, updated_at) "
                        + "VALUES (:uid, :st, :sid, :rk, NOW(), NOW(), NOW())")
                .setParameter("uid", uid).setParameter("st", scopeType)
                .setParameter("sid", scopeId).setParameter("rk", roleKind).executeUpdate();
    }

    private Long insertPaymentItem(String name, Long teamIdParam, Long orgIdParam) {
        em.createNativeQuery(
                "INSERT INTO payment_items (team_id, organization_id, name, type, amount, currency, "
                        + "is_active, display_order, grace_period_days, is_recurring, created_at, updated_at) "
                        + "VALUES (:tid, :oid, :name, 'ANNUAL_FEE', 1000.00, 'JPY', 1, 0, 0, 0, NOW(), NOW())")
                .setParameter("tid", teamIdParam).setParameter("oid", orgIdParam)
                .setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM payment_items WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private void insertBeneficiarySetting(Long teamIdParam, Long orgIdParam, boolean memberOnly) {
        em.createNativeQuery(
                "INSERT INTO payment_beneficiary_settings "
                        + "(id, team_id, organization_id, beneficiary_member_only, created_at, updated_at) "
                        + "VALUES (UNHEX(REPLACE(UUID(),'-','')), :tid, :oid, :mo, NOW(6), NOW(6))")
                .setParameter("tid", teamIdParam).setParameter("oid", orgIdParam)
                .setParameter("mo", memberOnly ? 1 : 0).executeUpdate();
    }
}
