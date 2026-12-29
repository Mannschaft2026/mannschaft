package com.mannschaft.app.admin.batch;

import com.mannschaft.app.admin.service.MaintenanceScheduleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.willReturn;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** {@link MaintenanceModeTransitionBatch} の件数と、失敗した予定の扱い。遷移そのものは実 DB の IT で確かめる。 */
@DisplayName("MaintenanceModeTransitionBatch 単体テスト")
class MaintenanceModeTransitionBatchTest {

    private static final ZoneId JST = ZoneId.of("Asia/Tokyo");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 3, 0);
    private static final RuntimeException CAUSE = new IllegalStateException("更新の失敗");

    private final MaintenanceScheduleService schedules = mock(MaintenanceScheduleService.class);
    private final MaintenanceModeTransitionBatch batch = new MaintenanceModeTransitionBatch(
            schedules, Clock.fixed(NOW.atZone(JST).toInstant(), JST));

    @Test
    @DisplayName("見送りを除き、実際に遷移した件数だけを返す")
    void 遷移した件数を返す() {
        due(2L, 3L);
        succeeds(2L, false);
        succeeds(3L, true);

        assertThat(batch.runBatch()).isEqualTo(1);
    }

    @Test
    @DisplayName("1件が失敗しても後の予定を処理し、全件の処理後に原因付きの例外を投げる")
    void 一件の失敗で後の予定を止めず最後に投げる() {
        due(1L, 2L, 3L);
        fails(1L);
        succeeds(2L, false);
        succeeds(3L, true);

        assertThatThrownBy(batch::runBatch).hasCause(CAUSE).hasMessageContaining("[1]");

        verify(schedules).transitionIfDue(2L, NOW);
        verify(schedules).transitionIfDue(3L, NOW);
    }

    @Test
    @DisplayName("複数の予定が同時に失敗し始めたら、例外は1つで、すべての予定の ID と原因を持つ")
    void 複数の失敗をまとめる() {
        RuntimeException other = new IllegalArgumentException("別の失敗");
        due(1L, 2L);
        fails(1L);
        willThrow(other).given(schedules).transitionIfDue(2L, NOW);

        assertThatThrownBy(batch::runBatch).hasCause(CAUSE).hasMessageContaining("[1, 2]").hasSuppressedException(other);
    }

    @Test
    @DisplayName("同じ予定が失敗し続ける間は2回目から投げず、処理できた件数を返す")
    void 失敗中の予定では投げない() {
        due(1L, 2L);
        fails(1L);
        succeeds(2L, true);
        assertThatThrownBy(batch::runBatch).hasCause(CAUSE);

        assertThat(batch.runBatch()).isEqualTo(1);
        assertThat(batch.runBatch()).isEqualTo(1);
        verify(schedules, times(3)).transitionIfDue(1L, NOW);
    }

    @Test
    @DisplayName("失敗中の予定があっても、別の予定が新しく失敗したら投げる")
    void 別の予定の新しい失敗は投げる() {
        due(1L);
        fails(1L);
        assertThatThrownBy(batch::runBatch).hasCause(CAUSE);

        due(1L, 2L);
        RuntimeException other = new IllegalArgumentException("別の失敗");
        willThrow(other).given(schedules).transitionIfDue(2L, NOW);

        assertThatThrownBy(batch::runBatch).hasCause(other).hasMessageContaining("[2]");
    }

    @ParameterizedTest(name = "遷移した={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("失敗中の予定を処理できたら忘れ、後でまた失敗したら改めて投げる")
    void 回復後の再失敗は投げる(boolean transitioned) {
        due(1L);
        fails(1L);
        assertThatThrownBy(batch::runBatch).hasCause(CAUSE);
        succeeds(1L, transitioned);
        assertThat(batch.runBatch()).isEqualTo(transitioned ? 1 : 0);

        fails(1L);

        assertThatThrownBy(batch::runBatch).hasCause(CAUSE);
    }

    @Test
    @DisplayName("失敗中の予定が取消・延期などで対象から外れたら忘れ、後でまた失敗したら改めて投げる")
    void 対象から外れたら忘れる() {
        due(1L);
        fails(1L);
        assertThatThrownBy(batch::runBatch).hasCause(CAUSE);
        due();
        assertThat(batch.runBatch()).isZero();

        due(1L);

        assertThatThrownBy(batch::runBatch).hasCause(CAUSE);
    }

    private void due(Long... ids) {
        willReturn(List.of(ids)).given(schedules).findDueScheduleIds(NOW);
    }

    private void fails(Long id) {
        willThrow(CAUSE).given(schedules).transitionIfDue(id, NOW);
    }

    private void succeeds(Long id, boolean transitioned) {
        willReturn(transitioned).given(schedules).transitionIfDue(id, NOW);
    }
}
