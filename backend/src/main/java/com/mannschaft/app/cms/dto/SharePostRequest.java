package com.mannschaft.app.cms.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * ブログ記事共有リクエストDTO。
 *
 * <p>共有先は teamId・organizationId のちょうど一方（DB の chk_blog_share_scope は XOR）。
 * どちらも未指定、または両方指定は 400 の入力検証エラーにする（CMP-261202-1738）。
 * 共有先の門（BlogShareTargetGuard）より前に判定するため、共有先の存否のオラクルにならない。</p>
 */
@Getter
@RequiredArgsConstructor
public class SharePostRequest {

    private final Long teamId;
    private final Long organizationId;

    /** teamId・organizationId のちょうど一方だけが指定されていること。 */
    @JsonIgnore
    @Schema(hidden = true)
    @AssertTrue(message = "{cms.validation.share_target_exactly_one}")
    public boolean isShareTargetExactlyOne() {
        return (teamId != null) != (organizationId != null);
    }
}
