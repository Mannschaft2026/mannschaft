package com.mannschaft.app.social.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.social.SocialErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 公開設定の判定そのもの（FRIENDS_ONLY の相互判定など）は {@code FollowServiceTest#UserLists} で固める。
 * ここは閉鎖の分岐（判定を 1 か所で呼んだ上で型を絞る）だけを見る。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("UserFollowListReader 単体テスト（陣 A3-4 追補）")
class UserFollowListReaderTest {

    @Mock private FollowService followService;
    @Mock private ExtendedScopeGate extendedScopeGate;
    @InjectMocks private UserFollowListReader reader;

    @Test
    @DisplayName("閉鎖中: 公開設定の判定を呼んだ上で、USER だけの取得（usersOnly=true）を頼む")
    void 閉鎖中は判定してから型を絞る() {
        given(extendedScopeGate.isOpen()).willReturn(false);
        given(followService.getFollowing(10L, 20, true)).willReturn(List.of());

        reader.getUserFollowing(10L, 99L, 20);

        verify(followService).checkFollowListAccess(10L, 99L);
        verify(followService).getFollowing(10L, 20, true);
        verify(followService, never()).getUserFollowing(10L, 99L, 20);
    }

    @Test
    @DisplayName("閉鎖中: 判定が拒否したら一覧を取得しない")
    void 閉鎖中も拒否されたら取得しない() {
        given(extendedScopeGate.isOpen()).willReturn(false);
        doThrow(new BusinessException(SocialErrorCode.FOLLOW_LIST_NOT_PUBLIC))
                .when(followService).checkFollowListAccess(10L, 99L);

        assertThatThrownBy(() -> reader.getUserFollowers(10L, 99L, 20)).isInstanceOf(BusinessException.class);
        verify(followService, never()).getFollowers(10L, 20, true);
    }

    @Test
    @DisplayName("開放中: 従来の FollowService#getUserFollowing をそのまま使う（回帰）")
    void 開放中は従来どおり() {
        given(extendedScopeGate.isOpen()).willReturn(true);
        given(followService.getUserFollowing(10L, 99L, 20)).willReturn(List.of());

        reader.getUserFollowing(10L, 99L, 20);

        verify(followService).getUserFollowing(10L, 99L, 20);
    }
}
