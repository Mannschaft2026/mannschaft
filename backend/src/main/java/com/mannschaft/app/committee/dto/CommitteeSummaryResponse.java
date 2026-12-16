package com.mannschaft.app.committee.dto;

import com.mannschaft.app.committee.entity.CommitteePurposeTag;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 委員会一覧表示用の軽量レスポンス DTO（全項目表示）。
 *
 * <p>現役委員と組織 ADMIN / DEPUTY_ADMIN の行に使う。非委員の行は {@link CommitteeLimitedResponse}。</p>
 */
@Getter
@Builder
public final class CommitteeSummaryResponse implements CommitteeListItem {

    private Long id;
    private String name;
    private CommitteeStatus status;
    private CommitteeVisibility visibilityToOrg;
    private CommitteePurposeTag purposeTag;
    private LocalDate startDate;
    private LocalDate endDate;
    private Integer memberCount;
    private CommitteeRole myRole;
    private LocalDateTime createdAt;

    /** 表示段階。この DTO は常に全項目表示（FULL）。 */
    @Schema(allowableValues = {"FULL"}, requiredMode = Schema.RequiredMode.REQUIRED)
    @Override
    public String getViewLevel() {
        return CommitteeViewLevel.FULL.name();
    }
}
