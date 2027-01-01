package com.mannschaft.app.reservation.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mannschaft.app.reservation.ReservationBlockedResourceType;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;

import java.time.LocalDate;
import java.time.LocalTime;

/**
 * ブロック時間（予約不可枠）作成・更新リクエストDTO。
 *
 * <p>外部入力は {@code @JsonCreator} から受け取り、認可済みのチームと世代は
 * 予約管理コントローラで作るコピーにだけ付ける。</p>
 *
 * <p>機能B: {@code resourceType} / {@code resourceId} を追加。{@code resourceType} は
 * 文字列（{@code TEAM} / {@code STAFF}・将来 {@code LINE}/{@code RESOURCE}）で受け、
 * <b>既定値の適用と正規化は Service 層</b>で行う（final DTO は既定値を表現できず
 * 未指定＝{@code null} になるため）。</p>
 */
@Getter
public class BlockedTimeRequest {

    public BlockedTimeRequest(LocalDate blockedDate, LocalTime startTime, LocalTime endTime,
                              String reason, ReservationBlockedResourceType resourceType, Long resourceId) {
        this(blockedDate, startTime, endTime, reason, resourceType, resourceId, false);
    }

    @JsonCreator
    public BlockedTimeRequest(LocalDate blockedDate, LocalTime startTime, LocalTime endTime,
                              String reason, ReservationBlockedResourceType resourceType, Long resourceId,
                              Boolean endsNextDay) {
        this(blockedDate, startTime, endTime, reason, resourceType, resourceId, endsNextDay, null);
    }

    private BlockedTimeRequest(LocalDate blockedDate, LocalTime startTime, LocalTime endTime,
                               String reason, ReservationBlockedResourceType resourceType, Long resourceId,
                               Boolean endsNextDay, AuthorizedTeam authorizedTeam) {
        this.authorizedTeam = authorizedTeam;
        this.blockedDate = blockedDate;
        this.startTime = startTime;
        this.endTime = endTime;
        this.reason = reason;
        this.resourceType = resourceType;
        this.resourceId = resourceId;
        this.endsNextDay = endsNextDay;
    }

    @Getter(onMethod_ = {@JsonIgnore, @Schema(hidden = true)})
    @JsonIgnore
    @Schema(hidden = true)
    private final AuthorizedTeam authorizedTeam;

    @JsonIgnore
    @Schema(hidden = true)
    public BlockedTimeRequest authorizedFor(Long teamId, long expectedGeneration) {
        return new BlockedTimeRequest(blockedDate, startTime, endTime, reason, resourceType, resourceId,
                endsNextDay, new AuthorizedTeam(teamId, expectedGeneration));
    }

    public record AuthorizedTeam(Long teamId, long generation) {
    }

    @NotNull
    private final LocalDate blockedDate;

    private final LocalTime startTime;

    private final LocalTime endTime;

    @Size(max = 200)
    private final String reason;

    /**
     * 対象軸。{@code TEAM} / {@code STAFF}（将来 {@code LINE}/{@code RESOURCE}）。
     * 未指定（null）は Service 層で {@code TEAM} に正規化する。
     * 不正な文字列は Jackson の enum バインドで 400（{@code HttpMessageNotReadableException}）。
     */
    private final ReservationBlockedResourceType resourceType;

    /**
     * {@code resourceType='STAFF'} のときの対象スタッフ {@code staff_user_id}（必須）。
     * {@code TEAM} のときは Service 層で null に正規化する。
     */
    private final Long resourceId;

    /** 終了時刻を翌日として扱うか。省略時は false。 */
    private final Boolean endsNextDay;
}
