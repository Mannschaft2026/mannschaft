package com.mannschaft.app.equipment;

import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import jakarta.persistence.EntityManager;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** 備品の親だけを確定させ、書込前の独立したPRIMARY照会から読めるようにする。 */
final class EquipmentCommittedTestScopes {
    private final EntityManager em;
    private final TransactionTemplate independentTransaction;
    private final List<Scope> scopes = new ArrayList<>();

    EquipmentCommittedTestScopes(PlatformTransactionManager manager, EntityManager em) {
        this.em = em;
        independentTransaction = new TransactionTemplate(manager);
        independentTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    long commit(EquipmentScopeType type, Supplier<Long> create) {
        Long id = independentTransaction.execute(tx -> create.get());
        scopes.add(new Scope(type, id));
        return id;
    }

    void rollbackChildrenAndDelete() {
        if (TestTransaction.isActive()) {
            TestTransaction.flagForRollback();
            TestTransaction.end();
        }
        independentTransaction.executeWithoutResult(tx -> scopes.forEach(scope -> {
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, scope.type().name(), scope.id());
            String table = scope.type() == EquipmentScopeType.TEAM ? "teams" : "organizations";
            em.createNativeQuery("DELETE FROM " + table + " WHERE id = :id")
                    .setParameter("id", scope.id()).executeUpdate();
        }));
    }

    private record Scope(EquipmentScopeType type, Long id) {
    }
}
