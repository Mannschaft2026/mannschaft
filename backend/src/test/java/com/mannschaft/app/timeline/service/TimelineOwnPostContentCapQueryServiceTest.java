package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-D4b: 個人ダッシュボードの「自分の投稿」から閲覧できなくなったチームの投稿を除く照会（AC-0159-23）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TimelineOwnPostContentCapQueryService")
class TimelineOwnPostContentCapQueryServiceTest {

    private static final Long USER_ID = 10L;

    @Mock private TimelinePostRepository timelinePostRepository;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @InjectMocks private TimelineOwnPostContentCapQueryService service;

    @Test
    @DisplayName("チームへの投稿が無ければ門を呼ばず従来の取得を使う")
    void チームへの投稿が無い() {
        TimelinePostEntity post = TimelinePostEntity.builder().userId(USER_ID).content("個人").build();
        given(timelinePostRepository.findDistinctOwnPostScopeIds(USER_ID, PostScopeType.TEAM)).willReturn(List.of());
        given(timelinePostRepository.findByUserIdOrderByCreatedAtDesc(USER_ID, PageRequest.of(0, 5)))
                .willReturn(List.of(post));

        assertThat(service.findOwnRecentPostsWithinTeamContentCap(USER_ID, 5))
                .extracting(summary -> summary.get(TimelineOwnPostContentCapQueryService.KEY_CONTENT)).containsExactly("個人");
        verifyNoInteractions(scopeContentAccessGate);
    }

    @Test
    @DisplayName("上限を越えるチームが無ければ従来の取得を使う")
    void 上限を越えるチームが無い() {
        given(timelinePostRepository.findDistinctOwnPostScopeIds(USER_ID, PostScopeType.TEAM)).willReturn(List.of(1L, 2L));
        given(scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(USER_ID, List.of(1L, 2L))).willReturn(Set.of());
        given(timelinePostRepository.findByUserIdOrderByCreatedAtDesc(USER_ID, PageRequest.of(0, 5)))
                .willReturn(List.of());

        assertThat(service.findOwnRecentPostsWithinTeamContentCap(USER_ID, 5)).isEmpty();
        verify(timelinePostRepository, never()).findOwnPostsExcludingScopeIds(anyLong(), any(), anyCollection(), any());
    }

    @Test
    @DisplayName("上限を越えるチームがあれば、件数の制限より前にそのチームへの投稿を除いて取得する")
    void 上限を越えるチームを除いて取得する() {
        TimelinePostEntity post = TimelinePostEntity.builder().userId(USER_ID).content("残る投稿").build();
        given(timelinePostRepository.findDistinctOwnPostScopeIds(USER_ID, PostScopeType.TEAM)).willReturn(List.of(1L, 2L));
        given(scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(USER_ID, List.of(1L, 2L))).willReturn(Set.of(2L));
        given(timelinePostRepository.findOwnPostsExcludingScopeIds(USER_ID, PostScopeType.TEAM, Set.of(2L),
                PageRequest.of(0, 5))).willReturn(List.of(post));

        assertThat(service.findOwnRecentPostsWithinTeamContentCap(USER_ID, 5))
                .extracting(summary -> summary.get(TimelineOwnPostContentCapQueryService.KEY_CONTENT)).containsExactly("残る投稿");
        verify(timelinePostRepository, never()).findByUserIdOrderByCreatedAtDesc(anyLong(), any());
    }
}
