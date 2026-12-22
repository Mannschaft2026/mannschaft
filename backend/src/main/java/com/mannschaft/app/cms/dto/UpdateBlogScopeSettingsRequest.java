package com.mannschaft.app.cms.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * チーム／組織のブログ設定の更新要求（CMP-261207-0833）。
 *
 * <p>{@code version} は直前の取得で受け取った値（設定の行がまだ無いときは 0）。一致しなければ 409（CMS_009）。</p>
 */
@Getter
@RequiredArgsConstructor
public class UpdateBlogScopeSettingsRequest {

    @NotNull
    private final Boolean publicationAutoApprove;

    @NotNull
    @Min(0)
    private final Integer version;
}
