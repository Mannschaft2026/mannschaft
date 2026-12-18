package com.mannschaft.app.social.visibility;

import com.mannschaft.app.auth.service.UserEligibilityQueryService;
import com.mannschaft.app.social.repository.FollowRepository;
import com.mannschaft.app.user.service.UserBlockQueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261008-1704 試練: {@link FollowReadabilityQueryImpl}（{@code FollowBatchService#findReadableAuthorIds} の実装）の契約。
 *
 * <p>軍議案 §2.2 の Javadoc 契約: フォロー行（USER→USER）があり、どちら向きのブロックも無く、viewer・author の両端が有効
 * （status = ACTIVE かつ deleted_at IS NULL）な作者だけを返す。照会は各 1 本まで、null 作者は無視、重複は除去、
 * 失敗は伝播。AC-13 / AC-19〜23 / AC-34 / AC-36 / AC-37 の SPI 側。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261008-1704 FollowReadabilityQueryImpl — 読めるフォロー作者の一括判定（試練）")
class FollowReadabilityQueryImplTest {

    private static final long VIEWER = 1L;
    private static final long A1 = 11L;
    private static final long A2 = 12L;
    private static final long A3 = 13L;

    @Mock
    private FollowRepository followRepository;
    @Mock
    private UserBlockQueryService userBlockQueryService;
    @Mock
    private UserEligibilityQueryService userEligibilityQueryService;

    private FollowReadabilityQueryImpl impl;

    @BeforeEach
    void setUp() {
        impl = new FollowReadabilityQueryImpl(followRepository, userBlockQueryService, userEligibilityQueryService);
    }

    @Test
    @DisplayName("フォロー・ブロック無し・両端有効をすべて満たす作者だけを返す")
    void returnsOnlyReadableAuthors() {
        when(followRepository.findFollowedUserIds(eq(VIEWER), anyCollection())).thenReturn(Set.of(A1, A2, A3));
        when(userBlockQueryService.findBlockedCounterparts(eq(VIEWER), anyCollection())).thenReturn(Set.of(A2));
        // A3 は無効（退会申請中・凍結・物理削除など）
        when(userEligibilityQueryService.findEligibleUserIds(anyCollection())).thenReturn(Set.of(VIEWER, A1, A2));

        assertThat(impl.findReadableAuthorIds(VIEWER, List.of(A1, A2, A3))).containsExactly(A1);
    }

    @Test
    @DisplayName("AC-21: 閲覧者自身が有効でなければ空集合")
    void ineligibleViewer_empty() {
        when(followRepository.findFollowedUserIds(eq(VIEWER), anyCollection())).thenReturn(Set.of(A1));
        when(userBlockQueryService.findBlockedCounterparts(eq(VIEWER), anyCollection())).thenReturn(Set.of());
        when(userEligibilityQueryService.findEligibleUserIds(anyCollection())).thenReturn(Set.of(A1));

        assertThat(impl.findReadableAuthorIds(VIEWER, List.of(A1))).isEmpty();
    }

    @Test
    @DisplayName("フォローしていない作者は返らない")
    void notFollowed_excluded() {
        when(followRepository.findFollowedUserIds(eq(VIEWER), anyCollection())).thenReturn(Set.of());
        when(userBlockQueryService.findBlockedCounterparts(eq(VIEWER), anyCollection())).thenReturn(Set.of());
        when(userEligibilityQueryService.findEligibleUserIds(anyCollection())).thenReturn(Set.of(VIEWER, A1));

        assertThat(impl.findReadableAuthorIds(VIEWER, List.of(A1))).isEmpty();
    }

    @Test
    @DisplayName("AC-5 / AC-36: viewer が null なら照会せずに空集合")
    void nullViewer_noQuery() {
        assertThat(impl.findReadableAuthorIds(null, List.of(A1))).isEmpty();
        verifyNoInteractions(followRepository, userBlockQueryService, userEligibilityQueryService);
    }

    @Test
    @DisplayName("AC-36: 作者が空・null だけなら照会せずに空集合")
    void emptyOrNullAuthors_noQuery() {
        assertThat(impl.findReadableAuthorIds(VIEWER, List.of())).isEmpty();
        assertThat(impl.findReadableAuthorIds(VIEWER, Arrays.asList((Long) null, null))).isEmpty();
        verifyNoInteractions(followRepository, userBlockQueryService, userEligibilityQueryService);
    }

    @Test
    @DisplayName("AC-34 / AC-36: null を除き重複を除いてから、各照会を 1 本までで行う")
    @SuppressWarnings("unchecked")
    void dedupAndSingleQueryEach() {
        when(followRepository.findFollowedUserIds(eq(VIEWER), anyCollection())).thenReturn(Set.of(A1, A2));
        when(userBlockQueryService.findBlockedCounterparts(eq(VIEWER), anyCollection())).thenReturn(Set.of());
        when(userEligibilityQueryService.findEligibleUserIds(anyCollection())).thenReturn(Set.of(VIEWER, A1, A2));

        Set<Long> result = impl.findReadableAuthorIds(VIEWER, Arrays.asList(A1, null, A1, A2, A2));

        assertThat(result).containsExactlyInAnyOrder(A1, A2);
        ArgumentCaptor<Collection<Long>> follows = ArgumentCaptor.forClass(Collection.class);
        verify(followRepository).findFollowedUserIds(eq(VIEWER), follows.capture());
        assertThat(follows.getValue()).containsExactlyInAnyOrder(A1, A2).doesNotContainNull();
        verify(userBlockQueryService, atMost(1)).findBlockedCounterparts(eq(VIEWER), anyCollection());
        verify(userEligibilityQueryService, atMost(1)).findEligibleUserIds(anyCollection());
    }

    @Test
    @DisplayName("AC-37: 照会が失敗したら例外を伝播させる")
    void failurePropagates() {
        when(followRepository.findFollowedUserIds(eq(VIEWER), anyCollection()))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertThatThrownBy(() -> impl.findReadableAuthorIds(VIEWER, List.of(A1)))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    @DisplayName("isFollower は一括版に委譲し、同じ判定になる")
    void isFollowerDelegates() {
        when(followRepository.findFollowedUserIds(eq(VIEWER), anyCollection())).thenReturn(Set.of(A1));
        when(userBlockQueryService.findBlockedCounterparts(eq(VIEWER), anyCollection())).thenReturn(Set.of());
        when(userEligibilityQueryService.findEligibleUserIds(anyCollection())).thenReturn(Set.of(VIEWER, A1));

        assertThat(impl.isFollower(VIEWER, A1)).isTrue();
        assertThat(impl.isFollower(null, A1)).isFalse();
        assertThat(impl.isFollower(VIEWER, null)).isFalse();
    }

    @Test
    @DisplayName("AC-40(c): 実装クラスとそのメソッドに @Transactional を付けない（D-3T の入口にしない）")
    void notTransactional() {
        assertThat(FollowReadabilityQueryImpl.class.isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(Arrays.stream(FollowReadabilityQueryImpl.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Transactional.class))).isEmpty();
        assertThat(FollowReadabilityQueryImpl.class.isAnnotationPresent(
                org.springframework.stereotype.Component.class)
                || FollowReadabilityQueryImpl.class.isAnnotationPresent(
                org.springframework.stereotype.Service.class))
                .as("Bean として登録される（AC-38 の配線の前提）").isTrue();
    }
}
