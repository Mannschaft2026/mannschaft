package com.mannschaft.app.admin.maintenance;

import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.dto.PublicMaintenanceStatusResponse;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import com.mannschaft.app.admin.service.MaintenanceModeSnapshot;
import com.mannschaft.app.admin.service.MaintenanceModeStateHolder;
import com.mannschaft.app.admin.service.PublicMaintenanceStatusService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * CMP-261224-2207 試練: DB への接続そのものができないときの公開 API（AC-27）。
 *
 * <p>表が読めない障害は {@code MaintenanceModeSwitchIT} が実 DB で見る。接続できないときはトランザクションの
 * 開始で失敗し、例外の系統が違うため、ここで両方を見る。</p>
 */
@DisplayName("稼働モード: 予定を読めないときの公開状態（AC-27）")
class PublicMaintenanceStatusServiceTest {

    private final MaintenanceModeStateHolder holder = mock(MaintenanceModeStateHolder.class);
    private final AdminMaintenanceScheduleRepository schedules = mock(AdminMaintenanceScheduleRepository.class);
    private final PublicMaintenanceStatusService service =
            new PublicMaintenanceStatusService(holder, schedules, Clock.systemUTC());

    static Stream<RuntimeException> failures() {
        return Stream.of(new CannotCreateTransactionException("接続できない"),
                new DataAccessResourceFailureException("読めない"));
    }

    @ParameterizedTest
    @MethodSource("failures")
    @DisplayName("AC-27: 予定を読めなくても、現在のモードと終了予定を返し、予告は空にする")
    void AC27_予定を読めなければ予告は空(RuntimeException failure) {
        Instant endsAt = Instant.parse("2034-05-10T02:00:00Z");
        given(holder.current()).willReturn(new MaintenanceModeSnapshot(SystemOperationMode.READ_ONLY, 1L, endsAt));
        given(schedules.findByStatusAndStartsAtBetweenOrderByStartsAtAsc(any(), any(), any())).willThrow(failure);

        PublicMaintenanceStatusResponse status = service.getStatus();

        assertThat(status).usingRecursiveComparison().isEqualTo(
                new PublicMaintenanceStatusResponse("READ_ONLY", endsAt, List.of()));
    }
}
