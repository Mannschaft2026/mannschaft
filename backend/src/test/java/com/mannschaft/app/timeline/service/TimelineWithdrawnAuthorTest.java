package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.i18n.SharedAuthorWithdrawalLookup;
import com.mannschaft.app.common.i18n.WithdrawnAuthorLabel;
import com.mannschaft.app.timeline.dto.PostResponse;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TimelineWithdrawnAuthorTest {
    @Test void pinPrecheckStopsBeforeLookupWhenPermissionDenied() {
        var lookup = mock(SharedAuthorWithdrawalLookup.class);
        var guard = mock(TimelinePostAccessGuard.class);
        var effort = mock(TimelineEffortOperationGuard.class);
        var post = mock(com.mannschaft.app.timeline.entity.TimelinePostEntity.class);
        var reached = new ReachableTimelinePost(post, TimelinePostAccessGuard.ManagementOperation.PIN);
        doThrow(new IllegalStateException()).when(guard).checkCanPin(7L, post);
        var sanitizer = new TimelineWithdrawnAuthor(lookup, mock(WithdrawnAuthorLabel.class));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> sanitizer.precheckPin(reached, 7L, guard, effort))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(lookup, effort);
    }

    @Test void emptyUserPostsDoNotLookUpAuthor() {
        var lookup = mock(SharedAuthorWithdrawalLookup.class);
        var sanitizer = new TimelineWithdrawnAuthor(lookup, mock(WithdrawnAuthorLabel.class));
        assertThat(sanitizer.postsForUser(12L, List.of())).isEmpty();
        verifyNoInteractions(lookup);
    }

    @Test void withdrawnProfileReturnsEmptyAndActiveProfilePreservesPosts() {
        var lookup = mock(SharedAuthorWithdrawalLookup.class);
        var sanitizer = new TimelineWithdrawnAuthor(lookup, mock(WithdrawnAuthorLabel.class));
        var post = PostResponse.builder().id(1L)
                .author(new PostResponse.PostAuthorDto(12L, null, "USER", null)).build();
        when(lookup.findWithdrawn(anyCollection())).thenReturn(Set.of(12L), Set.of());
        assertThat(sanitizer.postsForUser(12L, List.of(post))).isEmpty();
        assertThat(sanitizer.postsForUser(12L, List.of(post))).containsExactly(post);
        verify(lookup, times(2)).findWithdrawn(anyCollection());
    }

    @Test void detailAndRepliesShareOneLookup() {
        var lookup = mock(SharedAuthorWithdrawalLookup.class);
        var label = mock(WithdrawnAuthorLabel.class);
        when(lookup.findWithdrawn(anyCollection())).thenReturn(Set.of(12L));
        when(label.get()).thenReturn("名無しさん");
        var sanitizer = new TimelineWithdrawnAuthor(lookup, label);
        var reply = PostResponse.builder().author(new PostResponse.PostAuthorDto(12L, 99L, "USER", null)).build();
        var detail = com.mannschaft.app.timeline.dto.PostDetailResponse.builder()
                .author(new com.mannschaft.app.timeline.dto.PostDetailResponse.PostAuthorDto(12L, 99L, "USER", null))
                .recentReplies(List.of(reply)).build();
        var result = sanitizer.detail(detail);
        assertThat(result.getAuthor().userId()).isNull();
        assertThat(result.getUser().displayName()).isEqualTo("名無しさん");
        assertThat(result.getRecentReplies().get(0).getAuthor().socialProfileId()).isNull();
        verify(lookup, times(1)).findWithdrawn(anyCollection());
    }

    @Test void masksAllAuthorIdentifiersInOneBatchAndPreservesPost() {
        var lookup = mock(SharedAuthorWithdrawalLookup.class);
        var label = mock(WithdrawnAuthorLabel.class);
        when(lookup.findWithdrawn(anyCollection())).thenReturn(Set.of(12L));
        when(label.get()).thenReturn("名無しさん");
        var sanitizer = new TimelineWithdrawnAuthor(lookup, label);
        var post = PostResponse.builder().id(1L)
            .author(new PostResponse.PostAuthorDto(12L, 99L, "TEAM", 4L))
            .user(new PostResponse.PostUserDto(12L, "old", "old-avatar"))
            .content(new PostResponse.PostContentDto("body", null, null, "PUBLISHED", null, false)).build();
        var result = sanitizer.posts(List.of(post, post));
        assertThat(result.get(0).getAuthor().userId()).isNull();
        assertThat(result.get(0).getAuthor().socialProfileId()).isNull();
        assertThat(result.get(0).getAuthor().postedAsId()).isEqualTo(4L);
        assertThat(result.get(0).getUser().id()).isNull();
        assertThat(result.get(0).getUser().displayName()).isEqualTo("名無しさん");
        assertThat(result.get(0).getUser().avatarUrl()).isNull();
        assertThat(result.get(0).getContent().content()).isEqualTo("body");
        verify(lookup, times(1)).findWithdrawn(anyCollection());
    }
}
