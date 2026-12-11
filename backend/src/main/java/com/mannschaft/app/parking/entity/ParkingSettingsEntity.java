package com.mannschaft.app.parking.entity;

import com.mannschaft.app.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.experimental.SuperBuilder;
import lombok.Builder;
import lombok.experimental.SuperBuilder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 駐車場設定エンティティ。スコープごとの設定値を管理する。
 */
@Entity
@Table(name = "parking_settings")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class ParkingSettingsEntity extends BaseEntity {

    @Column(nullable = false, length = 20)
    private String scopeType;

    @Column(nullable = false)
    private Long scopeId;

    @Column(nullable = false)
    @Builder.Default
    private Integer maxSpacesPerUser = 1;

    @Column(nullable = false)
    @Builder.Default
    private Integer maxVisitorReservationsPerDay = 2;

    @Column(nullable = false)
    @Builder.Default
    private Integer visitorReservationMaxDaysAhead = 30;

    @Column(nullable = false)
    @Builder.Default
    private Boolean visitorReservationRequiresApproval = true;

    /**
     * 来場者予約のチェックイン・完了を予約者本人にも許可するか（CMP-261209-0440）。
     * false なら ADMIN / MANAGE_PARKING 保有者（受付・管理者）だけが操作できる。
     */
    @Column(nullable = false)
    @Builder.Default
    private Boolean visitorSelfCheckInAllowed = true;

    /**
     * 設定を更新する。
     */
    public void update(Integer maxSpacesPerUser, Integer maxVisitorReservationsPerDay,
                       Integer visitorReservationMaxDaysAhead, Boolean visitorReservationRequiresApproval) {
        this.maxSpacesPerUser = maxSpacesPerUser;
        this.maxVisitorReservationsPerDay = maxVisitorReservationsPerDay;
        this.visitorReservationMaxDaysAhead = visitorReservationMaxDaysAhead;
        this.visitorReservationRequiresApproval = visitorReservationRequiresApproval;
    }

    /**
     * 来場者予約の本人チェックイン・完了の可否を変更する。null は「指定なし」として現在値を保つ（CMP-261209-0440）。
     */
    public void changeVisitorSelfCheckInAllowed(Boolean visitorSelfCheckInAllowed) {
        if (visitorSelfCheckInAllowed != null) {
            this.visitorSelfCheckInAllowed = visitorSelfCheckInAllowed;
        }
    }
}
