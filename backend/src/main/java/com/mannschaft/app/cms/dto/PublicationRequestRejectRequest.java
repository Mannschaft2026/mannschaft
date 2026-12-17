package com.mannschaft.app.cms.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 掲載申請の却下の要求（CMP-261207-0834。{@code PATCH /api/v1/blog/publication-requests/{id}/reject}）。
 *
 * <p>却下理由は必須（空・空白だけは 400）で 500 文字まで。{@code version} の不一致は 409 {@code CMS_009}。</p>
 */
@Getter
@RequiredArgsConstructor
public class PublicationRequestRejectRequest {

    @NotNull
    private final Integer version;

    @NotBlank
    @Size(max = 500)
    private final String rejectionReason;
}
