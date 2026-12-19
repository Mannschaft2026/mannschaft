package com.mannschaft.app.social.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.social.SocialErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;

/** 拒否対象ではcursor解析・関係読取・他ドメインの表示補完へ到達しない。 */
@ExtendWith(MockitoExtension.class)
class UserFollowListReaderTest {
    @Mock private FollowService followService;
    @Mock private FollowPageQueryService followPageQueryService;
    @InjectMocks private UserFollowListReader reader;

    @Test
    void 公開設定の拒否は不正cursorより先に判定する() {
        doThrow(new BusinessException(SocialErrorCode.FOLLOW_LIST_NOT_PUBLIC))
                .when(followService).checkFollowListAccess(10L, 99L);
        assertThatThrownBy(() -> reader.getUserFollowers(10L, 99L, 20, "invalid@cursor"))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(followPageQueryService);
    }
}
