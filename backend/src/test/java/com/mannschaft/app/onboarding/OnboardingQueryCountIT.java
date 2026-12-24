package com.mannschaft.app.onboarding;

import com.mannschaft.app.membership.domain.ScopeType;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261224-1538 試練 AC-8: 一覧の件数を増やしても SQL の本数が増えない（N+1 なし）。
 *
 * <p>Hibernate の Statistics は SessionFactory 全体で共有されるため {@link Isolated}。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("オンボーディング根治: 一覧の SQL 本数")
class OnboardingQueryCountIT extends OnboardingItSupport {

    private static final String STARTED = "2026-12-01 00:00:00";

    @Test
    @DisplayName("AC-8 自分の一覧（チーム・組織・テンプレートがそれぞれ別）")
    void AC8_自分の一覧() throws Exception {
        Long member = newUser("本", "人", "本人", true);
        addScopes(member, 1);
        long few = count(member, "/api/v1/onboarding/progresses/me", 2);
        addScopes(member, 4);
        assertThat(count(member, "/api/v1/onboarding/progresses/me", 10)).isEqualTo(few);
    }

    @Test
    @DisplayName("AC-8 管理者の進捗一覧とテンプレート一覧")
    void AC8_管理者の一覧() throws Exception {
        Long team = newTeam("AC8");
        Long admin = newAdmin(ScopeType.TEAM, team);
        String scope = scopePath(ScopeType.TEAM, team);
        addMember(admin, team, 0);
        addMember(admin, team, 1);
        // size=1 にして、件数の問い合わせ（総件数）が省かれない条件を揃える
        long fewProgress = count(admin, scope + "/progresses?size=1", 1);
        long fewTemplates = count(admin, scope + "/templates", 2);
        for (int i = 2; i < 12; i++) {
            addMember(admin, team, i);
        }
        assertThat(count(admin, scope + "/progresses?size=10", 10)).isEqualTo(fewProgress);
        assertThat(count(admin, scope + "/templates", 12)).isEqualTo(fewTemplates);
    }

    private void addScopes(Long member, int n) throws Exception {
        for (int i = 0; i < n; i++) {
            for (ScopeType type : new ScopeType[]{ScopeType.TEAM, ScopeType.ORGANIZATION}) {
                Long scopeId = newScope(type, "AC8-" + type + i);
                Long template = createActiveTemplate(newAdmin(type, scopeId), type, scopeId,
                        template("手順", true, step("a", "MANUAL"), step("b", "URL")));
                insertProgress(template, member, type, scopeId, "IN_PROGRESS", 2, STARTED);
            }
        }
    }

    private void addMember(Long admin, Long team, int i) throws Exception {
        Long template = createActiveTemplate(admin, ScopeType.TEAM, team, template("手順" + i, false, step("a", "MANUAL")));
        insertProgress(template, newUser("佐藤", "番号" + i, "に" + i, true), ScopeType.TEAM, team, "IN_PROGRESS", 1, STARTED);
    }

    private long count(Long userId, String path, int expectedSize) throws Exception {
        assertThat(get(userId, path).data()).hasSize(expectedSize); // キャッシュを温めてから測る
        awaitEventPoolIdle();
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean enabled = stats.isStatisticsEnabled();
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            get(userId, path);
            long n = stats.getPrepareStatementCount();
            assertThat(n).as("測定できていること").isPositive();
            return n;
        } finally {
            stats.setStatisticsEnabled(enabled);
        }
    }
}
