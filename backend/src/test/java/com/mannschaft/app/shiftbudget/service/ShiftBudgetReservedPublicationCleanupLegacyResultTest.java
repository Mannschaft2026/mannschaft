package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.CancelOutcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 取消理由の内訳（{@code cancelReasonsByOrganization}）を持たない旧形式の確定結果を、本物の読込みで再利用できることを
 * 確かめる（CMP-261021-0654）。確定済みの清掃は再計算しないため、読めなくなると回復できない。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261021-0654 公開清掃の旧形式の確定結果の読込み")
class ShiftBudgetReservedPublicationCleanupLegacyResultTest {

    private static final UUID EXECUTION_ID = UUID.fromString("00000000-0000-3000-8000-000000000654");
    private static final long SCHEDULE_ID = 500;
    private static final long GENERATION = 3;
    private static final String CLEANUP_CANCELLATION = """
            {"cancelled":2,"deferred":1,"cancelAfterClose":0,
             "cancelledByOrganization":{"37":2},
             "cancelledAllocationOrganizations":{"11":37,"12":37}}""";
    private static final String RECONCILE_CANCELLATION = """
            {"cancelled":1,"deferred":0,"cancelAfterClose":1,
             "cancelledByOrganization":{"41":1},
             "cancelledAllocationOrganizations":{"13":41}}""";

    private final ObjectMapper mapper = new ObjectMapper();

    @Mock private ShiftBudgetPublicationCoordinator coordinator;
    @Mock private ShiftBudgetConsumptionService consumption;
    @Mock private ShiftBudgetAllocationRepository allocations;
    @Mock private ShiftBudgetCorrectionQueryService correctionQueryService;
    @Mock private ShiftBudgetCorrectionDeltaReader correctionDeltaReader;
    @Mock private ShiftBudgetCorrectionConsistentRead consistentRead;

    private ShiftBudgetReservedPublicationCleanup cleanup;

    @BeforeEach
    void setUp() {
        cleanup = new ShiftBudgetReservedPublicationCleanup(coordinator, consumption, mapper, allocations,
                correctionQueryService, correctionDeltaReader, consistentRead);
    }

    @Test
    @DisplayName("通常の清掃: 件数と割当情報を保ち、理由内訳は空として読む")
    void 旧形式の通常清掃の確定結果を読める() throws Exception {
        var stored = committed("{\"version\":1,\"cancellation\":" + CLEANUP_CANCELLATION + "}");
        when(coordinator.execute(eq(OperationKey.cleanup(EXECUTION_ID, SCHEDULE_ID, GENERATION)), any()))
                .thenReturn(stored);

        var result = cleanup.execute(EXECUTION_ID, SCHEDULE_ID, GENERATION, Set.of(37L));

        assertThat(result.accepted()).isTrue();
        assertCleanupCancellation(result.cancellation());
        verifyNoInteractions(consumption);
    }

    @Test
    @DisplayName("遅延回収: 整合取消と通常清掃の件数・割当情報・閾値の確定額を保ち、理由内訳は空として読む")
    void 旧形式の遅延回収の確定結果を読める() throws Exception {
        var key = new ExecutionKey(EXECUTION_ID, SCHEDULE_ID, GENERATION);
        var stored = committed("{\"version\":1,\"cancellation\":" + CLEANUP_CANCELLATION
                + ",\"firstThresholdAmounts\":{\"11\":{\"80\":4000}}"
                + ",\"deferralReconciliation\":{\"cancellation\":" + RECONCILE_CANCELLATION
                + ",\"firstThresholdAmounts\":{\"13\":{\"100\":9000}}}}");
        when(coordinator.executePlannedCleanup(eq(key),
                org.mockito.ArgumentMatchers.<java.util.function.BiFunction<
                        List<com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput>,
                        List<com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput>,
                        java.util.function.Supplier<JsonNode>>>any()))
                .thenReturn(stored);
        when(coordinator.readPlannedSlots(key)).thenReturn(Optional.of(List.of(70L)));

        var result = cleanup.executePlannedDeferral(key, slots -> {
            throw new AssertionError("確定済みの清掃結果を再計算した");
        });

        assertThat(result.planned().slotIds()).containsExactly(70L);
        assertCleanupCancellation(result.planned().cleanup().cancellation());
        var reconciliation = result.reconciliation().orElseThrow();
        assertThat(reconciliation.cancellation().cancelled()).isOne();
        assertThat(reconciliation.cancellation().cancelAfterClose()).isOne();
        assertThat(reconciliation.cancellation().cancelledByOrganization()).isEqualTo(Map.of(41L, 1L));
        assertThat(reconciliation.cancellation().cancelledAllocationOrganizations()).isEqualTo(Map.of(13L, 41L));
        assertThat(reconciliation.cancellation().cancelReasonsByOrganization()).isEmpty();
        assertThat(reconciliation.firstThresholdAmounts())
                .isEqualTo(Map.of(13L, Map.of(100, new BigDecimal("9000"))));
        assertThat(cleanup.readStoredResult(stored.result()).firstThresholdAmounts())
                .isEqualTo(Map.of(11L, Map.of(80, new BigDecimal("4000"))));
        verifyNoInteractions(consumption);
    }

    private ShiftBudgetPublicationCoordinator.Result committed(String json) throws Exception {
        return new ShiftBudgetPublicationCoordinator.Result(ShiftBudgetPublicationCoordinator.Status.COMMITTED,
                mapper.readTree(json));
    }

    private static void assertCleanupCancellation(CancelOutcome cancellation) {
        assertThat(cancellation.cancelled()).isEqualTo(2);
        assertThat(cancellation.deferred()).isOne();
        assertThat(cancellation.cancelledByOrganization()).isEqualTo(Map.of(37L, 2L));
        assertThat(cancellation.cancelledAllocationOrganizations()).isEqualTo(Map.of(11L, 37L, 12L, 37L));
        assertThat(cancellation.cancelReasonsByOrganization()).isEmpty();
    }
}
