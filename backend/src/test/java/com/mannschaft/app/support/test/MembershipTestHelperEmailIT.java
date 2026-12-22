package com.mannschaft.app.support.test;

import com.mannschaft.app.auth.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.NoResultException;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 固定 ID の投入も現行のメール保存・照合と両立する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@Transactional
class MembershipTestHelperEmailIT extends AbstractMySqlIntegrationTest {
    @PersistenceContext private EntityManager em;
    @Autowired private UserRepository userRepository;

    @Test
    void 固定ユーザーは照合でき再投入は冪等で非アクティブなら失敗する() {
        long id = ThreadLocalRandom.current().nextLong(10_000_000_000L, 20_000_000_000L);
        String email = "auth-contract-" + id + "@example.com";
        assertThatThrownBy(() -> MembershipTestHelper.findUserIdByEmail(em, email))
                .isInstanceOf(NoResultException.class);
        MembershipTestHelper.insertActiveUser(em, id);
        MembershipTestHelper.insertActiveUser(em, id);
        assertThat(MembershipTestHelper.findUserIdByEmail(em, email)).isEqualTo(id);

        String stored = (String) em.createNativeQuery("SELECT email_ciphertext FROM users WHERE id = :id")
                .setParameter("id", id).getSingleResult();
        assertThat(stored).isNotEqualTo(email);
        assertThat(userRepository.findByEmail(email)).get().satisfies(user -> {
            assertThat(user.getId()).isEqualTo(id);
            assertThat(user.getEmail()).isEqualTo(email);
        });
        em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id")
                .setParameter("id", id).executeUpdate();
        assertThatThrownBy(() -> MembershipTestHelper.insertActiveUser(em, id))
                .isInstanceOf(IllegalStateException.class);
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", id).executeUpdate();
        assertThat(MembershipTestHelper.findUserIdByEmail(em, email)).isEqualTo(id);
        assertThatThrownBy(() -> MembershipTestHelper.findUserIdByEmail(em, null))
                .isInstanceOf(NoResultException.class);
    }
}
