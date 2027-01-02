package com.mannschaft.app.support.test;

import com.mannschaft.app.membership.domain.ScopeType;
import jakarta.persistence.EntityManager;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 複数組織への同時加盟（F01.2.1）の契約テスト用に、組織・チーム・加盟行を native INSERT で作るヘルパー。
 *
 * <p>team_org_memberships の書き込み API を経由せず行を直接作るため、{@code responded_at} を任意に指定できる
 * （代表親組織 §9.3 の「最初に成立した加盟」を検証するため）。Repository・Service はモックしない。</p>
 */
public final class TeamOrgFixtureHelper {

    private TeamOrgFixtureHelper() {
        // util
    }

    public static Long insertOrganization(EntityManager em, String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }

    public static Long insertTeam(EntityManager em, String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }

    /** 独立したPRIMARY照会が読む親だけを先にコミットする。子や認可データは試験TXに残せる。 */
    public static CommittedTeam commitTeam(PlatformTransactionManager manager, EntityManager em, String name) {
        String slug = "fixture-" + UUID.randomUUID().toString().substring(0, 18);
        TransactionTemplate tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return new CommittedTeam(tx.execute(status -> insertTeam(em, name, slug)), slug);
    }

    public record CommittedTeam(Long id, String slug) {
        /** 子データをロールバックした後に、この試験が作った親と共通ロック行だけを片付ける。 */
        public void rollbackAndDelete(PlatformTransactionManager manager, EntityManager em) {
            if (TestTransaction.isActive()) {
                TestTransaction.flagForRollback();
                TestTransaction.end();
            }
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                var owned = em.createNativeQuery("SELECT id FROM teams WHERE id=:id AND slug=:slug")
                        .setParameter("id", id).setParameter("slug", slug).getResultList();
                if (owned.size() != 1) {
                    throw new IllegalStateException("試験で確定したチームを特定できません");
                }
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", id);
                em.createNativeQuery("DELETE FROM teams WHERE id=:id AND slug=:slug")
                        .setParameter("id", id).setParameter("slug", slug).executeUpdate();
            });
        }
    }

    /** 論理削除を検査する独立PRIMARY取引から見えるよう、親行のみを先に確定する。 */
    public static CommittedScope commitScope(PlatformTransactionManager manager, EntityManager em, ScopeType scope,
            String name, String slug) {
        TransactionTemplate tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Long id = tx.execute(status -> switch (scope) {
            case TEAM -> insertTeam(em, name, slug);
            case ORGANIZATION -> insertOrganization(em, name, slug);
            default -> throw new IllegalArgumentException("TEAM/ORGANIZATION が必要です");
        });
        return new CommittedScope(scope, id, slug);
    }

    public record CommittedScope(ScopeType scope, Long id, String slug) {
        public void rollbackAndDelete(PlatformTransactionManager manager, EntityManager em) {
            if (TestTransaction.isActive()) {
                TestTransaction.flagForRollback();
                TestTransaction.end();
            }
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                String table = scope == ScopeType.TEAM ? "teams" : "organizations";
                var owned = em.createNativeQuery("SELECT id FROM " + table + " WHERE id=:id AND slug=:slug")
                        .setParameter("id", id).setParameter("slug", slug).getResultList();
                if (owned.size() != 1) {
                    throw new IllegalStateException("試験で確定した親を特定できません");
                }
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, scope.name(), id);
                em.createNativeQuery("DELETE FROM " + table + " WHERE id=:id AND slug=:slug")
                        .setParameter("id", id).setParameter("slug", slug).executeUpdate();
            });
        }
    }

    /** チームと組織の加盟行を作る（{@code responded_at} = 加盟の成立時刻。PENDING にもわざと入れる）。 */
    public static void insertTeamOrgMembership(EntityManager em, Long teamId, Long orgId, String status,
                                               LocalDateTime respondedAt) {
        em.createNativeQuery(
                        "INSERT INTO team_org_memberships ("
                                + "team_id, organization_id, status, invited_at, responded_at, created_at) "
                                + "VALUES (:tid, :oid, :st, :invited, :responded, NOW())")
                .setParameter("tid", teamId)
                .setParameter("oid", orgId)
                .setParameter("st", status)
                .setParameter("invited", respondedAt.minusDays(1))
                .setParameter("responded", respondedAt)
                .executeUpdate();
    }

    /** 組織スコープの行事カテゴリを作る。 */
    public static Long insertOrgEventCategory(EntityManager em, Long orgId, String name, int sortOrder) {
        em.createNativeQuery(
                        "INSERT INTO schedule_event_categories (organization_id, name, color, is_day_off_category, "
                                + "sort_order, created_at, updated_at) "
                                + "VALUES (:oid, :name, '#3B82F6', 0, :so, NOW(), NOW())")
                .setParameter("oid", orgId)
                .setParameter("name", name)
                .setParameter("so", sortOrder)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT id FROM schedule_event_categories WHERE organization_id = :oid AND name = :name")
                .setParameter("oid", orgId)
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    /** チームスコープの行事カテゴリを作る。 */
    public static Long insertTeamEventCategory(EntityManager em, Long teamId, String name, int sortOrder) {
        em.createNativeQuery(
                        "INSERT INTO schedule_event_categories (team_id, name, color, is_day_off_category, "
                                + "sort_order, created_at, updated_at) "
                                + "VALUES (:tid, :name, '#10B981', 0, :so, NOW(), NOW())")
                .setParameter("tid", teamId)
                .setParameter("name", name)
                .setParameter("so", sortOrder)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT id FROM schedule_event_categories WHERE team_id = :tid AND name = :name")
                .setParameter("tid", teamId)
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
