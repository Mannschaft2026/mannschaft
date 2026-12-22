package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeService.PurgeSummary;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeService.RestoreSummary;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261125-2115 検分差し戻し（軽微）— 既存の重なり割当の一回きり削除の<b>入口</b>
 * {@link ShiftOverlapAssignmentPurgeBatchService} の単体テスト。
 *
 * <ul>
 *   <li>実行日は JST で決める（UTC の 15:00 が JST の日付の境目）</li>
 *   <li>部分失敗（失敗したシフト表・後始末が未了の組）があれば例外にして batch_job_logs を FAILED にし、
 *       エラーメッセージに件数とシフト表の ID を残す</li>
 *   <li>復元は起動した操作者（SYSTEM_ADMIN）を履歴の割当者にする。操作者が取れなければ何もせず失敗にする</li>
 * </ul>
 */
@DisplayName("CMP-261125-2115 重なり割当削除バッチの入口")
class ShiftOverlapAssignmentPurgeBatchServiceTest {

    private final ShiftOverlapAssignmentPurgeService purgeService = mock(ShiftOverlapAssignmentPurgeService.class);

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private ShiftOverlapAssignmentPurgeBatchService at(String instant) {
        return new ShiftOverlapAssignmentPurgeBatchService(purgeService,
                Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("UTC 15:00 ちょうど（JST 翌日 0:00）は JST の翌日を実行日にする")
    void JSTの日付境界_翌日() {
        LocalDate expected = LocalDate.of(2026, 12, 2);
        when(purgeService.purge(expected)).thenReturn(new PurgeSummary(3, 1, List.of(), 3, 0));

        at("2026-12-01T15:00:00Z").purge();

        verify(purgeService).purge(expected);
    }

    @Test
    @DisplayName("UTC 14:59:59（JST 23:59:59）は JST の当日を実行日にする")
    void JSTの日付境界_当日() {
        LocalDate expected = LocalDate.of(2026, 12, 1);
        when(purgeService.purge(expected)).thenReturn(new PurgeSummary(0, 0, List.of(), 0, 0));

        at("2026-12-01T14:59:59Z").purge();

        verify(purgeService).purge(expected);
    }

    @Test
    @DisplayName("部分失敗があれば例外にし、失敗したシフト表の ID と後始末未了の件数をメッセージに残す（batch_job_logs が FAILED になる）")
    void 部分失敗は例外で残す() {
        LocalDate today = LocalDate.of(2026, 12, 2);
        when(purgeService.purge(today)).thenReturn(new PurgeSummary(5, 0, List.of(11L, 42L), 4, 2));

        assertThatThrownBy(() -> at("2026-12-02T01:00:00Z").purge())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("[11, 42]")
                .hasMessageContaining("2");
    }

    @Test
    @DisplayName("復元は起動した操作者を割当者として渡す")
    void 復元は操作者を渡す() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("99", null, List.of()));
        when(purgeService.restore(99L, LocalDate.of(2026, 12, 2))).thenReturn(new RestoreSummary(1, 0, 0, 0, 0));

        at("2026-12-02T01:00:00Z").restore();

        verify(purgeService).restore(99L, LocalDate.of(2026, 12, 2));
    }

    @Test
    @DisplayName("操作者が取れない（非同期起動など）なら復元せずに失敗にする（割当者を偽らない）")
    void 操作者が取れなければ復元しない() {
        assertThatThrownBy(() -> at("2026-12-02T01:00:00Z").restore())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sync=true");
        verifyNoInteractions(purgeService);
    }
}
