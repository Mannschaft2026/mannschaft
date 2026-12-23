package com.mannschaft.app.role.dto;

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
     * 無効な招待では null（キーは常に出す）。
     */
    private final String targetSlug;
}
