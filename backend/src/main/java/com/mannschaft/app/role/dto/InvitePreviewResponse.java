package com.mannschaft.app.role.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 招待プレビューレスポンス。未認証ユーザーにも表示可能。
 */
@Getter
@RequiredArgsConstructor
public class InvitePreviewResponse {

    private final String targetName;
    private final String targetType;
    private final String roleName;
    private final boolean isValid;
    /**
     * 招待先の slug（参加後の着地先。CMP-261010-1128 AC-20）。{@code valid} と同じ 1 回の判定が true のときだけ値を持ち、
     * 無効な招待では null（キーは常に出す）。OpenAPI でも「キーは必須・値は null 可」と示す。
     */
    @Schema(types = {"string", "null"}, requiredMode = Schema.RequiredMode.REQUIRED,
            description = "招待先の slug。valid=true のときだけ値を持ち、無効な招待では null（キーは常にある）")
    private final String targetSlug;
}
