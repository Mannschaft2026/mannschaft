package com.mannschaft.app.event;

import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.event.dto.EventResponse;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.service.EventService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261021-0661: イベント一覧（チーム・組織のメンバー向け一覧、および公開ページの一覧）の並び替えキー
 * {@code created_at} が同値のとき、ページ間で行が重複・欠落しないこと。
 *
 * <p>発見時の再現: 同一秒に作成された 55 件を 3 ページで取ると、重複を除いて 49 件になった。
 * 是正は ORDER BY の末尾に一意な二次キー {@code id DESC} を付けること
 * （{@code EventRepository#findByScopeTypeAndScopeId[AndStatus]OrderByCreatedAtDescIdDesc}・
 * {@code findPublicByTeamId}・{@code findPublicByOrganizationId}）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261021-0661: イベント一覧のページングは同一秒作成の行でも重複・欠落しない")
class EventListPagingTieBreakerIT extends AbstractMySqlIntegrationTest {

    private static final int ROWS = 55;
    private static final int PAGE_SIZE = 20;

    @Autowired
    private EventService eventService;

    @Autowired
    private EventRepository eventRepository;

    @PersistenceContext
    private EntityManager em;

    private long scopeIdBase;
    private String slugPrefix;

    @BeforeEach
    void setUp() {
        // scope_id は多態参照で FK を持たない。他テストのデータと混ざらない値にする。
        long uniq = System.nanoTime() % 1_000_000_000L;
        scopeIdBase = 9_000_000_000L + uniq;
        slugPrefix = "tie0661-" + Long.toString(uniq, 36);
    }

    @ParameterizedTest(name = "{0} / status 指定={1}")
    @CsvSource({"TEAM, false", "TEAM, true", "ORGANIZATION, false", "ORGANIZATION, true"})
    @DisplayName("メンバー向け一覧: 同一秒に作成された 55 件を 20 件ずつ 3 ページで取ると、全件がちょうど 1 回ずつ id 降順で現れる")
    void メンバー向け一覧_ページ間で重複も欠落もしない(EventScopeType scopeType, boolean filterStatus) {
        long scopeId = scopeIdBase + scopeType.ordinal();
        List<Long> inserted = insertEventsAtSameSecond(scopeType, scopeId);

        List<Long> fetched = fetchAllPages(page -> eventService.listEvents(
                scopeType, scopeId, filterStatus ? EventStatus.PUBLISHED.name() : null,
                PageRequests.of(page, PAGE_SIZE)).map(EventResponse::getId));

        assertAllExactlyOnceInIdDesc(fetched, inserted);
    }

    @Test
    @DisplayName("公開ページのチーム一覧: 同一秒に作成された 55 件がページ間で重複・欠落しない")
    void 公開チーム一覧_ページ間で重複も欠落もしない() {
        long scopeId = scopeIdBase + 10;
        List<Long> inserted = insertEventsAtSameSecond(EventScopeType.TEAM, scopeId);

        List<Long> fetched = fetchAllPages(page -> eventRepository
                .findPublicByTeamId(scopeId, PageRequests.of(page, PAGE_SIZE)).map(EventEntity::getId));

        assertAllExactlyOnceInIdDesc(fetched, inserted);
    }

    @Test
    @DisplayName("公開ページの組織一覧: 同一秒に作成された 55 件がページ間で重複・欠落しない")
    void 公開組織一覧_ページ間で重複も欠落もしない() {
        long scopeId = scopeIdBase + 11;
        List<Long> inserted = insertEventsAtSameSecond(EventScopeType.ORGANIZATION, scopeId);

        List<Long> fetched = fetchAllPages(page -> eventRepository
                .findPublicByOrganizationId(scopeId, PageRequests.of(page, PAGE_SIZE)).map(EventEntity::getId));

        assertAllExactlyOnceInIdDesc(fetched, inserted);
    }

    private List<Long> fetchAllPages(IntFunction<Page<Long>> pageFetcher) {
        List<Long> fetched = new ArrayList<>();
        for (int page = 0; page * PAGE_SIZE < ROWS; page++) {
            Page<Long> result = pageFetcher.apply(page);
            assertThat(result.getTotalElements()).isEqualTo(ROWS);
            fetched.addAll(result.getContent());
        }
        return fetched;
    }

    private static void assertAllExactlyOnceInIdDesc(List<Long> fetched, List<Long> inserted) {
        assertThat(fetched)
                .as("ページをまたいで重複・欠落なく、二次キー id の降順で並ぶこと")
                .hasSize(ROWS)
                .doesNotHaveDuplicates()
                .containsExactlyElementsOf(inserted.stream().sorted(Comparator.reverseOrder()).toList());
    }

    private List<Long> insertEventsAtSameSecond(EventScopeType scopeType, long scopeId) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            EventEntity saved = eventRepository.save(EventEntity.builder()
                    .scopeType(scopeType)
                    .scopeId(scopeId)
                    .slug(slugPrefix + "-" + scopeId % 100 + "-" + i)
                    .status(EventStatus.PUBLISHED)
                    .visibility(EventVisibility.PUBLIC)
                    .isApprovalRequired(false)
                    .build());
            ids.add(saved.getId());
        }
        em.flush();
        // CSV 取込などの一括作成を模して、作成日時を同一秒にそろえる。
        em.createNativeQuery("UPDATE events SET created_at = '2026-10-21 06:51:00' "
                        + "WHERE scope_type = :scopeType AND scope_id = :scopeId")
                .setParameter("scopeType", scopeType.name())
                .setParameter("scopeId", scopeId)
                .executeUpdate();
        em.clear();
        return ids;
    }
}
