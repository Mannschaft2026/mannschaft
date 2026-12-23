package com.mannschaft.app.cms.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mannschaft.app.cms.Visibility;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.OffsetDateTime;

/**
 * 掲載申請の承認の要求（CMP-261207-0834。{@code PATCH /api/v1/blog/publication-requests/{id}/approve}）。
 *
 * <p>{@code version} は申請の楽観的ロックの値（不一致は 409 {@code CMS_009}）。{@code visibility} は写しの閲覧範囲で、
 * 申請と同じ 6 つだけを受け付ける。{@code scheduledAt} はオフセット付きの日時で、指定すると予約掲載になる
 * （現在以前は 400。既に写しがある申請〔再申請〕では指定できない＝裁定 Q2=(b)）。</p>
 */
@Getter
@RequiredArgsConstructor
public class PublicationRequestApproveRequest {

    @NotNull
    private final Integer version;

    @NotNull
    private final Visibility visibility;

    /** 掲載の予約日時（省略で承認と同時に掲載）。 */
    private final OffsetDateTime scheduledAt;

    /** 閲覧範囲が掲載で受け付ける値であること。 */
    @JsonIgnore
    @Schema(hidden = true)
    @AssertTrue(message = "{cms.validation.publication_visibility}")
    public boolean isVisibilityAllowed() {
        return visibility == null || PublicationRequestApplyRequest.PUBLICATION_VISIBILITIES.contains(visibility);
    }
}
