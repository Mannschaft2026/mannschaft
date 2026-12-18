package com.mannschaft.app.common.visibility;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.visibility.AbstractContentVisibilityResolverTest.FakeProjection;
import com.mannschaft.app.common.visibility.AbstractContentVisibilityResolverTest.FakeResolver;
import com.mannschaft.app.common.visibility.AbstractContentVisibilityResolverTest.FakeVisibility;
import com.mannschaft.app.visibility.service.VisibilityTemplateEvaluator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261008-1704 試練: {@link AbstractContentVisibilityResolver} の FOLLOWERS_ONLY 判定（軍議案 §2.1 / §2.2）。
 *
 * <p>個人記事（scope == null）だけがフォローで開き、作者本人は SPI を通さず PRIVATE と同じ扱いで見える。
 * SPI は一括版 {@link FollowBatchService#findReadableAuthorIds} を一括・単票それぞれ 1 回だけ呼ぶ。
 * チーム・組織の FOLLOWERS_ONLY はフォロワーにも閉じ、照会も発行しない。</p>
 *
 * <p>既存の {@code AbstractContentVisibilityResolverTest} の Fake を再利用する（同一パッケージ）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261008-1704 AbstractContentVisibilityResolver — FOLLOWERS_ONLY（試練）")
class AbstractContentVisibilityResolverFollowersOnlyTest {

    private static final long AUTHOR = 999L;
    private static final long FOLLOWER = 5L;
    private static final long NON_FOLLOWER = 6L;

    @Mock
    private MembershipBatchQueryService membershipBatchQueryService;
    @Mock
    private VisibilityTemplateEvaluator templateEvaluator;
    @Mock
    private FollowBatchService followBatchService;
    @Mock
    private AuditLogService auditLogService;

    private VisibilityMetrics visibilityMetrics;
    private FakeResolver resolver;

    @BeforeEach
    void setUp() {
        visibilityMetrics = new VisibilityMetrics(new SimpleMeterRegistry());
        resolver = new FakeResolver(membershipBatchQueryService, templateEvaluator, visibilityMetrics,
                followBatchService, auditLogService);
        lenient().when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                .thenReturn(UserScopeRoleSnapshot.empty());
    }

    // ------------------------------------------------------------------
    // AC-1〜AC-3 / AC-5 個人記事の閲覧権限
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("個人記事（scope == null）")
    class PersonalPost {

        @Test
        @DisplayName("AC-1/AC-2: 読めるフォロワーには一覧・単票とも可視（一括版 SPI の結果に作者が含まれる）")
        void follower_visible() {
            resolver.projections = List.of(personal(1L, AUTHOR));
            when(followBatchService.findReadableAuthorIds(eq(FOLLOWER), anyCollection()))
                    .thenReturn(Set.of(AUTHOR));

            assertThat(resolver.filterAccessible(List.of(1L), FOLLOWER)).containsExactly(1L);
            assertThat(resolver.canView(1L, FOLLOWER)).isTrue();
            assertThat(resolver.decide(1L, FOLLOWER).allowed()).isTrue();
        }

        @Test
        @DisplayName("AC-4: SPI が作者を返さない閲覧者には不可視")
        void nonFollower_hidden() {
            resolver.projections = List.of(personal(1L, AUTHOR));
            when(followBatchService.findReadableAuthorIds(eq(NON_FOLLOWER), anyCollection()))
                    .thenReturn(Set.of());

            assertThat(resolver.filterAccessible(List.of(1L), NON_FOLLOWER)).isEmpty();
            assertThat(resolver.canView(1L, NON_FOLLOWER)).isFalse();
        }

        @Test
        @DisplayName("AC-3 / §2.1-5: 作者本人は SPI を通さずに見える（PRIVATE と同じ経路）")
        void author_visibleWithoutQuery() {
            resolver.projections = List.of(personal(1L, AUTHOR));

            assertThat(resolver.filterAccessible(List.of(1L), AUTHOR)).containsExactly(1L);
            assertThat(resolver.canView(1L, AUTHOR)).isTrue();
            verifyNoInteractions(followBatchService);
        }

        @Test
        @DisplayName("§2.1-5: 作者本人の判定は同じ記事を PRIVATE にしたときの判定と一致する")
        void author_sameAsPrivate() {
            FakeProjection followersOnly = personal(1L, AUTHOR);
            FakeProjection asPrivate = personal(1L, AUTHOR);
            asPrivate.visibility = FakeVisibility.PRIVATE;

            resolver.projections = List.of(asPrivate);
            boolean privateResult = resolver.canView(1L, AUTHOR);
            resolver.projections = List.of(followersOnly);
            boolean followersOnlyResult = resolver.canView(1L, AUTHOR);

            assertThat(followersOnlyResult).isEqualTo(privateResult).isTrue();
        }

        @Test
        @DisplayName("AC-3: SPI の Bean が無くても作者本人には見える（フォロワーには fail-closed）")
        void author_visibleEvenWithoutBean() {
            FakeResolver noBean = new FakeResolver(membershipBatchQueryService, templateEvaluator,
                    visibilityMetrics, null, auditLogService);
            noBean.projections = List.of(personal(1L, AUTHOR));

            assertThat(noBean.filterAccessible(List.of(1L), AUTHOR)).containsExactly(1L);
            assertThat(noBean.filterAccessible(List.of(1L), FOLLOWER)).isEmpty();
        }

        @Test
        @DisplayName("AC-5: 閲覧者 null は拒否し、照会も発行しない")
        void anonymous_deniedWithoutQuery() {
            resolver.projections = List.of(personal(1L, AUTHOR));

            assertThat(resolver.filterAccessible(List.of(1L), null)).isEmpty();
            assertThat(resolver.canView(1L, null)).isFalse();
            verifyNoInteractions(followBatchService);
        }
    }

    // ------------------------------------------------------------------
    // AC-9 / Q4 チーム・組織の FOLLOWERS_ONLY
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("チーム・組織記事（scope != null）")
    class ScopedPost {

        @Test
        @DisplayName("AC-9 / Q4: TEAM の FOLLOWERS_ONLY はフォロワーにも拒否され、照会も発行されない")
        void team_followersOnly_closed() {
            FakeProjection team = personal(1L, AUTHOR);
            team.scopeType = "TEAM";
            team.scopeId = 100L;
            resolver.projections = List.of(team);
            lenient().when(followBatchService.findReadableAuthorIds(any(), anyCollection()))
                    .thenReturn(Set.of(AUTHOR));
            lenient().when(followBatchService.isFollower(any(), any())).thenReturn(true);

            assertThat(resolver.filterAccessible(List.of(1L), FOLLOWER)).isEmpty();
            assertThat(resolver.canView(1L, FOLLOWER)).isFalse();
            verifyNoInteractions(followBatchService);
        }

        @Test
        @DisplayName("AC-9 / Q4: ORGANIZATION の FOLLOWERS_ONLY もフォロワーには拒否され、照会も発行されない")
        void organization_followersOnly_closed() {
            FakeProjection org = personal(1L, AUTHOR);
            org.scopeType = "ORGANIZATION";
            org.scopeId = 200L;
            resolver.projections = List.of(org);
            lenient().when(followBatchService.findReadableAuthorIds(any(), anyCollection()))
                    .thenReturn(Set.of(AUTHOR));
            lenient().when(followBatchService.isFollower(any(), any())).thenReturn(true);

            assertThat(resolver.filterAccessible(List.of(1L), FOLLOWER)).isEmpty();
            verifyNoInteractions(followBatchService);
        }
    }

    // ------------------------------------------------------------------
    // AC-34 / AC-36 / AC-37 照会本数・対象・失敗
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("照会の本数と対象")
    class QueryShape {

        @Test
        @DisplayName("AC-34: 作者の異なる 100 件を一括判定しても照会は 1 回だけで、対象は 100 作者")
        void hundredAuthors_singleQuery() {
            List<FakeProjection> rows = new ArrayList<>();
            LongStream.rangeClosed(1, 100).forEach(i -> rows.add(personal(i, 10_000L + i)));
            resolver.projections = rows;
            when(followBatchService.findReadableAuthorIds(eq(FOLLOWER), anyCollection()))
                    .thenReturn(Set.of(10_001L, 10_050L));

            Set<Long> result = resolver.filterAccessible(
                    rows.stream().map(FakeProjection::id).toList(), FOLLOWER);

            assertThat(result).containsExactlyInAnyOrder(1L, 50L);
            Collection<Long> queried = captureSingleQuery(FOLLOWER);
            assertThat(new HashSet<>(queried)).hasSize(100);
        }

        @Test
        @DisplayName("AC-34: 同じ作者が重複しても照会は 1 回、作者は重複なく渡る")
        void duplicateAuthors_queriedOnce() {
            resolver.projections = List.of(personal(1L, AUTHOR), personal(2L, AUTHOR), personal(3L, AUTHOR));
            when(followBatchService.findReadableAuthorIds(eq(FOLLOWER), anyCollection()))
                    .thenReturn(Set.of(AUTHOR));

            assertThat(resolver.filterAccessible(List.of(1L, 2L, 3L), FOLLOWER))
                    .containsExactlyInAnyOrder(1L, 2L, 3L);
            assertThat(captureSingleQuery(FOLLOWER)).containsExactly(AUTHOR);
        }

        @Test
        @DisplayName("AC-34: 単票（decide）でも照会は 1 回")
        void single_queriedOnce() {
            resolver.projections = List.of(personal(1L, AUTHOR));
            when(followBatchService.findReadableAuthorIds(eq(FOLLOWER), anyCollection()))
                    .thenReturn(Set.of(AUTHOR));

            assertThat(resolver.decide(1L, FOLLOWER).allowed()).isTrue();
            assertThat(captureSingleQuery(FOLLOWER)).containsExactly(AUTHOR);
        }

        @Test
        @DisplayName("AC-36: FOLLOWERS_ONLY の対象が 0 件なら照会しない")
        void noTarget_noQuery() {
            FakeProjection pub = personal(1L, AUTHOR);
            pub.visibility = FakeVisibility.PUBLIC;
            resolver.projections = List.of(pub);

            assertThat(resolver.filterAccessible(List.of(1L), FOLLOWER)).containsExactly(1L);
            verifyNoInteractions(followBatchService);
        }

        @Test
        @DisplayName("AC-36: 作者が null の行だけなら照会しない（不可視）")
        void nullAuthorOnly_noQuery() {
            resolver.projections = List.of(personal(1L, null));

            assertThat(resolver.filterAccessible(List.of(1L), FOLLOWER)).isEmpty();
            verifyNoInteractions(followBatchService);
        }

        @Test
        @DisplayName("AC-36: 作者 null が混じっても他の作者は正しく判定され、照会に null は渡らない")
        void nullAuthorMixed() {
            resolver.projections = List.of(personal(1L, null), personal(2L, AUTHOR));
            when(followBatchService.findReadableAuthorIds(eq(FOLLOWER), anyCollection()))
                    .thenReturn(Set.of(AUTHOR));

            assertThat(resolver.filterAccessible(List.of(1L, 2L), FOLLOWER)).containsExactly(2L);
            assertThat(captureSingleQuery(FOLLOWER)).containsExactly(AUTHOR).doesNotContainNull();
        }

        @Test
        @DisplayName("§2.1-2: 閲覧者自身が作者の行は照会対象から除く")
        void ownRows_excludedFromQuery() {
            resolver.projections = List.of(personal(1L, FOLLOWER), personal(2L, AUTHOR));
            when(followBatchService.findReadableAuthorIds(eq(FOLLOWER), anyCollection()))
                    .thenReturn(Set.of());

            assertThat(resolver.filterAccessible(List.of(1L, 2L), FOLLOWER)).containsExactly(1L);
            assertThat(captureSingleQuery(FOLLOWER)).containsExactly(AUTHOR);
        }

        @Test
        @DisplayName("AC-37: 照会が失敗したら例外を伝播する（空集合に握りつぶさない）")
        void queryFailure_propagates() {
            resolver.projections = List.of(personal(1L, AUTHOR));
            when(followBatchService.findReadableAuthorIds(eq(FOLLOWER), anyCollection()))
                    .thenThrow(new IllegalStateException("照会失敗"));

            assertThatThrownBy(() -> resolver.filterAccessible(List.of(1L), FOLLOWER))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> resolver.decide(1L, FOLLOWER))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    // ------------------------------------------------------------------
    // ヘルパ
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private Collection<Long> captureSingleQuery(Long viewer) {
        ArgumentCaptor<Collection<Long>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(followBatchService, times(1)).findReadableAuthorIds(eq(viewer), captor.capture());
        return captor.getValue();
    }

    private static FakeProjection personal(Long id, Long author) {
        FakeProjection p = new FakeProjection();
        p.id = id;
        p.scopeType = null;
        p.scopeId = null;
        p.authorUserId = author;
        p.visibility = FakeVisibility.FOLLOWERS_ONLY;
        return p;
    }
}
