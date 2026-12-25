package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.membership.authorship.AuthorDirectory;
import com.mannschaft.app.membership.authorship.NameStyle;
import com.mannschaft.app.membership.authorship.ScopedAuthorResolver;
import com.mannschaft.app.timeline.dto.PostResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link TimelinePostAuthorDecorator} の単体試験（名無しさん第1弾 CMP-261222-2300）。
 * 実 DB での在籍判定は {@code TimelineNanashiAuthorContractIT} が固定する。ここでは組立ての分岐だけを見る。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TimelinePostAuthorDecorator: 投稿者の名無し化と操作可否の組立て")
class TimelinePostAuthorDecoratorTest {

    private static final Long VIEWER = 1L;
    private static final Long AUTHOR = 100L;

    @Mock private ScopedAuthorResolver scopedAuthorResolver;
    @Mock private NameResolverService nameResolverService;
    @Mock private TimelinePostAccessGuard postAccessGuard;
    @InjectMocks private TimelinePostAuthorDecorator decorator;

    private static PostResponse post(long id, String scopeType, Long scopeId, Long userId, String postedAsType,
                                     Long postedAsId) {
        return PostResponse.builder()
                .id(id)
                .scope(new PostResponse.PostScopeDto(scopeType, scopeId))
                .author(new PostResponse.PostAuthorDto(userId, 7L, postedAsType, postedAsId))
                .content(new PostResponse.PostContentDto("本文", null, null, "PUBLISHED", null, false))
                .build();
    }

    private void flagsNone(int n) {
        given(postAccessGuard.managementFlags(eq(VIEWER), anyList())).willReturn(
                java.util.Collections.nCopies(n, TimelinePostAccessGuard.ManagementFlags.NONE));
    }

    @Test
    @DisplayName("TEAM の投稿で在籍しない投稿者は名無し（user.anonymous・識別子はすべて null）")
    void チームの非在籍者は名無し() {
        given(scopedAuthorResolver.resolve(anyCollection(), eq(NameStyle.DISPLAY_NAME)))
                .willReturn(AuthorDirectory.empty());
        flagsNone(1);

        PostResponse result = decorator.decorate(List.of(post(1L, "TEAM", 10L, AUTHOR, "USER", null)), VIEWER).get(0);

        assertThat(result.getUser()).isEqualTo(PostResponse.PostUserDto.ANONYMOUS);
        assertThat(result.getAuthor().userId()).isNull();
        assertThat(result.getAuthor().socialProfileId()).isNull();
        assertThat(result.getAuthor().postedAsId()).isNull();
        verify(nameResolverService, never()).resolveUserDisplayNames(anySet());
    }

    @Test
    @DisplayName("名無しの行は postedAsType（USER か SOCIAL_PROFILE か）も null（個人の投稿の仕方から人を推定させない）")
    void 名無しの行はpostedAsTypeも返さない() {
        given(scopedAuthorResolver.resolve(anyCollection(), eq(NameStyle.DISPLAY_NAME)))
                .willReturn(AuthorDirectory.empty());
        flagsNone(2);

        List<PostResponse> result = decorator.decorate(List.of(
                post(1L, "TEAM", 10L, AUTHOR, "USER", null),
                post(2L, "ORGANIZATION", 20L, AUTHOR, "SOCIAL_PROFILE", null)), VIEWER);

        assertThat(result).extracting(r -> r.getAuthor().postedAsType()).containsExactly(null, null);
        assertThat(result).extracting(PostResponse::getUser)
                .containsExactly(PostResponse.PostUserDto.ANONYMOUS, PostResponse.PostUserDto.ANONYMOUS);
    }

    @Test
    @DisplayName("代理投稿（postedAs=TEAM）は団体 ID を残し、個人の識別子と user を返さない（判定にも回さない）")
    void 代理投稿は個人を出さない() {
        given(scopedAuthorResolver.resolve(anyCollection(), eq(NameStyle.DISPLAY_NAME)))
                .willReturn(AuthorDirectory.empty());
        flagsNone(1);

        PostResponse result = decorator.decorate(List.of(post(1L, "TEAM", 10L, AUTHOR, "TEAM", 10L)), VIEWER).get(0);

        assertThat(result.getUser()).isNull();
        assertThat(result.getAuthor().userId()).isNull();
        assertThat(result.getAuthor().socialProfileId()).isNull();
        assertThat(result.getAuthor().postedAsType()).isEqualTo("TEAM");
        assertThat(result.getAuthor().postedAsId()).isEqualTo(10L);
    }

    @Test
    @DisplayName("第1弾の外（PERSONAL）は今と同じ: 表示名・アバター・userId をそのまま返す")
    void 個人投稿は今と同じ() {
        given(scopedAuthorResolver.resolve(anyCollection(), eq(NameStyle.DISPLAY_NAME)))
                .willReturn(AuthorDirectory.empty());
        given(nameResolverService.resolveUserDisplayNames(anySet())).willReturn(Map.of(AUTHOR, "山田"));
        given(nameResolverService.resolveUserAvatarUrls(anySet())).willReturn(Map.of(AUTHOR, "https://cdn/a.png"));
        flagsNone(1);

        PostResponse result = decorator.decorate(List.of(post(1L, "PERSONAL", AUTHOR, AUTHOR, "USER", null)), VIEWER)
                .get(0);

        assertThat(result.getUser()).isEqualTo(new PostResponse.PostUserDto(AUTHOR, "山田", "https://cdn/a.png"));
        assertThat(result.getUser().anonymous()).isFalse();
        assertThat(result.getAuthor().userId()).isEqualTo(AUTHOR);
        assertThat(result.getAuthor().socialProfileId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("一覧 1 回につき在籍の解決は 1 回、操作可否は匿名化の前の生の投稿者 ID で引く")
    void 解決は1回で操作可否は生のIDで引く() {
        given(scopedAuthorResolver.resolve(anyCollection(), eq(NameStyle.DISPLAY_NAME)))
                .willReturn(AuthorDirectory.empty());
        given(postAccessGuard.managementFlags(eq(VIEWER), anyList())).willReturn(List.of(
                new TimelinePostAccessGuard.ManagementFlags(true, false, true),
                new TimelinePostAccessGuard.ManagementFlags(false, false, false)));

        List<PostResponse> result = decorator.decorate(List.of(
                post(1L, "TEAM", 10L, VIEWER, "USER", null),
                post(2L, "ORGANIZATION", 20L, AUTHOR, "USER", null)), VIEWER);

        verify(scopedAuthorResolver, times(1)).resolve(anyCollection(), any());
        assertThat(result.get(0).isMine()).isTrue();
        assertThat(result.get(0).isCanDelete()).isTrue();
        assertThat(result.get(1).isMine()).isFalse();
        org.mockito.ArgumentCaptor<List<TimelinePostAccessGuard.ManagementTarget>> cap =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(postAccessGuard).managementFlags(eq(VIEWER), cap.capture());
        assertThat(cap.getValue()).extracting(TimelinePostAccessGuard.ManagementTarget::authorId)
                .containsExactly(VIEWER, AUTHOR);
    }

    @Test
    @DisplayName("判定の例外は握りつぶさず上へ投げる（本名へ倒さない）")
    void 判定の例外は上へ投げる() {
        given(scopedAuthorResolver.resolve(anyCollection(), eq(NameStyle.DISPLAY_NAME)))
                .willThrow(new IllegalStateException("在籍の照会に失敗"));

        assertThatThrownBy(() -> decorator.decorate(List.of(post(1L, "TEAM", 10L, AUTHOR, "USER", null)), VIEWER))
                .isInstanceOf(IllegalStateException.class);
        verify(nameResolverService, never()).resolveUserDisplayNames(anySet());
    }
}
