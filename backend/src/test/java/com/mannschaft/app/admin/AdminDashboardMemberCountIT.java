package com.mannschaft.app.admin;

import com.mannschaft.app.admin.dto.AdminDashboardResponse;
import com.mannschaft.app.admin.service.AdminDashboardService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 管理者ダッシュボードのメンバー数が、権限ロール（user_roles）と在籍（memberships）の両方から
 * 重複なく数えられることを実 MySQL で確かめる。一般メンバー・サポーターは memberships にしか行が無い。
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("AdminDashboardService メンバー数 IT")
class AdminDashboardMemberCountIT extends AbstractMySqlIntegrationTest {

    private static final long SCOPE_ID = 990_260_905L;
    private static final long OTHER_SCOPE_ID = 990_260_906L;
    private static final long FIRST_USER_ID = 990_260_000L;

    @Autowired
    private AdminDashboardService service;

    @PersistenceContext
    private EntityManager em;

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("在籍だけの会員を数え、両方に行がある人は1人とし、脱退済み・退会済み・凍結中・他スコープは除く")
    void メンバー数は在籍と権限ロールの和集合(ScopeType scopeType) {
        Long adminOnly = insertUser(1);
        Long adminWithMembership = insertUser(2);
        Long member = insertUser(3);
        Long supporter = insertUser(4);
        Long left = insertUser(5);
        Long deleted = insertUser(6);
        Long frozen = insertUser(7);
        Long otherScopeMember = insertUser(8);

        grantAdmin(adminOnly, scopeType);
        grantAdmin(adminWithMembership, scopeType);
        for (Long userId : new Long[] {adminWithMembership, member, left, deleted, frozen}) {
            MembershipTestHelper.insertMembership(em, userId, scopeType, SCOPE_ID, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, supporter, scopeType, SCOPE_ID, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, otherScopeMember, scopeType, OTHER_SCOPE_ID, RoleKind.MEMBER);
        update("UPDATE memberships SET left_at = NOW() WHERE user_id = :id", left);
        update("UPDATE users SET deleted_at = NOW() WHERE id = :id", deleted);
        update("UPDATE users SET status = 'FROZEN' WHERE id = :id", frozen);
        update("UPDATE users SET last_login_at = NOW() WHERE id = :id", member);

        AdminDashboardResponse result = service.getDashboard(scopeType.name(), SCOPE_ID);

        // adminOnly・adminWithMembership・member・supporter
        assertThat(result.getTotalMembers()).isEqualTo(4L);
        assertThat(result.getActiveMembers()).isEqualTo(1L);
    }

    private Long insertUser(int n) {
        Long userId = FIRST_USER_ID + n;
        MembershipTestHelper.insertActiveUser(em, userId);
        return userId;
    }

    private void grantAdmin(Long userId, ScopeType scopeType) {
        boolean team = scopeType == ScopeType.TEAM;
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN", team ? SCOPE_ID : null, team ? null : SCOPE_ID);
    }

    private void update(String sql, Long userId) {
        em.createNativeQuery(sql).setParameter("id", userId).executeUpdate();
    }
}
