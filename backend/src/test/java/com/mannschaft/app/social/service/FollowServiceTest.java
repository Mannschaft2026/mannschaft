package com.mannschaft.app.social.service;

import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.judged;
import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.general;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.user.service.UserBlockQueryService;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.SocialErrorCode;
import com.mannschaft.app.social.SocialMapper;
import com.mannschaft.app.social.dto.FollowResponse;
import com.mannschaft.app.social.entity.FollowEntity;
import com.mannschaft.app.social.repository.FollowRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link FollowService} の単体テスト。
 * フォロー・アンフォロー・一覧取得・状態確認を検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("FollowService 単体テスト")
class FollowServiceTest {

    @Mock
    private FollowRepository followRepository;

    @Mock
    private SocialMapper socialMapper;

    @Mock
    private com.mannschaft.app.auth.repository.UserRepository userRepository;

    @org.mockito.Mock
    private com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;

    @Mock
    private UserRowLockService userRowLockService;

    @Mock
    private UserBlockQueryService userBlockQueryService;

    @InjectMocks
    private FollowService followService;


    private static final Long USER_ID = 100L;
    private static final Long FOLLOWED_ID = 200L;

    // ========================================
    // follow
    // ========================================
    @Nested
    @DisplayName("follow")
    class Follow {

        @Test
        @DisplayName("正常系: ユーザーをフォローできる")
        void ユーザーをフォローできる() {
            // given
            FollowEntity saved = FollowEntity.builder()
                    .followerType(FollowerType.USER).followerId(USER_ID)
                    .followedType(FollowerType.USER).followedId(FOLLOWED_ID).build();
            FollowResponse expected = new FollowResponse(1L, "USER", USER_ID, "USER", FOLLOWED_ID, LocalDateTime.now());

            givenBothActive();
            given(followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                    FollowerType.USER, USER_ID, FollowerType.USER, FOLLOWED_ID)).willReturn(false);
            given(followRepository.save(any(FollowEntity.class))).willReturn(saved);
            given(socialMapper.toFollowResponse(any(FollowEntity.class))).willReturn(expected);

            // when
            FollowResponse result = judged(general(USER_ID), () -> followService.follow("USER", FOLLOWED_ID, USER_ID));

            // then
            assertThat(result).isEqualTo(expected);
            verify(followRepository).save(any(FollowEntity.class));
        }

        @Test
        @DisplayName("異常系: 自分自身をフォローするとエラー")
        void 自分自身をフォローするとエラー() {
            // when & then
            assertThatThrownBy(() -> judged(general(USER_ID), () -> followService.follow("USER", USER_ID, USER_ID)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SocialErrorCode.CANNOT_FOLLOW_SELF));
        }

        @Test
        @DisplayName("異常系: 既にフォロー済みの場合はエラー")
        void 既にフォロー済みの場合はエラー() {
            // given
            givenBothActive();
            given(followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                    FollowerType.USER, USER_ID, FollowerType.USER, FOLLOWED_ID)).willReturn(true);

            // when & then
            assertThatThrownBy(() -> judged(general(USER_ID), () -> followService.follow("USER", FOLLOWED_ID, USER_ID)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SocialErrorCode.FOLLOW_ALREADY_EXISTS));
        }

        @Test
        @DisplayName("CMP-261008-1704: 相手が有効でない（lockAll が ACTIVE 以外）なら 404 でフォロー行を作らない")
        void 有効でない相手は404() {
            given(userRowLockService.lockAll(USER_ID, FOLLOWED_ID)).willReturn(Map.of(
                    USER_ID, UserRowLockService.UserState.ACTIVE,
                    FOLLOWED_ID, UserRowLockService.UserState.INELIGIBLE_EXISTING));

            assertThatThrownBy(() -> judged(general(USER_ID), () -> followService.follow("USER", FOLLOWED_ID, USER_ID)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SocialErrorCode.FOLLOW_USER_NOT_FOUND));
            verify(followRepository, never()).save(any(FollowEntity.class));
        }

        @Test
        @DisplayName("CMP-261008-1704: 自分がブロックしている相手は 403、相手にブロックされている場合は不存在と同じ 404")
        void ブロック関係() {
            givenBothActive();
            given(userBlockQueryService.isBlocking(USER_ID, FOLLOWED_ID)).willReturn(true);
            assertThatThrownBy(() -> judged(general(USER_ID), () -> followService.follow("USER", FOLLOWED_ID, USER_ID)))
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SocialErrorCode.FOLLOW_BLOCKED_BY_SELF));

            given(userBlockQueryService.isBlocking(USER_ID, FOLLOWED_ID)).willReturn(false);
            given(userBlockQueryService.isBlocking(FOLLOWED_ID, USER_ID)).willReturn(true);
            assertThatThrownBy(() -> judged(general(USER_ID), () -> followService.follow("USER", FOLLOWED_ID, USER_ID)))
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SocialErrorCode.FOLLOW_USER_NOT_FOUND));
            verify(followRepository, never()).save(any(FollowEntity.class));
        }

        @Test
        @DisplayName("CMP-261008-1704 AC-45: USER・TEAM 以外のフォロー対象種別は 400（UNSUPPORTED_FOLLOW_TYPE）")
        void 未対応の種別は400() {
            for (String type : List.of("ORGANIZATION", "SOCIAL_PROFILE", "NO_SUCH_TYPE")) {
                assertThatThrownBy(() -> judged(general(USER_ID), () -> followService.follow(type, FOLLOWED_ID, USER_ID)))
                        .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                                .isEqualTo(SocialErrorCode.UNSUPPORTED_FOLLOW_TYPE));
            }
        }

        private void givenBothActive() {
            given(userRowLockService.lockAll(USER_ID, FOLLOWED_ID)).willReturn(Map.of(
                    USER_ID, UserRowLockService.UserState.ACTIVE,
                    FOLLOWED_ID, UserRowLockService.UserState.ACTIVE));
        }
    }

    // ========================================
    // unfollow
    // ========================================
    @Nested
    @DisplayName("unfollow")
    class Unfollow {

        @Test
        @DisplayName("正常系: アンフォローできる")
        void アンフォローできる() {
            // given
            FollowEntity follow = FollowEntity.builder()
                    .followerType(FollowerType.USER).followerId(USER_ID)
                    .followedType(FollowerType.USER).followedId(FOLLOWED_ID).build();

            given(followRepository.findByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                    FollowerType.USER, USER_ID, FollowerType.USER, FOLLOWED_ID))
                    .willReturn(Optional.of(follow));

            // when
            followService.unfollow("USER", FOLLOWED_ID, USER_ID);

            // then
            verify(followRepository).delete(follow);
        }

        @Test
        @DisplayName("異常系: フォローが見つからない場合はエラー")
        void フォローが見つからない場合はエラー() {
            // given
            given(followRepository.findByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                    FollowerType.USER, USER_ID, FollowerType.USER, FOLLOWED_ID))
                    .willReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> followService.unfollow("USER", FOLLOWED_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SocialErrorCode.FOLLOW_NOT_FOUND));
        }
    }

    // ========================================
    // getFollowing / getFollowers
    // ========================================
    @Nested
    @DisplayName("getFollowing")
    class GetFollowing {

        @Test
        @DisplayName("正常系: フォロー一覧を取得できる")
        void フォロー一覧を取得できる() {
            // given
            List<FollowEntity> follows = List.of(FollowEntity.builder()
                    .followerType(FollowerType.USER).followerId(USER_ID)
                    .followedType(FollowerType.USER).followedId(FOLLOWED_ID).build());
            List<FollowResponse> expected = List.of(
                    new FollowResponse(1L, "USER", USER_ID, "USER", FOLLOWED_ID, LocalDateTime.now()));

            given(followRepository.findByFollowerTypeAndFollowerIdOrderByCreatedAtDesc(
                    eq(FollowerType.USER), eq(USER_ID), any(PageRequest.class))).willReturn(follows);
            given(socialMapper.toFollowResponseList(follows)).willReturn(expected);

            // when
            List<FollowResponse> result = followService.getFollowing(USER_ID, 10, false);

            // then
            assertThat(result).hasSize(1);
        }
    }

    @Test
    @DisplayName("通知先の取得は呼び出し元の1万件上限と利用者フォローの新着順を保つ")
    void 通知先の取得は内部走査上限と利用者フォローの順序を保つ() {
        List<FollowEntity> follows = List.of(
                FollowEntity.builder().followerType(FollowerType.USER).followerId(31L).build(),
                FollowEntity.builder().followerType(FollowerType.TEAM).followerId(51L).build(),
                FollowEntity.builder().followerType(FollowerType.USER).followerId(11L).build());
        given(followRepository.findByFollowedTypeAndFollowedIdOrderByCreatedAtDesc(
                FollowerType.TEAM, FOLLOWED_ID, PageRequest.of(0, 10_000))).willReturn(follows);

        assertThat(followService.listUserFollowerIds(FollowerType.TEAM, FOLLOWED_ID, 10_000))
                .containsExactly(31L, 11L);
    }

    // ========================================
    // isFollowing
    // ========================================
    @Nested
    @DisplayName("isFollowing")
    class IsFollowing {

        @Test
        @DisplayName("正常系: フォロー状態を確認できる")
        void フォロー状態を確認できる() {
            // given
            given(followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                    FollowerType.USER, USER_ID, FollowerType.USER, FOLLOWED_ID)).willReturn(true);

            // when
            boolean result = followService.isFollowing("USER", FOLLOWED_ID, USER_ID);

            // then
            assertThat(result).isTrue();
        }
    }

    // ========================================
    // 閉鎖中は TEAM・ORGANIZATION の関係を DB 側で除いて取得する（陣 A3-4 追補。検分 M1・M3・M4）
    // ========================================
    @Nested
    @DisplayName("閉鎖中の取得（種別を DB 側で絞る）")
    class WhileClosed {

        @Test
        @DisplayName("getFollowing: usersOnly=true なら followedType=USER で取得する（取得後の除外はしない）")
        void getFollowing_閉鎖中はユーザー宛てだけ取得() {
            given(followRepository.findByFollowerTypeAndFollowerIdAndFollowedTypeOrderByCreatedAtDesc(
                    eq(FollowerType.USER), eq(USER_ID), eq(FollowerType.USER), any())).willReturn(List.of());
            given(socialMapper.toFollowResponseList(List.of())).willReturn(List.of());

            followService.getFollowing(USER_ID, 20, true);

            verify(followRepository).findByFollowerTypeAndFollowerIdAndFollowedTypeOrderByCreatedAtDesc(
                    eq(FollowerType.USER), eq(USER_ID), eq(FollowerType.USER), any());
            verify(followRepository, org.mockito.Mockito.never())
                    .findByFollowerTypeAndFollowerIdOrderByCreatedAtDesc(any(), any(), any());
        }

        @Test
        @DisplayName("getFollowers: usersOnly=true なら followerType=USER で取得する")
        void getFollowers_閉鎖中はユーザー発だけ取得() {
            given(followRepository.findByFollowedTypeAndFollowedIdAndFollowerTypeOrderByCreatedAtDesc(
                    eq(FollowerType.USER), eq(USER_ID), eq(FollowerType.USER), any())).willReturn(List.of());
            given(socialMapper.toFollowResponseList(List.of())).willReturn(List.of());

            followService.getFollowers(USER_ID, 20, true);

            verify(followRepository).findByFollowedTypeAndFollowedIdAndFollowerTypeOrderByCreatedAtDesc(
                    eq(FollowerType.USER), eq(USER_ID), eq(FollowerType.USER), any());
        }

        @Test
        @DisplayName("getTeamFollowers: teamsOnly=true なら followerType=TEAM（チーム間フレンド）だけ取得する")
        void getTeamFollowers_閉鎖中はチーム発だけ取得() {
            given(followRepository.findByFollowedTypeAndFollowedIdAndFollowerTypeOrderByCreatedAtDesc(
                    eq(FollowerType.TEAM), eq(7L), eq(FollowerType.TEAM), any())).willReturn(List.of());
            given(socialMapper.toFollowResponseList(List.of())).willReturn(List.of());

            followService.getTeamFollowers(7L, 20, true);

            verify(followRepository).findByFollowedTypeAndFollowedIdAndFollowerTypeOrderByCreatedAtDesc(
                    eq(FollowerType.TEAM), eq(7L), eq(FollowerType.TEAM), any());
        }

        @Test
        @DisplayName("開放中は従来の種別を絞らないクエリのまま（回帰）")
        void 開放中は従来どおり() {
            given(followRepository.findByFollowerTypeAndFollowerIdOrderByCreatedAtDesc(
                    eq(FollowerType.USER), eq(USER_ID), any())).willReturn(List.of());
            given(socialMapper.toFollowResponseList(List.of())).willReturn(List.of());

            followService.getFollowing(USER_ID, 20, false);

            verify(followRepository).findByFollowerTypeAndFollowerIdOrderByCreatedAtDesc(
                    eq(FollowerType.USER), eq(USER_ID), any());
        }
    }

    // ========================================
    // 他ユーザーの一覧の公開設定（判定は checkFollowListAccess の 1 か所）
    // ========================================
    @Nested
    @DisplayName("他ユーザーの一覧: 公開設定の判定（FRIENDS_ONLY の相互判定ほか）")
    class UserLists {

        private static final Long TARGET_ID = 300L;

        private void targetVisibility(com.mannschaft.app.social.FollowListVisibility visibility) {
            com.mannschaft.app.auth.entity.UserEntity target =
                    org.mockito.Mockito.mock(com.mannschaft.app.auth.entity.UserEntity.class);
            given(target.getFollowListVisibility()).willReturn(visibility);
            given(userRepository.findById(TARGET_ID)).willReturn(Optional.of(target));
        }

        private void follows(Long from, Long to, boolean value) {
            given(followRepository.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                    FollowerType.USER, from, FollowerType.USER, to)).willReturn(value);
        }

        @Test
        @DisplayName("FRIENDS_ONLY: 相互フォローなら見える")
        void 相互フォローなら見える() {
            targetVisibility(com.mannschaft.app.social.FollowListVisibility.FRIENDS_ONLY);
            follows(USER_ID, TARGET_ID, true);
            follows(TARGET_ID, USER_ID, true);

            followService.checkFollowListAccess(TARGET_ID, USER_ID);
        }

        @Test
        @DisplayName("FRIENDS_ONLY: 片方向のフォローだけなら FOLLOW_LIST_NOT_PUBLIC")
        void 片方向なら拒否() {
            targetVisibility(com.mannschaft.app.social.FollowListVisibility.FRIENDS_ONLY);
            follows(USER_ID, TARGET_ID, true);
            follows(TARGET_ID, USER_ID, false);

            assertThatThrownBy(() -> followService.getUserFollowers(TARGET_ID, USER_ID, 20))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(SocialErrorCode.FOLLOW_LIST_NOT_PUBLIC));
        }

        @Test
        @DisplayName("FRIENDS_ONLY: フォローしていなければ拒否")
        void フォローなしなら拒否() {
            targetVisibility(com.mannschaft.app.social.FollowListVisibility.FRIENDS_ONLY);
            follows(USER_ID, TARGET_ID, false);

            assertThatThrownBy(() -> followService.getUserFollowing(TARGET_ID, USER_ID, 20))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(SocialErrorCode.FOLLOW_LIST_NOT_PUBLIC));
        }

        @Test
        @DisplayName("PRIVATE: 他人は拒否、本人は常に可")
        void 非公開は他人に拒否() {
            targetVisibility(com.mannschaft.app.social.FollowListVisibility.PRIVATE);
            assertThatThrownBy(() -> followService.checkFollowListAccess(TARGET_ID, USER_ID))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(SocialErrorCode.FOLLOW_LIST_NOT_PUBLIC));

            followService.checkFollowListAccess(TARGET_ID, TARGET_ID);
        }
    }
}
