package com.mannschaft.app.shiftbudget;

import com.mannschaft.app.shiftbudget.service.ShiftBudgetFailedEventService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetFailedEventService.PublicationRateFailure;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.RateProblem;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType.CONSUMPTION_RECORD;
import static com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType.THRESHOLD_ALERT;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.RateProblem.MISSING;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.RateProblem.NON_POSITIVE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetPublicationRateEvidenceIT extends AbstractMySqlIntegrationTest {
    private static final long SCHEDULE = 84001L;
    private static final long GENERATION = 9L;
    private static final long TEAM = 84002L;
    private static final long SLOT = 84003L;
    private static final long WORKER = 84004L;
    private static final long ALLOCATION = 84005L;
    private static final LocalDate SLOT_DATE = LocalDate.of(2026, 12, 3);

    @Autowired private ShiftBudgetFailedEventService failures;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager entityManager;

    private final ExecutionKey execution = new ExecutionKey(UUID.randomUUID(), SCHEDULE, GENERATION);
    private Long organization;
    private Long neighbor;

    @BeforeEach
    void setUp() {
        String slug = "rate-" + UUID.randomUUID().toString().substring(0, 20);
        transactions.executeWithoutResult(status -> {
            organization = TeamOrgFixtureHelper.insertOrganization(entityManager, "時給不備記録組織", slug + "-a");
            neighbor = TeamOrgFixtureHelper.insertOrganization(entityManager, "時給不備の別組織", slug + "-b");
        });
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM shift_budget_failed_events WHERE organization_id IN (?, ?)", organization, neighbor);
        jdbc.update("DELETE FROM organizations WHERE id IN (?, ?)", organization, neighbor);
    }

    @Test
    @DisplayName("同じ実行・公開世代・組織の時給不備だけを補正後も担当者と勤務枠で照合できる")
    void readsOnlyMatchingFixedExecutionAndKeepsResolvedRows() {
        transactions.executeWithoutResult(status -> {
            record(execution, organization, SLOT, WORKER, MISSING);
            record(execution, organization, SLOT + 1, WORKER, NON_POSITIVE);
            record(execution, organization, SLOT + 1, WORKER + 1, MISSING);
            record(execution, neighbor, SLOT, WORKER + 2, MISSING);
            record(new ExecutionKey(UUID.randomUUID(), SCHEDULE, GENERATION), organization, SLOT, WORKER + 3, MISSING);
            record(new ExecutionKey(execution.executionId(), SCHEDULE + 1, GENERATION),
                    organization, SLOT, WORKER + 4, MISSING);
            record(new ExecutionKey(execution.executionId(), SCHEDULE, GENERATION + 1),
                    organization, SLOT, WORKER + 5, MISSING);
        });
        jdbc.update("""
                UPDATE shift_budget_failed_events SET status = 'MANUAL_RESOLVED'
                WHERE organization_id = ? AND source_id = ?
                  AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.execution_id')) = ?
                  AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.slot_id')) = ?
                  AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.publication_generation')) = ?
                """, organization, SCHEDULE, execution.executionId().toString(), Long.toString(SLOT),
                Long.toString(GENERATION));
        failures.recordFailure(organization, CONSUMPTION_RECORD, SCHEDULE, rawPayload(1, MISSING.name()), "旧形式");
        failures.recordFailure(organization, CONSUMPTION_RECORD, SCHEDULE, rawPayload(2, "CLOSED"), "別理由");
        failures.recordFailure(organization, THRESHOLD_ALERT, SCHEDULE, rawPayload(2, MISSING.name()), "別種別");

        List<PublicationRateFailure> rows = read(Set.of(organization));
        assertThat(rows).containsExactly(
                new PublicationRateFailure(organization, SLOT, WORKER, MISSING),
                new PublicationRateFailure(organization, SLOT + 1, WORKER, NON_POSITIVE),
                new PublicationRateFailure(organization, SLOT + 1, WORKER + 1, MISSING));
        assertThat(rows.stream().map(PublicationRateFailure::userId).distinct()).containsExactly(WORKER, WORKER + 1);
        assertThat(read(Set.of(neighbor))).containsExactly(
                new PublicationRateFailure(neighbor, SLOT, WORKER + 2, MISSING));
        assertThat(read(Set.of())).isEmpty();
    }

    @Test
    @DisplayName("所有TXの確定前は別TXから見えず、ロールバックでも照合行を残さない")
    void observesOnlyCommittedOwnerWrites() {
        assertThatThrownBy(() -> record(execution, organization, SLOT, WORKER, MISSING))
                .isInstanceOf(IllegalTransactionStateException.class);
        transactions.executeWithoutResult(status -> {
            record(execution, organization, SLOT, WORKER, MISSING);
            assertThat(read(Set.of(organization))).isEmpty();
            status.setRollbackOnly();
        });
        assertThat(read(Set.of(organization))).isEmpty();

        transactions.executeWithoutResult(status -> {
            record(execution, organization, SLOT, WORKER, NON_POSITIVE);
            assertThat(read(Set.of(organization))).isEmpty();
        });
        assertThat(read(Set.of(organization))).containsExactly(
                new PublicationRateFailure(organization, SLOT, WORKER, NON_POSITIVE));
    }

    private List<PublicationRateFailure> read(Set<Long> organizationIds) {
        return failures.readPublicationRateFailures(execution.executionId(), SCHEDULE, GENERATION, organizationIds);
    }

    private void record(ExecutionKey key, long org, long slot, long user, RateProblem reason) {
        failures.recordPublicationRateFailureInCurrentTransaction(key, TEAM, slot, user, SLOT_DATE, ALLOCATION, org,
                reason);
    }

    private Map<String, Object> rawPayload(int schema, String reason) {
        return Map.of("schema_version", schema, "execution_id", execution.executionId().toString(),
                "shift_schedule_id", SCHEDULE, "publication_generation", GENERATION,
                "organization_id", organization, "slot_id", SLOT, "user_id", WORKER + 6, "reason", reason);
    }
}
