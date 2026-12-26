package com.mannschaft.app.common;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-D3: 門の「1 チーム・複数ユーザー」一括判定（TODO 引き継ぎの宛先検証）の結合テスト。
 * 結果が単体の {@code canAccessScopeContent} と一致し、問い合わせ本数が宛先数に依存しないこと。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-D3: 門の 1 チーム・複数ユーザー一括判定")
class ScopeContentAccessGateBatchUsersIT extends AbstractMySqlIntegrationTest {

    @Autowired private ScopeContentAccessGate gate;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
    }

    @AfterEach
    void tearDown() {
        tx.executeWithoutResult(t -> fixture.delete(em));
    }

    @Test
    @DisplayName("非公開チームでは MEMBER 以上だけが残り、結果は単体判定と一致する")
    void 非公開チームの一括判定は単体判定と一致する() {
        List<Long> all = Arrays.stream(Actor.values()).map(fixture::user).toList();

        Set<Long> accessible = gate.filterAccessibleUserIdsInTeam(fixture.teamId, all);

        for (Long userId : all) {
            assertThat(accessible.contains(userId))
                    .as("userId=%d", userId)
                    .isEqualTo(gate.canAccessScopeContent(userId, fixture.teamId, "TEAM"));
        }
        assertThat(accessible).contains(fixture.user(Actor.ADMIN), fixture.user(Actor.MEMBER))
                .doesNotContain(fixture.user(Actor.SUPPORTER), fixture.user(Actor.OUTSIDER));
    }

    @Test
    @DisplayName("凍結ユーザー（サポーター在籍＋ADMIN ロール）とアーカイブ済み在籍も単体判定と一致する")
    void 凍結ユーザーとアーカイブ在籍も単体判定と一致する() {
        Long frozen = fixture.user(Actor.OUTSIDER) + 100;
        Long archived = fixture.user(Actor.OUTSIDER) + 101;
        tx.executeWithoutResult(t -> {
            com.mannschaft.app.support.test.MembershipTestHelper.insertActiveUser(em, frozen);
            com.mannschaft.app.support.test.MembershipTestHelper.insertActiveUser(em, archived);
            com.mannschaft.app.support.test.MembershipTestHelper.insertMembership(em, frozen,
                    com.mannschaft.app.membership.domain.ScopeType.TEAM, fixture.teamId,
                    com.mannschaft.app.membership.domain.RoleKind.SUPPORTER);
            com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(em, frozen, "ADMIN", fixture.teamId, null);
            em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id").setParameter("id", frozen).executeUpdate();
            com.mannschaft.app.support.test.MembershipTestHelper.insertMembership(em, archived,
                    com.mannschaft.app.membership.domain.ScopeType.TEAM, fixture.teamId,
                    com.mannschaft.app.membership.domain.RoleKind.MEMBER);
            em.createNativeQuery("UPDATE memberships SET archived_at = NOW() WHERE user_id = :id AND scope_id = :team")
                    .setParameter("id", archived).setParameter("team", fixture.teamId).executeUpdate();
        });
        try {
            for (String visibility : List.of("MEMBERS_AND_ABOVE", "SUPPORTERS_AND_ABOVE")) {
                tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, visibility));
                Set<Long> accessible = gate.filterAccessibleUserIdsInTeam(fixture.teamId, List.of(frozen, archived));
                for (Long userId : List.of(frozen, archived)) {
                    assertThat(accessible.contains(userId)).as("%s userId=%d", visibility, userId)
                            .isEqualTo(gate.canAccessScopeContent(userId, fixture.teamId, "TEAM"));
                }
            }
        } finally {
            tx.executeWithoutResult(t -> {
                em.createNativeQuery("DELETE FROM memberships WHERE user_id IN (:ids)").setParameter("ids", List.of(frozen, archived)).executeUpdate();
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (:ids)").setParameter("ids", List.of(frozen, archived)).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)").setParameter("ids", List.of(frozen, archived)).executeUpdate();
            });
        }
    }

    @Test
    @DisplayName("問い合わせ本数は宛先数（2 人と全区分）に依存しない")
    void 問い合わせ本数は宛先数に依存しない() {
        // 混在ケース（正規・サポーター・ロールのみ・非在籍）: 2 人と全 10 区分で本数が同じ（非公開チームの全経路を通る）
        List<Long> two = List.of(fixture.user(Actor.SUPPORTER), fixture.user(Actor.OUTSIDER));
        List<Long> all = Arrays.stream(Actor.values()).map(fixture::user).toList();

        long countTwo = count(() -> gate.filterAccessibleUserIdsInTeam(fixture.teamId, two));
        long countAll = count(() -> gate.filterAccessibleUserIdsInTeam(fixture.teamId, all));

        assertThat(countAll).isEqualTo(countTwo);
    }

    @Test
    @DisplayName("承認者の一括判定はチーム・組織とも、単体の閲覧判定・管理者判定・親チーム上限の組み合わせと一致する")
    void 承認者の一括判定は単体判定の組み合わせと一致する() {
        List<Long> all = Arrays.stream(Actor.values()).map(fixture::user).toList();
        for (String visibility : List.of("MEMBERS_AND_ABOVE", "SUPPORTERS_AND_ABOVE")) {
            tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, visibility));
            assertApproverBatchMatchesSingle(fixture.teamId, "TEAM", all, visibility);
        }
        assertApproverBatchMatchesSingle(fixture.parentOrgId, "ORGANIZATION", all, "親組織");
        assertThat(gate.filterActiveContentReadersOrAdmins(fixture.parentOrgId, "ORGANIZATION", all))
                .contains(fixture.user(Actor.PARENT_ORG_ADMIN))
                .doesNotContain(fixture.user(Actor.OUTSIDER), fixture.user(Actor.SYSTEM_ADMIN));
    }

    private void assertApproverBatchMatchesSingle(Long scopeId, String scopeType, List<Long> userIds, String label) {
        Set<Long> batch = gate.filterActiveContentReadersOrAdmins(scopeId, scopeType, userIds);
        for (Long userId : userIds) {
            boolean single = gate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType)
                    || (gate.isScopeAdminOrAboveWithoutExemption(userId, scopeId, scopeType)
                    && !gate.isBeyondTeamContentCap(userId, scopeId, scopeType));
            assertThat(batch.contains(userId)).as("%s %s userId=%d", label, scopeType, userId).isEqualTo(single);
        }
    }

    private long count(Runnable action) {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            action.run();
            return capture.totalCount();
        }
    }
}
