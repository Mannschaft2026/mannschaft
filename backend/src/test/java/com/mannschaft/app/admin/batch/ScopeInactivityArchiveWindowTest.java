package com.mannschaft.app.admin.batch;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ScopeInactivityArchiveWindowTest {
    private static ScopeInactivityArchiveWindow at(String instant) {
        return ScopeInactivityArchiveWindow.from(Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("12暦月ちょうどは対象外、直前は対象、直後は対象外")
    void cutoffIsStrict() {
        var window = at("2026-11-30T18:00:00Z"); // JST 12月1日03時
        var cutoff = LocalDateTime.of(2025, 12, 1, 3, 0);
        assertThat(window.cutoff()).isEqualTo(cutoff);
        // 純粋比較の1ns境界。MySQL日時精度の境界検証は実DB試験が担当する。
        assertThat(window.isInactive(cutoff.minusNanos(1))).isTrue();
        assertThat(window.isInactive(cutoff)).isFalse();
        assertThat(window.isInactive(cutoff.plusNanos(1))).isFalse();
    }

    @Test
    @DisplayName("ログインなしは1970年1月1日の壁時計と同じ扱い")
    void noLoginUsesEpochWallClock() {
        var window = at("1970-12-31T15:00:00Z"); // JST 1971年1月1日00時
        var sentinel = LocalDateTime.of(1970, 1, 1, 0, 0);
        assertThat(window.cutoff()).isEqualTo(sentinel);
        assertThat(window.isInactive(sentinel)).isFalse();
        assertThat(window.isInactive(null)).isFalse();
        assertThat(at("1971-01-01T15:00:00Z").isInactive(null)).isTrue();
    }

    @Test
    @DisplayName("月末と閏日の12暦月前を暦に従って求める")
    void monthEndAndLeapDay() {
        var marchEnd = at("2028-03-30T15:00:00Z"); // JST 3月31日
        assertThat(marchEnd.cutoff()).isEqualTo(LocalDateTime.of(2027, 3, 31, 0, 0));
        var leapDay = at("2028-02-28T15:00:00Z"); // JST 2月29日
        assertThat(leapDay.cutoff()).isEqualTo(LocalDateTime.of(2027, 2, 28, 0, 0));
        assertThat(leapDay.isInactive(leapDay.cutoff())).isFalse();
        assertThat(leapDay.isInactive(leapDay.cutoff().minusNanos(1))).isTrue();
    }

    @Test
    @DisplayName("固定Clockの瞬間をサーバーのJST業務日へ変換する")
    void businessDateUsesServerZone() {
        var clock = Clock.fixed(Instant.parse("2026-11-30T15:00:00Z"), ZoneOffset.UTC);
        assertThat(UserZoneLocalDateTimeParser.SERVER_ZONE.getId()).isEqualTo("Asia/Tokyo");
        var window = ScopeInactivityArchiveWindow.from(clock);
        assertThat(window.businessDate()).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(window.cutoff()).isEqualTo(LocalDateTime.of(2025, 12, 1, 0, 0));
    }
}
