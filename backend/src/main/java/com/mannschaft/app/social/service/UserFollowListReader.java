package com.mannschaft.app.social.service;

import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.social.dto.FollowResponse;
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
 * <p>公開設定の判定は開放中と同じ {@code FollowService#checkFollowListAccess} の 1 か所を呼ぶ（本人は常に可・PUBLIC は可・
 * FRIENDS_ONLY は相互フォローのみ・PRIVATE は本人のみ）。{@code FollowService#getUserFollowing}・{@code getUserFollowers}
 * は署名が D-3T の凍結の鍵に含まれ引数を足せないため、閉鎖中の経路だけをこの部品に分けている。閉鎖の判定
 * （{@link ExtendedScopeGate}）はこの部品がコンストラクタ注入で持ち、他ドメインの Repository には依存しない。</p>
 */
@Component
@RequiredArgsConstructor
public class UserFollowListReader {

    private final FollowService followService;
    private final ExtendedScopeGate extendedScopeGate;

    /** 他ユーザーのフォロー中一覧（公開設定チェック付き）。 */
    public List<FollowResponse> getUserFollowing(Long targetUserId, Long requesterId, int size) {
        if (extendedScopeGate.isOpen()) {
            return followService.getUserFollowing(targetUserId, requesterId, size);
        }
        followService.checkFollowListAccess(targetUserId, requesterId);
        return followService.getFollowing(targetUserId, size, true);
    }

    /** 他ユーザーのフォロワー一覧（公開設定チェック付き）。 */
    public List<FollowResponse> getUserFollowers(Long targetUserId, Long requesterId, int size) {
        if (extendedScopeGate.isOpen()) {
            return followService.getUserFollowers(targetUserId, requesterId, size);
        }
        followService.checkFollowListAccess(targetUserId, requesterId);
        return followService.getFollowers(targetUserId, size, true);
    }
}
