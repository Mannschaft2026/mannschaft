package com.mannschaft.app.social.dto;

/**
 * {@code GET /api/v1/users/{userId}/follow-state} の応答（CMP-261008-1704 軍議案 §2.4-1）。
 *
 * <p>{@code reason} は {@code SELF}（自分自身）・{@code PLATFORM_ACCOUNT}（閲覧者が運営アカウント）・
 * {@code UNAVAILABLE}（相手が有効でない、またはどちら向きかのブロック関係がある）・{@code null}（フォロー可能）。
 * {@code UNAVAILABLE} の応答はどの理由でも完全に同一で、相手の状態やブロックの向きを推測させない。</p>
 *
 * @param following 閲覧者が相手を USER→USER でフォローしているか（{@code UNAVAILABLE} では常に {@code false}）
 * @param canFollow フォロー／解除の操作を出してよいか
 * @param reason    操作を出さない理由（出してよいなら {@code null}）
 */
public record FollowStateResponse(boolean following, boolean canFollow, String reason) {

    /** 自分自身。 */
    public static final String REASON_SELF = "SELF";
    /** 閲覧者が運営アカウント（SYSTEM_ADMIN）。 */
    public static final String REASON_PLATFORM_ACCOUNT = "PLATFORM_ACCOUNT";
    /** 相手が有効でない、またはブロック関係がある（理由は区別しない）。 */
    public static final String REASON_UNAVAILABLE = "UNAVAILABLE";

    public static FollowStateResponse self() {
        return new FollowStateResponse(false, false, REASON_SELF);
    }

    public static FollowStateResponse platformAccount() {
        return new FollowStateResponse(false, false, REASON_PLATFORM_ACCOUNT);
    }

    public static FollowStateResponse unavailable() {
        return new FollowStateResponse(false, false, REASON_UNAVAILABLE);
    }

    public static FollowStateResponse followable(boolean following) {
        return new FollowStateResponse(following, true, null);
    }
}
