package com.mannschaft.app.reservation.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.mannschaft.app.reservation.ApprovalMode;
import com.mannschaft.app.reservation.ReservationDayOfWeek;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalTime;

/**
 * 週間テンプレート部分更新リクエストDTO（F03.4.2 §4 PATCH）。
 *
 * <p>null = 据え置き。{@code clearLineId=true} で共通枠テンプレへ戻す
 * （親の {@code clearApprovalMode} と同形）。{@code clearStaffUserId=true} で担当スタッフを外す（CMP-261216-1048）。
 * <b>更新は既生成枠へ遡及しない</b>（§5.4）。</p>
 */
@Getter
public class UpdateSlotTemplateRequest {

    public UpdateSlotTemplateRequest(String name, Long lineId, Boolean clearLineId, ReservationDayOfWeek dayOfWeek,
            LocalTime startTime, LocalTime endTime, Integer capacity, Long staffUserId, String title,
            BigDecimal price, ApprovalMode approvalMode, Boolean isActive) {
        this(name, lineId, clearLineId, dayOfWeek, startTime, endTime, capacity, staffUserId, title, price,
                approvalMode, isActive, null, null);
    }

    public UpdateSlotTemplateRequest(String name, Long lineId, Boolean clearLineId, ReservationDayOfWeek dayOfWeek,
            LocalTime startTime, LocalTime endTime, Integer capacity, Long staffUserId, String title,
            BigDecimal price, ApprovalMode approvalMode, Boolean isActive, Boolean endsNextDay) {
        this(name, lineId, clearLineId, dayOfWeek, startTime, endTime, capacity, staffUserId, title, price,
                approvalMode, isActive, endsNextDay, null);
    }

    @JsonCreator
    public UpdateSlotTemplateRequest(@JsonProperty("name") String name, @JsonProperty("lineId") Long lineId,
            @JsonProperty("clearLineId") Boolean clearLineId, @JsonProperty("dayOfWeek") ReservationDayOfWeek dayOfWeek,
            @JsonProperty("startTime") LocalTime startTime, @JsonProperty("endTime") LocalTime endTime,
            @JsonProperty("capacity") Integer capacity, @JsonProperty("staffUserId") Long staffUserId,
            @JsonProperty("title") String title, @JsonProperty("price") BigDecimal price,
            @JsonProperty("approvalMode") ApprovalMode approvalMode, @JsonProperty("isActive") Boolean isActive,
            @JsonProperty("endsNextDay") Boolean endsNextDay,
            @JsonProperty("clearStaffUserId") Boolean clearStaffUserId) {
        this.name = name; this.lineId = lineId; this.clearLineId = clearLineId; this.dayOfWeek = dayOfWeek;
        this.startTime = startTime; this.endTime = endTime; this.capacity = capacity; this.staffUserId = staffUserId;
        this.title = title; this.price = price; this.approvalMode = approvalMode; this.isActive = isActive;
        this.endsNextDay = endsNextDay;
        this.clearStaffUserId = clearStaffUserId;
    }

    @Size(max = 100)
    private final String name;

    /** 対象ラインの変更。null = 据え置き（共通枠へ戻すには clearLineId=true）。 */
    private final Long lineId;

    /** true でラインの指定を解除し共通枠テンプレへ戻す。 */
    private final Boolean clearLineId;

    private final ReservationDayOfWeek dayOfWeek;

    private final LocalTime startTime;

    private final LocalTime endTime;

    @Min(1)
    @Max(99)
    private final Integer capacity;

    /**
     * 担当スタッフの変更。null = 据え置き（外すには clearStaffUserId=true）。指定があれば、変えていなくても
     * 担当者になれる人かを毎回検証し、なれない人は 422 RESERVATION_057（CMP-261216-1048）。
     */
    private final Long staffUserId;

    /**
     * true で担当スタッフを外す（CMP-261216-1048）。clearLineId と同じく <b>clear が優先</b>し、
     * 同時に送られた staffUserId は無視する（検証もしない）。
     */
    @Schema(description = "true で担当スタッフを外す。staffUserId より優先し、同時に送られた staffUserId は検証しない")
    private final Boolean clearStaffUserId;

    @Size(max = 200)
    private final String title;

    @DecimalMin("0")
    private final BigDecimal price;

    private final ApprovalMode approvalMode;

    /** isActive の切替（生成対象 ON/OFF）。null = 据え置き。 */
    private final Boolean isActive;

    private final Boolean endsNextDay;
}
