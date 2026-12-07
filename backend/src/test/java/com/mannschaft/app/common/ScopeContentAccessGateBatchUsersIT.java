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
    @DisplayName("問い合わせ本数は宛先数（2 人と全区分）に依存しない")
    void 問い合わせ本数は宛先数に依存しない() {
        List<Long> two = List.of(fixture.user(Actor.MEMBER), fixture.user(Actor.SUPPORTER));
        List<Long> all = Arrays.stream(Actor.values()).map(fixture::user).toList();

        long countTwo = count(() -> gate.filterAccessibleUserIdsInTeam(fixture.teamId, two));
        long countAll = count(() -> gate.filterAccessibleUserIdsInTeam(fixture.teamId, all));

        assertThat(countAll).isEqualTo(countTwo);
    }

    private long count(Runnable action) {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            action.run();
            return capture.totalCount();
        }
    }
}
