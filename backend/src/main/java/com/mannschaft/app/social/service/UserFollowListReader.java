package com.mannschaft.app.social.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.social.FollowListVisibility;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.SocialErrorCode;
import com.mannschaft.app.social.dto.FollowResponse;
import com.mannschaft.app.social.repository.FollowRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 他ユーザーのフォロー中・フォロワー一覧の読み出し口（陣 A3-4 追補。検分 M3・M4）。
 *
 * <p>閉鎖中（先行リリース）は個人→チーム/組織のフォローが範囲外なので、種別が USER の関係だけを DB 側で絞って返す
 * （{@link FollowService#getFollowing}・{@link FollowService#getFollowers} の {@code usersOnly}）。開放中は従来の
 * {@link FollowService#getUserFollowing}・{@link FollowService#getUserFollowers} をそのまま使う。</p>
 *
 * <p>FollowService の公開メソッドの署名・コンストラクタは D-3 / D-5 の凍結の鍵に含まれるため変えず、閉鎖の判定
 * （{@link ExtendedScopeGate}）はこの別部品がコンストラクタ注入で持つ。閉鎖中の公開設定の判定は
 * {@code FollowService#checkFollowListAccess} と同じ規則（本人は常に可・PUBLIC は可・FRIENDS_ONLY は相互フォローのみ・
 * PRIVATE は本人のみ）を、{@link FollowService#getFollowListVisibility} と同一ドメインの Repository で行う。
 * 他ドメインの Repository には依存しない。</p>
 */
@Component
@RequiredArgsConstructor
public class UserFollowListReader {

    private final FollowService followService;
    private final FollowRepository followRepository;
    private final ExtendedScopeGate extendedScopeGate;

    /** 他ユーザーのフォロー中一覧（公開設定チェック付き）。 */
    public List<FollowResponse> getUserFollowing(Long targetUserId, Long requesterId, int size) {
        if (extendedScopeGate.isOpen()) {
            return followService.getUserFollowing(targetUserId, requesterId, size);
        }
        requireListAccess(targetUserId, requesterId);
        return followService.getFollowing(targetUserId, size, true);
    }

    /** 他ユーザーのフォロワー一覧（公開設定チェック付き）。 */
    public List<FollowResponse> getUserFollowers(Long targetUserId, Long requesterId, int size) {
        if (extendedScopeGate.isOpen()) {
            return followService.getUserFollowers(targetUserId, requesterId, size);
        }
        requireListAccess(targetUserId, requesterId);
        return followService.getFollowers(targetUserId, size, true);
    }

    private void requireListAccess(Long targetUserId, Long requesterId) {
        if (targetUserId.equals(requesterId)) {
            return;
        }
        FollowListVisibility visibility = followService.getFollowListVisibility(targetUserId);
        if (visibility == FollowListVisibility.PUBLIC) {
            return;
        }
        if (visibility == FollowListVisibility.FRIENDS_ONLY) {
            boolean mutual = followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                            FollowerType.USER, requesterId, FollowerType.USER, targetUserId)
                    && followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                            FollowerType.USER, targetUserId, FollowerType.USER, requesterId);
            if (mutual) {
                return;
            }
        }
        throw new BusinessException(SocialErrorCode.FOLLOW_LIST_NOT_PUBLIC);
    }
}
