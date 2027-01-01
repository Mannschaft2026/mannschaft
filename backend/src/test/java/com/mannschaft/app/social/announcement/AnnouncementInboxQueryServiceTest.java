package com.mannschaft.app.social.announcement;

import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService.AnnouncementRow;
import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService.ScopeAccess;
import jakarta.persistence.Tuple;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 受信箱用のお知らせの窓口: スコープのまとめ方・IN 句の分割・全スコープ合計の上限（CMP-270101-0901）。 */
@DisplayName("AnnouncementInboxQueryService 単体テスト")
class AnnouncementInboxQueryServiceTest {

    private final AnnouncementFeedQueryRepository feedQueryRepository = mock(AnnouncementFeedQueryRepository.class);
    private final AnnouncementReadStatusRepository readStatusRepository = mock(AnnouncementReadStatusRepository.class);
    private final AnnouncementInboxQueryService service =
            new AnnouncementInboxQueryService(feedQueryRepository, readStatusRepository);

    @Test
    @DisplayName("種別と可視性の集合が同じスコープを 1 本にまとめ、ロールが違うスコープの可視性は混ぜない")
    void groupsByTypeAndVisibility() {
        service.findRows(List.of(
                new ScopeAccess(AnnouncementScopeType.TEAM, 1L, "MEMBER"),
                new ScopeAccess(AnnouncementScopeType.TEAM, 2L, "ADMIN"),
                new ScopeAccess(AnnouncementScopeType.TEAM, 3L, "SUPPORTER"),
                new ScopeAccess(AnnouncementScopeType.ORGANIZATION, 1L, "MEMBER"),
                new ScopeAccess(AnnouncementScopeType.TEAM, 4L, null)), 10);

        verify(feedQueryRepository).findInboxRows(AnnouncementScopeType.TEAM, List.of(1L, 2L),
                AnnouncementVisibility.allowedFor("MEMBER"), 10);
        verify(feedQueryRepository).findInboxRows(AnnouncementScopeType.TEAM, List.of(3L),
                AnnouncementVisibility.allowedFor("SUPPORTER"), 10);
        verify(feedQueryRepository).findInboxRows(AnnouncementScopeType.ORGANIZATION, List.of(1L),
                AnnouncementVisibility.allowedFor("MEMBER"), 10);
        verify(feedQueryRepository).findInboxRows(AnnouncementScopeType.TEAM, List.of(4L), Set.of("PUBLIC"), 10);
        verify(feedQueryRepository, times(4)).findInboxRows(any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("所属が 1000 件を超えたら IN 句を分け、上限は合計に掛けて優先度の高い順・新しい順に残す")
    void chunksScopesAndLimitsTotal() {
        LocalDateTime now = LocalDateTime.of(2027, 1, 1, 0, 0);
        List<Tuple> first = List.of(row(1L, "NORMAL", now), row(2L, "NORMAL", now.minusDays(1)));
        List<Tuple> second = List.of(row(3L, "URGENT", now.minusYears(1)), row(4L, "IMPORTANT", now.minusYears(1)));
        given(feedQueryRepository.findInboxRows(any(), any(), any(), eq(3))).willReturn(first, second);

        List<AnnouncementRow> rows = service.findRows(LongStream.rangeClosed(1, 1001)
                .mapToObj(id -> new ScopeAccess(AnnouncementScopeType.TEAM, id, "MEMBER")).toList(), 3);

        assertThat(rows).extracting(AnnouncementRow::id).containsExactly(3L, 4L, 1L);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Long>> scopeIds = ArgumentCaptor.forClass(Collection.class);
        verify(feedQueryRepository, times(2)).findInboxRows(any(), scopeIds.capture(), any(), eq(3));
        assertThat(scopeIds.getAllValues()).extracting(Collection::size).containsExactly(1000, 1);
    }

    @Test
    @DisplayName("既読の照会は 1000 件ずつに分ける")
    void chunksReadStatus() {
        List<Integer> sizes = new ArrayList<>();
        given(readStatusRepository.findByUserIdAndAnnouncementFeedIdIn(eq(1L), any())).willAnswer(call -> {
            List<Long> ids = call.getArgument(1);
            sizes.add(ids.size());
            AnnouncementReadStatusEntity read = mock(AnnouncementReadStatusEntity.class);
            given(read.getAnnouncementFeedId()).willReturn(ids.getFirst());
            return List.of(read);
        });

        Set<Long> readIds = service.findReadIds(1L, LongStream.rangeClosed(1, 2001).boxed().toList());

        assertThat(sizes).containsExactly(1000, 1000, 1);
        assertThat(readIds).containsExactlyInAnyOrder(1L, 1001L, 2001L);
    }

    private static Tuple row(Long id, String priority, LocalDateTime createdAt) {
        Tuple tuple = mock(Tuple.class);
        given(tuple.get("id", Long.class)).willReturn(id);
        given(tuple.get("priority", String.class)).willReturn(priority);
        given(tuple.get("createdAt", LocalDateTime.class)).willReturn(createdAt);
        return tuple;
    }
}
