package com.mannschaft.app.survey;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

/** 独立した PRIMARY 照会が参照するテスト親だけ先にコミットする。 */
final class SurveyCommittedScopes {

    private final TransactionTemplate transaction;
    private final EntityManager em;
    private final List<Parent> parents = new ArrayList<>();

    SurveyCommittedScopes(PlatformTransactionManager transactionManager, EntityManager em) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.em = em;
    }

    Long insertTeam(String name, String slug) {
        Long id = transaction.execute(status -> TeamOrgFixtureHelper.insertTeam(em, name, slug));
        parents.add(new Parent(ScopeLifecycleKind.TEAM, id, slug));
        return id;
    }

    Long insertOrganization(String name, String slug) {
        Long id = transaction.execute(status -> TeamOrgFixtureHelper.insertOrganization(em, name, slug));
        parents.add(new Parent(ScopeLifecycleKind.ORGANIZATION, id, slug));
        return id;
    }

    void removeAllAfterTest() {
        if (TestTransaction.isActive()) {
            TestTransaction.flagForRollback();
            TestTransaction.end();
        }
        transaction.executeWithoutResult(status -> {
            for (Parent parent : parents) {
                String table = parent.kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, parent.kind().name(), parent.id());
                em.createNativeQuery("DELETE FROM " + table + " WHERE id = :id AND slug = :slug")
                        .setParameter("id", parent.id())
                        .setParameter("slug", parent.slug())
                        .executeUpdate();
            }
        });
    }

    private record Parent(ScopeLifecycleKind kind, Long id, String slug) {}
}
