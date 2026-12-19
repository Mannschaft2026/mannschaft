package com.mannschaft.app.social.service;

import com.mannschaft.app.auth.service.UserEligibilityQueryService;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.dto.FollowStateResponse;
import com.mannschaft.app.user.service.UserBlockQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 個人ブログ等のフォロー／解除ボタンの表示判定（{@code GET /api/v1/users/{userId}/follow-state}。CMP-261008-1704 §2.4-1）。
 *
 * <p>有効の定義は {@link UserEligibilityQueryService}（{@code status = ACTIVE} かつ {@code deleted_at IS NULL}。
 * {@code UserRowLockService#lockAll} の ACTIVE と同一）。相手が有効でない、またはどちら向きでもブロック関係があれば、
 * 理由を区別しない同一の {@code UNAVAILABLE} を返す（フォロー行が残っていても {@code following=false}）。</p>
 *
 * <p>本部品は {@code @Transactional} を付けない（auth・user・social の各ドメインの読み取り専用 Service を順に呼ぶだけで、
 * social の取引を他ドメインへ越境させない。D-3T）。運営アカウントの判定は Controller が取引の外で済ませて渡す。</p>
 */
@Component
@RequiredArgsConstructor
public class UserFollowStateReader {

    private final UserEligibilityQueryService userEligibilityQueryService;
    private final UserBlockQueryService userBlockQueryService;
    private final FollowService followService;

    /**
     * フォロー状態を返す。
     *
     * @param viewerUserId    閲覧者（ログイン中のユーザー）
     * @param targetUserId    相手
     * @param platformAccount 閲覧者が運営アカウントか（取引の外で判定済み）
     * @return フォロー状態
     */
    public FollowStateResponse getFollowState(Long viewerUserId, Long targetUserId, boolean platformAccount) {
        if (viewerUserId.equals(targetUserId)) {
            return FollowStateResponse.self();
        }
        if (platformAccount) {
            return FollowStateResponse.platformAccount();
        }
        if (!userEligibilityQueryService.findEligibleUserIds(List.of(targetUserId)).contains(targetUserId)
                || !userBlockQueryService.findBlockedCounterparts(viewerUserId, List.of(targetUserId)).isEmpty()) {
            return FollowStateResponse.unavailable();
        }
        return FollowStateResponse.followable(
                followService.isFollowing(FollowerType.USER.name(), targetUserId, viewerUserId));
    }
}
