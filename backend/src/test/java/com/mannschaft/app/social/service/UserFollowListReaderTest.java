package com.mannschaft.app.social.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.social.FollowListVisibility;
import com.mannschaft.app.social.repository.FollowRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("UserFollowListReader 単体テスト（陣 A3-4 追補）")
class UserFollowListReaderTest {

    @Mock private FollowService followService;
    @Mock private FollowRepository followRepository;
    @Mock private ExtendedScopeGate extendedScopeGate;
    @InjectMocks private UserFollowListReader reader;

    @Test
    @DisplayName("閉鎖中: 公開一覧は USER だけの取得（usersOnly=true）を FollowService に頼む")
    void 閉鎖中は型を絞る() {
        given(extendedScopeGate.isOpen()).willReturn(false);
        given(followService.getFollowListVisibility(10L)).willReturn(FollowListVisibility.PUBLIC);
        given(followService.getFollowing(10L, 20, true)).willReturn(List.of());

        reader.getUserFollowing(10L, 99L, 20);

        verify(followService).getFollowing(10L, 20, true);
        verify(followService, never()).getUserFollowing(10L, 99L, 20);
    }

    @Test
    @DisplayName("閉鎖中: PRIVATE の他人の一覧は拒否（公開設定は閉鎖中も守る）")
    void 閉鎖中も非公開は拒否() {
        given(extendedScopeGate.isOpen()).willReturn(false);
        given(followService.getFollowListVisibility(10L)).willReturn(FollowListVisibility.PRIVATE);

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
