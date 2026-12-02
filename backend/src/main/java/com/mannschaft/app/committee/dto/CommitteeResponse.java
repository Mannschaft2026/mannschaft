package com.mannschaft.app.committee.dto;

import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteePurposeTag;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import com.mannschaft.app.committee.entity.ConfirmationMode;
import com.mannschaft.app.committee.entity.DistributionScope;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 委員会詳細レスポンス DTO（全項目表示）。
 *
 * <p>現役委員（親組織に在籍）と組織 ADMIN / DEPUTY_ADMIN に返す。非委員には
 * {@link CommitteeLimitedResponse}（縮小表示）を返す。両者は {@code viewLevel} で見分ける。</p>
 */
@Getter
@Builder(toBuilder = true)
public final class CommitteeResponse implements CommitteeDetailView, CommitteeListItem {

    private Long id;
    private Long organizationId;
    private String name;
    private String description;
    private CommitteePurposeTag purposeTag;
    private LocalDate startDate;
    private LocalDate endDate;
    private CommitteeStatus status;
    private CommitteeVisibility visibilityToOrg;
    private ConfirmationMode defaultConfirmationMode;
    private boolean defaultAnnouncementEnabled;
    private DistributionScope defaultDistributionScope;
    private LocalDateTime archivedAt;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 非委員の組織メンバーに状態を見せるか */
    private boolean discloseStatus;
    /** 非委員の組織メンバーに活動期間を見せるか */
    private boolean disclosePeriod;
    /** 非委員の組織メンバーに目的タグを見せるか */
    private boolean disclosePurposeTag;
    /** 非委員の組織メンバーに説明文を見せるか */
    private boolean discloseDescription;

    /** ログインユーザーのロール（非メンバーの場合は null） */
    private CommitteeRole myRole;

    /** 表示段階。この DTO は常に全項目表示（FULL）。 */
    @Schema(allowableValues = {"FULL"}, requiredMode = Schema.RequiredMode.REQUIRED)
    @Override
    public String getViewLevel() {
        return CommitteeViewLevel.FULL.name();
    }

    /**
     * CommitteeEntity から CommitteeResponse を生成する。
     * myRole は後から {@link CommitteeResponseBuilder#myRole(CommitteeRole)} でセットする。
     */
    public static CommitteeResponse of(CommitteeEntity entity) {
        return CommitteeResponse.builder()
                .id(entity.getId())
                .organizationId(entity.getOrganizationId())
                .name(entity.getName())
                .description(entity.getDescription())
                .purposeTag(entity.getPurposeTag())
                .startDate(entity.getStartDate())
                .endDate(entity.getEndDate())
                .status(entity.getStatus())
                .visibilityToOrg(entity.getVisibilityToOrg())
                .defaultConfirmationMode(entity.getDefaultConfirmationMode())
                .defaultAnnouncementEnabled(entity.isDefaultAnnouncementEnabled())
                .defaultDistributionScope(entity.getDefaultDistributionScope())
                .archivedAt(entity.getArchivedAt())
                .createdBy(entity.getCreatedBy())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .discloseStatus(entity.isDiscloseStatus())
                .disclosePeriod(entity.isDisclosePeriod())
                .disclosePurposeTag(entity.isDisclosePurposeTag())
                .discloseDescription(entity.isDiscloseDescription())
                .build();
    }
}
