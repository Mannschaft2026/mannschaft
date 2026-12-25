package com.mannschaft.app.admin.batch;

import com.mannschaft.app.admin.service.MaintenanceScheduleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/** {@link MaintenanceModeTransitionBatch} の件数と、失敗した予定の扱い。遷移そのものは実 DB の IT で確かめる。 */
@DisplayName("MaintenanceModeTransitionBatch 単体テスト")
class MaintenanceModeTransitionBatchTest {

    private static final ZoneId JST = ZoneId.of("Asia/Tokyo");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 3, 0);

    @Test
    @DisplayName("1件の予定の失敗で後の予定を止めず、実際に遷移した件数だけを返す")
    void 一件の失敗で後の予定を止めない() {
        MaintenanceScheduleService schedules = mock(MaintenanceScheduleService.class);
        given(schedules.findDueScheduleIds(NOW)).willReturn(List.of(1L, 2L, 3L));
        given(schedules.transitionIfDue(1L, NOW)).willThrow(new IllegalStateException("更新の失敗"));
        given(schedules.transitionIfDue(2L, NOW)).willReturn(false);
        given(schedules.transitionIfDue(3L, NOW)).willReturn(true);

        Integer transitioned = new MaintenanceModeTransitionBatch(schedules, Clock.fixed(NOW.atZone(JST).toInstant(), JST))
                .runBatch();

        assertThat(transitioned).isEqualTo(1);
    }
}
