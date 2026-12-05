package com.mannschaft.app.committee.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteePurposeTag;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDate;

/**
 * 委員会の縮小表示（非委員の組織メンバー向け。詳細・一覧の両方で使う）。
 *
 * <p>常に返すのは {@code id}・{@code organizationId}・{@code name}・{@code viewLevel} だけ。
 * そのほかの項目は、委員会が開示を選んだものだけを返し、隠す項目は値が空でなくてもキーごと出さない
 * （{@link JsonInclude.Include#NON_NULL}）。作成者・default*・archivedAt・createdAt・updatedAt・
 * visibilityToOrg・開示設定そのもの・人数・自分のロールは決して含めない。</p>
 */
@Getter
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class CommitteeLimitedResponse implements CommitteeDetailView, CommitteeListItem {

    private Long id;
    private Long organizationId;
    private String name;

    /** 開示を選んだ場合だけ入る。 */
    private CommitteeStatus status;
    private LocalDate startDate;
    private LocalDate endDate;
    private CommitteePurposeTag purposeTag;
    private String description;

    /** 表示段階。この DTO は常に縮小表示（LIMITED）。 */
    @Schema(allowableValues = {"LIMITED"}, requiredMode = Schema.RequiredMode.REQUIRED)
    @Override
    public String getViewLevel() {
        return CommitteeViewLevel.LIMITED.name();
    }

    /**
     * 委員会の開示設定に従って縮小表示を組み立てる。
     * NAME_AND_PURPOSE では目的タグと説明文を開示フラグに関係なく常に出す。
     */
    public static CommitteeLimitedResponse of(CommitteeEntity entity) {
        boolean alwaysPurpose = CommitteeVisibility.NAME_AND_PURPOSE.equals(entity.getVisibilityToOrg());
        CommitteeLimitedResponseBuilder builder = CommitteeLimitedResponse.builder()
                .id(entity.getId())
                .organizationId(entity.getOrganizationId())
                .name(entity.getName());
        if (entity.isDiscloseStatus()) {
            builder.status(entity.getStatus());
        }
        if (entity.isDisclosePeriod()) {
            builder.startDate(entity.getStartDate()).endDate(entity.getEndDate());
        }
        if (alwaysPurpose || entity.isDisclosePurposeTag()) {
            builder.purposeTag(entity.getPurposeTag());
        }
        if (alwaysPurpose || entity.isDiscloseDescription()) {
            builder.description(entity.getDescription());
        }
        return builder.build();
    }
}
