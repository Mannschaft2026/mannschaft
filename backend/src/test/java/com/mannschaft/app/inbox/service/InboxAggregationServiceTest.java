package com.mannschaft.app.inbox.service;

import com.mannschaft.app.inbox.InboxLabelSuggestion;
import com.mannschaft.app.inbox.InboxPriority;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.InboxState;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.dto.InboxItemRef;
import com.mannschaft.app.inbox.dto.InboxPageResponse;
import com.mannschaft.app.inbox.dto.LabelDto;
import com.mannschaft.app.inbox.dto.SuggestedLabelDto;
import com.mannschaft.app.inbox.entity.NotificationLabelEntity;
import com.mannschaft.app.inbox.entity.InboxLabelLinkEntity;
import com.mannschaft.app.inbox.entity.NotificationLabelEntity;
import com.mannschaft.app.inbox.repository.InboxItemStateRepository;
import com.mannschaft.app.inbox.repository.InboxLabelLinkRepository;
import com.mannschaft.app.inbox.repository.NotificationLabelRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.mannschaft.app.inbox.service.InboxRowFixtures.stubSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * F04.11 {@link InboxAggregationService} 単体テスト（Mockito）。
 *
 * <p>設計書 03_business_logic.md §4・04_security_operations.md §1.2 から、IDOR 除外・状態マージ優先順位・
 * スヌーズ自動復帰・N+1 回避（まとめ取り）・フィルタ・ソートを受け入れ条件化する。
 * MVP は NOTIFICATION + TODO_DUE の 2 アダプタ前提（残 3 ソースは出陣③）。</p>
 *
 * <p><b>test-first（red 想定）</b>: 本体は三陣で実装する。現段階は
 * {@link UnsupportedOperationException} で失敗するのが正しい。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("InboxAggregationService 単体テスト")
class InboxAggregationServiceTest {

    private static final Long USER_ID = 1L;

    @Mock
    private InboxSourceAdapter notificationAdapter;

    @Mock
    private InboxSourceAdapter todoDueAdapter;

    @Mock
    private InboxItemStateRepository itemStateRepository;

    @Mock
    private InboxLabelLinkRepository labelLinkRepository;

    @Mock
    private NotificationLabelRepository labelRepository;

    /**
     * 自動ラベリング提案の静的ルール（Phase 4・案C）。多くのテストは提案を検証しないため
     * 既定で「提案なし（空リスト）」をスタブする。提案検証テスト（{@link Suggestions}）では個別に上書きする。
     */
    @Mock
    private InboxLabelSuggestionRules suggestionRules;

    private InboxAggregationService service;

    @BeforeEach
    void setUp() {
        given(notificationAdapter.sourceType()).willReturn(InboxSourceType.NOTIFICATION);
        given(todoDueAdapter.sourceType()).willReturn(InboxSourceType.TODO_DUE);
        // 既定: 提案なし（提案を検証しない大多数のテストで余計な提案が混ざらないようにする）
        given(suggestionRules.suggest(any(), any())).willReturn(List.of());
        // List<InboxSourceAdapter> は @InjectMocks で注入できないため手動構築する。
        service = new InboxAggregationService(
                List.of(notificationAdapter, todoDueAdapter),
                itemStateRepository,
                labelLinkRepository,
                labelRepository,
                suggestionRules,
                org.mockito.Mockito.mock(com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.class), 20_000);
    }

    /**
     * 統一 DTO を組み立てるヘルパー（オーバーレイ未マージの素の項目）。
     * canonicalRef は自分自身キー（畳まれない）・groupCount=1・members 自分 1 件を既定とする。
     */
    private InboxItemDto item(InboxSourceType type, Long sourceId, InboxPriority priority,
                              LocalDateTime occurredAt) {
        String selfKey = type.name() + ":" + sourceId;
        return new InboxItemDto(
                selfKey, type, sourceId, "title", "excerpt",
                priority, null, "/x/" + sourceId, occurredAt, InboxState.UNREAD, null, List.of(),
                selfKey, 1, List.of(new com.mannschaft.app.inbox.dto.InboxItemRef(type, sourceId)));
    }

    /**
     * canonicalRef・state を明示した統一 DTO ヘルパー（名寄せテスト用）。
     * 同一 canonicalRef を渡した複数項目は集約で 1 カードへ畳まれる。
     */
    private InboxItemDto itemWithRef(InboxSourceType type, Long sourceId, InboxPriority priority,
                                     LocalDateTime occurredAt, String canonicalRef,
                                     InboxState state, List<LabelDto> labels) {
        String selfKey = type.name() + ":" + sourceId;
        return new InboxItemDto(
                selfKey, type, sourceId, "title", "excerpt",
                priority, null, "/x/" + sourceId, occurredAt, state, null, labels,
                canonicalRef, 1, List.of(new com.mannschaft.app.inbox.dto.InboxItemRef(type, sourceId)));
    }

    // ─────────────────────────────────────────────────────────────────
    // IDOR: アダプタには userId を伝播し、他人宛て通知は混ざらない
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("IDOR 除外")
    class Idor {

        @Test
        @DisplayName("各アダプタの fetch に currentUserId が伝播する")
        void propagatesUserIdToAdapters() {
            stubSource(notificationAdapter, List.of());
            stubSource(todoDueAdapter, List.of());

            service.getInbox(USER_ID, "INBOX", null, null, null, 0, 20);

            verify(notificationAdapter).fetchRows(eq(USER_ID), anyInt());
            verify(todoDueAdapter).fetchRows(eq(USER_ID), anyInt());
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // 状態マージ優先順位: ARCHIVED > SNOOZED > READ > UNREAD
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("状態マージ優先順位（ARCHIVED > SNOOZED > READ > UNREAD）")
    class StateMerge {

        @Test
        @DisplayName("オーバーレイで archived_at がある項目は ARCHIVED に確定する")
        void archivedWins() {
            InboxItemDto raw = item(InboxSourceType.NOTIFICATION, 10L, InboxPriority.NORMAL,
                    LocalDateTime.now());
            stubSource(notificationAdapter, List.of(raw));
            stubSource(todoDueAdapter, List.of());
            var stateRow = new com.mannschaft.app.inbox.entity.InboxItemStateEntity();
            stateRow.setUserId(USER_ID);
            stateRow.setSourceType(InboxSourceType.NOTIFICATION);
            stateRow.setSourceId(10L);
            stateRow.setArchivedAt(LocalDateTime.now());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any()))
                    .willReturn(List.of(stateRow));

            InboxPageResponse res = service.getInbox(USER_ID, "ARCHIVED", null, null, null, 0, 20);

            assertThat(res.items())
                    .singleElement()
                    .extracting(InboxItemDto::state)
                    .isEqualTo(InboxState.ARCHIVED);
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // スヌーズ自動復帰: state=INBOX は snoozed_until <= now を含む
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("スヌーズ自動復帰")
    class SnoozeAutoReturn {

        @Test
        @DisplayName("期限切れスヌーズ（snoozed_until <= now）は state=INBOX に出る")
        void expiredSnooze_appearsInInbox() {
            InboxItemDto raw = item(InboxSourceType.NOTIFICATION, 20L, InboxPriority.NORMAL,
                    LocalDateTime.now());
            stubSource(notificationAdapter, List.of(raw));
            stubSource(todoDueAdapter, List.of());
            var expired = new com.mannschaft.app.inbox.entity.InboxItemStateEntity();
            expired.setUserId(USER_ID);
            expired.setSourceType(InboxSourceType.NOTIFICATION);
            expired.setSourceId(20L);
            expired.setSnoozedUntil(LocalDateTime.now().minusHours(1));
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any()))
                    .willReturn(List.of(expired));

            InboxPageResponse res = service.getInbox(USER_ID, "INBOX", null, null, null, 0, 20);

            assertThat(res.items()).extracting(InboxItemDto::sourceId).contains(20L);
        }

        @Test
        @DisplayName("未来スヌーズ（snoozed_until > now）は state=INBOX に出ない")
        void futureSnooze_hiddenFromInbox() {
            InboxItemDto raw = item(InboxSourceType.NOTIFICATION, 21L, InboxPriority.NORMAL,
                    LocalDateTime.now());
            stubSource(notificationAdapter, List.of(raw));
            stubSource(todoDueAdapter, List.of());
            var future = new com.mannschaft.app.inbox.entity.InboxItemStateEntity();
            future.setUserId(USER_ID);
            future.setSourceType(InboxSourceType.NOTIFICATION);
            future.setSourceId(21L);
            future.setSnoozedUntil(LocalDateTime.now().plusHours(3));
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any()))
                    .willReturn(List.of(future));

            InboxPageResponse res = service.getInbox(USER_ID, "INBOX", null, null, null, 0, 20);

            assertThat(res.items()).extracting(InboxItemDto::sourceId).doesNotContain(21L);
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // N+1 回避: オーバーレイ/ラベルはまとめ取り（ソース件数に依らず定数回）
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("N+1 回避（まとめ取り）")
    class NoNPlusOne {

        @Test
        @DisplayName("オーバーレイ状態は種別ごとにまとめ取り（各1000件以下なら2種別で2回）")
        void overlayFetchedOnce() {
            // 同じソースの項目ごとには引かず、2種別の状態をそれぞれ1回で読む
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.NORMAL, LocalDateTime.now()),
                    item(InboxSourceType.NOTIFICATION, 2L, InboxPriority.NORMAL, LocalDateTime.now()),
                    item(InboxSourceType.NOTIFICATION, 3L, InboxPriority.NORMAL, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of(
                    item(InboxSourceType.TODO_DUE, 4L, InboxPriority.HIGH, LocalDateTime.now())));

            service.getInbox(USER_ID, "INBOX", null, null, null, 0, 20);

            verify(itemStateRepository, times(2)).findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any());
        }

        @Test
        @DisplayName("ラベルは sourceType ごとにまとめ取り（item 毎には引かない＝最大ソース種別数回）")
        void labelsFetchedBounded() {
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.NORMAL, LocalDateTime.now()),
                    item(InboxSourceType.NOTIFICATION, 2L, InboxPriority.NORMAL, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of(
                    item(InboxSourceType.TODO_DUE, 3L, InboxPriority.HIGH, LocalDateTime.now())));

            service.getInbox(USER_ID, "INBOX", null, null, null, 0, 20);

            // sourceType ごとに 1 回（最大 2 回）＝ item 件数（3）に比例しない
            verify(labelLinkRepository, org.mockito.Mockito.atMost(2))
                    .findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any());
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // フィルタ・ソート
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("フィルタ・ソート")
    class FilterAndSort {

        @Test
        @DisplayName("sourceType フィルタ: NOTIFICATION 指定で TODO_DUE は除外される")
        void filterBySourceType() {
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.NORMAL, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of(
                    item(InboxSourceType.TODO_DUE, 2L, InboxPriority.HIGH, LocalDateTime.now())));
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxPageResponse res = service.getInbox(
                    USER_ID, "ALL", null, List.of(InboxSourceType.NOTIFICATION), null, 0, 20);

            assertThat(res.items()).extracting(InboxItemDto::sourceType)
                    .containsOnly(InboxSourceType.NOTIFICATION);
        }

        @Test
        @DisplayName("priority フィルタ: URGENT 指定で NORMAL は除外される")
        void filterByPriority() {
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.URGENT, LocalDateTime.now()),
                    item(InboxSourceType.NOTIFICATION, 2L, InboxPriority.NORMAL, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxPageResponse res = service.getInbox(
                    USER_ID, "ALL", List.of(InboxPriority.URGENT), null, null, 0, 20);

            assertThat(res.items()).extracting(InboxItemDto::priority)
                    .containsOnly(InboxPriority.URGENT);
        }

        @Test
        @DisplayName("ソート: priority DESC, occurredAt DESC で並ぶ（URGENT が先頭）")
        void sortsByPriorityThenOccurredAt() {
            LocalDateTime now = LocalDateTime.now();
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.NORMAL, now.minusHours(1)),
                    item(InboxSourceType.NOTIFICATION, 2L, InboxPriority.URGENT, now.minusHours(2))));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).first()
                    .extracting(InboxItemDto::priority)
                    .isEqualTo(InboxPriority.URGENT);
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // summary
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("summary")
    class Summary {

        @Test
        @DisplayName("byState / byPriority / bySourceType を返す")
        void returnsCounts() {
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.URGENT, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            var summary = service.getSummary(USER_ID);

            assertThat(summary.bySourceType()).containsKey("NOTIFICATION");
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // 出陣③: 5 ソース集約（NOTIFICATION/TODO_DUE + ANNOUNCEMENT/MENTION/CONFIRMABLE）
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("5 ソース集約")
    class FiveSources {

        /** 5 アダプタ（全ソース）を注入したサービスを構築する。 */
        private InboxAggregationService fiveSourceService() {
            InboxSourceAdapter announcementAdapter = org.mockito.Mockito.mock(InboxSourceAdapter.class);
            InboxSourceAdapter mentionAdapter = org.mockito.Mockito.mock(InboxSourceAdapter.class);
            InboxSourceAdapter confirmableAdapter = org.mockito.Mockito.mock(InboxSourceAdapter.class);

            given(announcementAdapter.sourceType()).willReturn(InboxSourceType.ANNOUNCEMENT);
            given(mentionAdapter.sourceType()).willReturn(InboxSourceType.MENTION);
            given(confirmableAdapter.sourceType()).willReturn(InboxSourceType.CONFIRMABLE);

            LocalDateTime now = LocalDateTime.now();
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.NORMAL, now)));
            stubSource(todoDueAdapter, List.of(
                    item(InboxSourceType.TODO_DUE, 2L, InboxPriority.HIGH, now)));
            stubSource(announcementAdapter, List.of(
                    item(InboxSourceType.ANNOUNCEMENT, 3L, InboxPriority.NORMAL, now)));
            stubSource(mentionAdapter, List.of(
                    item(InboxSourceType.MENTION, 4L, InboxPriority.HIGH, now)));
            stubSource(confirmableAdapter, List.of(
                    item(InboxSourceType.CONFIRMABLE, 5L, InboxPriority.URGENT, now)));
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            return new InboxAggregationService(
                    List.of(notificationAdapter, todoDueAdapter, announcementAdapter,
                            mentionAdapter, confirmableAdapter),
                    itemStateRepository,
                    labelLinkRepository,
                    labelRepository,
                    suggestionRules,
                    org.mockito.Mockito.mock(com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.class), 20_000);
        }

        @Test
        @DisplayName("5 ソースすべてが一覧に含まれる")
        void allFiveSourcesAppear() {
            InboxAggregationService svc = fiveSourceService();

            InboxPageResponse res = svc.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).extracting(InboxItemDto::sourceType)
                    .containsExactlyInAnyOrder(
                            InboxSourceType.NOTIFICATION,
                            InboxSourceType.TODO_DUE,
                            InboxSourceType.ANNOUNCEMENT,
                            InboxSourceType.MENTION,
                            InboxSourceType.CONFIRMABLE);
        }

        @Test
        @DisplayName("5 ソースでもオーバーレイのまとめ取りは各種別1回（N+1 回避を維持）")
        void overlayFetchedOncePerSourceAcrossFiveSources() {
            InboxAggregationService svc = fiveSourceService();

            svc.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            verify(itemStateRepository, times(5)).findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any());
        }

        @Test
        @DisplayName("summary の bySourceType に 5 ソースすべてが計上される")
        void summaryCountsAllFive() {
            InboxAggregationService svc = fiveSourceService();

            var summary = svc.getSummary(USER_ID);

            assertThat(summary.bySourceType())
                    .containsKeys("NOTIFICATION", "TODO_DUE", "ANNOUNCEMENT", "MENTION", "CONFIRMABLE");
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // Phase 2: ラベル名の解決（LabelDto の name/color/icon/sortOrder が暫定 null でない）
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("ラベル名解決（Phase 2）")
    class LabelResolution {

        @Test
        @DisplayName("付与済みラベルは name/color/icon/sortOrder まで解決され、暫定 null にならない")
        void resolvesLabelName() {
            UUID labelId = UUID.randomUUID();
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 10L, InboxPriority.NORMAL, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxLabelLinkEntity link = new InboxLabelLinkEntity();
            link.setLabelId(labelId);
            link.setUserId(USER_ID);
            link.setSourceType(InboxSourceType.NOTIFICATION);
            link.setSourceId(10L);
            given(labelLinkRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any()))
                    .willReturn(List.of(link));

            NotificationLabelEntity label = new NotificationLabelEntity();
            label.setId(labelId);
            label.setUserId(USER_ID);
            label.setName("経理");
            label.setColor("#f59e0b");
            label.setIcon("pi-wallet");
            label.setSortOrder(2);
            given(labelRepository.findByIdIn(any())).willReturn(List.of(label));

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement()
                    .extracting(InboxItemDto::labels)
                    .satisfies(labels -> {
                        @SuppressWarnings("unchecked")
                        List<LabelDto> l = (List<LabelDto>) labels;
                        assertThat(l).singleElement().satisfies(dto -> {
                            assertThat(dto.id()).isEqualTo(labelId);
                            assertThat(dto.name()).isEqualTo("経理");
                            assertThat(dto.color()).isEqualTo("#f59e0b");
                            assertThat(dto.icon()).isEqualTo("pi-wallet");
                            assertThat(dto.sortOrder()).isEqualTo(2);
                        });
                    });
        }

        @Test
        @DisplayName("ラベル本体は labelId 集合で 1 回だけまとめ取りする（N+1 回避）")
        void resolvesLabelsInOneFetch() {
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.NORMAL, LocalDateTime.now()),
                    item(InboxSourceType.NOTIFICATION, 2L, InboxPriority.NORMAL, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of(
                    item(InboxSourceType.TODO_DUE, 3L, InboxPriority.HIGH, LocalDateTime.now())));
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            UUID l1 = UUID.randomUUID();
            InboxLabelLinkEntity link1 = new InboxLabelLinkEntity();
            link1.setLabelId(l1);
            link1.setUserId(USER_ID);
            link1.setSourceType(InboxSourceType.NOTIFICATION);
            link1.setSourceId(1L);
            given(labelLinkRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any()))
                    .willReturn(List.of(link1));

            NotificationLabelEntity label = new NotificationLabelEntity();
            label.setId(l1);
            label.setUserId(USER_ID);
            label.setName("tag");
            label.setSortOrder(0);
            given(labelRepository.findByIdIn(any())).willReturn(List.of(label));

            service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            // item 件数（3）に依らず findByIdIn は 1 回のみ
            verify(labelRepository, times(1)).findByIdIn(any());
        }

        @Test
        @DisplayName("論理削除済みラベルのリンク（孤児）は findByIdIn で脱落し、表示に出ない")
        void orphanLinkDropped() {
            UUID deletedLabelId = UUID.randomUUID();
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 10L, InboxPriority.NORMAL, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxLabelLinkEntity link = new InboxLabelLinkEntity();
            link.setLabelId(deletedLabelId);
            link.setUserId(USER_ID);
            link.setSourceType(InboxSourceType.NOTIFICATION);
            link.setSourceId(10L);
            given(labelLinkRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any()))
                    .willReturn(List.of(link));
            // ラベル本体は @SQLRestriction で除外され findByIdIn は空を返す
            given(labelRepository.findByIdIn(any())).willReturn(List.of());

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement()
                    .extracting(InboxItemDto::labels)
                    .satisfies(labels -> assertThat((List<?>) labels).isEmpty());
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // Phase 3 ①: 名寄せ（canonicalRef 畳み込み・groupCount/members）
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("名寄せ（Phase 3 ①）")
    class Dedupe {

        @Test
        @DisplayName("同一 canonicalRef の NOTIFICATION + ANNOUNCEMENT は 1 カードに畳まれ groupCount=2・members 2 件")
        void foldsSameCanonicalRef() {
            LocalDateTime now = LocalDateTime.now();
            stubSource(notificationAdapter, List.of(
                    itemWithRef(InboxSourceType.NOTIFICATION, 100L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.UNREAD, List.of())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            // ANNOUNCEMENT アダプタを追加注入したサービスで同一 canonicalRef を返す
            InboxSourceAdapter announcementAdapter = org.mockito.Mockito.mock(InboxSourceAdapter.class);
            given(announcementAdapter.sourceType()).willReturn(InboxSourceType.ANNOUNCEMENT);
            stubSource(announcementAdapter, List.of(
                    itemWithRef(InboxSourceType.ANNOUNCEMENT, 200L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.READ, List.of())));
            InboxAggregationService svc = new InboxAggregationService(
                    List.of(notificationAdapter, todoDueAdapter, announcementAdapter),
                    itemStateRepository, labelLinkRepository, labelRepository,
                suggestionRules, org.mockito.Mockito.mock(com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.class), 20_000);

            InboxPageResponse res = svc.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement().satisfies(card -> {
                assertThat(card.groupCount()).isEqualTo(2);
                assertThat(card.groupMembers()).extracting(InboxItemRef::sourceType)
                        .containsExactlyInAnyOrder(
                                InboxSourceType.NOTIFICATION, InboxSourceType.ANNOUNCEMENT);
                assertThat(card.canonicalRef()).isEqualTo("BLOG_POST:7");
            });
        }

        @Test
        @DisplayName("異なる実体（canonicalRef が違う）は畳まれない（誤突合の安全弁）")
        void doesNotFoldDifferentEntities() {
            LocalDateTime now = LocalDateTime.now();
            stubSource(notificationAdapter, List.of(
                    itemWithRef(InboxSourceType.NOTIFICATION, 100L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.UNREAD, List.of()),
                    itemWithRef(InboxSourceType.NOTIFICATION, 101L, InboxPriority.NORMAL, now,
                            "BLOG_POST:8", InboxState.UNREAD, List.of())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).hasSize(2);
            assertThat(res.items()).allSatisfy(card -> assertThat(card.groupCount()).isEqualTo(1));
        }

        @Test
        @DisplayName("正規化不能（自分自身キー）の 2 件は畳まれない（誤突合の安全弁）")
        void doesNotFoldSelfKeys() {
            LocalDateTime now = LocalDateTime.now();
            // MENTION の自分自身キーは "MENTION:{id}" でそれぞれ固有 → 別カード
            stubSource(notificationAdapter, List.of(
                    itemWithRef(InboxSourceType.MENTION, 1L, InboxPriority.HIGH, now,
                            "MENTION:1", InboxState.UNREAD, List.of()),
                    itemWithRef(InboxSourceType.MENTION, 2L, InboxPriority.HIGH, now,
                            "MENTION:2", InboxState.UNREAD, List.of())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).hasSize(2);
        }

        @Test
        @DisplayName("単一項目は groupCount=1・members 自分 1 件")
        void singleItemGroupCountOne() {
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.NORMAL, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement().satisfies(card -> {
                assertThat(card.groupCount()).isEqualTo(1);
                assertThat(card.groupMembers()).singleElement()
                        .extracting(InboxItemRef::sourceId).isEqualTo(1L);
            });
        }

        @Test
        @DisplayName("代表は priority 上位（URGENT が代表になる）")
        void representativeIsHighestPriority() {
            LocalDateTime now = LocalDateTime.now();
            stubSource(notificationAdapter, List.of(
                    itemWithRef(InboxSourceType.NOTIFICATION, 100L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.READ, List.of())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxSourceAdapter announcementAdapter = org.mockito.Mockito.mock(InboxSourceAdapter.class);
            given(announcementAdapter.sourceType()).willReturn(InboxSourceType.ANNOUNCEMENT);
            stubSource(announcementAdapter, List.of(
                    itemWithRef(InboxSourceType.ANNOUNCEMENT, 200L, InboxPriority.URGENT, now,
                            "BLOG_POST:7", InboxState.UNREAD, List.of())));
            InboxAggregationService svc = new InboxAggregationService(
                    List.of(notificationAdapter, todoDueAdapter, announcementAdapter),
                    itemStateRepository, labelLinkRepository, labelRepository,
                suggestionRules, org.mockito.Mockito.mock(com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.class), 20_000);

            InboxPageResponse res = svc.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement().satisfies(card -> {
                assertThat(card.priority()).isEqualTo(InboxPriority.URGENT);
                assertThat(card.sourceType()).isEqualTo(InboxSourceType.ANNOUNCEMENT);
            });
        }

        @Test
        @DisplayName("labels は構成メンバーの和集合になる（各メンバーの DB ラベルを統合）")
        void labelsAreUnion() {
            LocalDateTime now = LocalDateTime.now();
            UUID labelA = UUID.randomUUID();
            UUID labelB = UUID.randomUUID();

            stubSource(notificationAdapter, List.of(
                    itemWithRef(InboxSourceType.NOTIFICATION, 100L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.UNREAD, List.of())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxSourceAdapter announcementAdapter = org.mockito.Mockito.mock(InboxSourceAdapter.class);
            given(announcementAdapter.sourceType()).willReturn(InboxSourceType.ANNOUNCEMENT);
            stubSource(announcementAdapter, List.of(
                    itemWithRef(InboxSourceType.ANNOUNCEMENT, 200L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.UNREAD, List.of())));

            // ラベルは DB 経由（labelLinkRepository → labelRepository）で解決される。
            // NOTIFICATION:100 → labelA、ANNOUNCEMENT:200 → labelB を付与する。
            InboxLabelLinkEntity linkA = new InboxLabelLinkEntity();
            linkA.setLabelId(labelA);
            linkA.setUserId(USER_ID);
            linkA.setSourceType(InboxSourceType.NOTIFICATION);
            linkA.setSourceId(100L);
            InboxLabelLinkEntity linkB = new InboxLabelLinkEntity();
            linkB.setLabelId(labelB);
            linkB.setUserId(USER_ID);
            linkB.setSourceType(InboxSourceType.ANNOUNCEMENT);
            linkB.setSourceId(200L);
            given(labelLinkRepository.findByUserIdAndSourceTypeAndSourceIdIn(
                    any(), org.mockito.ArgumentMatchers.eq(InboxSourceType.NOTIFICATION), any()))
                    .willReturn(List.of(linkA));
            given(labelLinkRepository.findByUserIdAndSourceTypeAndSourceIdIn(
                    any(), org.mockito.ArgumentMatchers.eq(InboxSourceType.ANNOUNCEMENT), any()))
                    .willReturn(List.of(linkB));

            NotificationLabelEntity la = new NotificationLabelEntity();
            la.setId(labelA);
            la.setUserId(USER_ID);
            la.setName("A");
            la.setSortOrder(0);
            NotificationLabelEntity lb = new NotificationLabelEntity();
            lb.setId(labelB);
            lb.setUserId(USER_ID);
            lb.setName("B");
            lb.setSortOrder(1);
            given(labelRepository.findByIdIn(any())).willReturn(List.of(la, lb));

            InboxAggregationService svc = new InboxAggregationService(
                    List.of(notificationAdapter, todoDueAdapter, announcementAdapter),
                    itemStateRepository, labelLinkRepository, labelRepository,
                suggestionRules, org.mockito.Mockito.mock(com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.class), 20_000);

            InboxPageResponse res = svc.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement()
                    .extracting(InboxItemDto::labels)
                    .satisfies(labels -> {
                        @SuppressWarnings("unchecked")
                        List<LabelDto> l = (List<LabelDto>) labels;
                        assertThat(l).extracting(LabelDto::id)
                                .containsExactlyInAnyOrder(labelA, labelB);
                    });
        }

        @Test
        @DisplayName("state は最も未処理側（UNREAD + READ → UNREAD）になる")
        void stateIsMostUnprocessed() {
            LocalDateTime now = LocalDateTime.now();
            stubSource(notificationAdapter, List.of(
                    itemWithRef(InboxSourceType.NOTIFICATION, 100L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.READ, List.of())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());

            InboxSourceAdapter announcementAdapter = org.mockito.Mockito.mock(InboxSourceAdapter.class);
            given(announcementAdapter.sourceType()).willReturn(InboxSourceType.ANNOUNCEMENT);
            stubSource(announcementAdapter, List.of(
                    itemWithRef(InboxSourceType.ANNOUNCEMENT, 200L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.UNREAD, List.of())));
            InboxAggregationService svc = new InboxAggregationService(
                    List.of(notificationAdapter, todoDueAdapter, announcementAdapter),
                    itemStateRepository, labelLinkRepository, labelRepository,
                suggestionRules, org.mockito.Mockito.mock(com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.class), 20_000);

            InboxPageResponse res = svc.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement()
                    .extracting(InboxItemDto::state).isEqualTo(InboxState.UNREAD);
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // ページング（2 段で読む・完全全順序。CMP-270101-0901）
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("ページング（2 段で読む。CMP-270101-0901）")
    class TwoStagePaging {

        /** 全項目を持つソースを模す。1 段目に渡された上限と、2 段目に聞かれた ID を記録する。 */
        private class FakeAdapter implements InboxSourceAdapter {
            private final InboxSourceType type;
            private final List<InboxItemDto> all;
            private final List<Integer> maxItems = new ArrayList<>();
            private final List<Long> contentIds = new ArrayList<>();

            FakeAdapter(InboxSourceType type, List<InboxItemDto> all) {
                this.type = type;
                this.all = all;
            }

            @Override
            public InboxSourceType sourceType() {
                return type;
            }

            @Override
            public InboxSourceRows fetchRows(Long userId, int max) {
                maxItems.add(max);
                return InboxRowFixtures.rows(all, max);
            }

            @Override
            public Map<Long, InboxItemContent> fetchContents(Long userId, List<Long> sourceIds) {
                contentIds.addAll(sourceIds);
                return InboxRowFixtures.contents(all, sourceIds);
            }

            @Override
            public boolean isVisibleTo(Long userId, Long sourceId) {
                return true;
            }
        }

        /** NOTIFICATION ソースの項目を occurredAt 降順（新着順）に N 件生成する（全件 NORMAL）。 */
        private List<InboxItemDto> notifications(int count) {
            LocalDateTime base = LocalDateTime.of(2026, 1, 1, 0, 0);
            List<InboxItemDto> list = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                // i が小さいほど新しい（base から i 分ずつ古くする）→ 自ソース内で新着順
                list.add(item(InboxSourceType.NOTIFICATION, (long) (1000 + i),
                        InboxPriority.NORMAL, base.minusMinutes(i)));
            }
            return list;
        }

        private InboxAggregationService serviceWith(InboxSourceAdapter... adapters) {
            return serviceWith(20_000, adapters);
        }

        private InboxAggregationService serviceWith(int maxItems, InboxSourceAdapter... adapters) {
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());
            return new InboxAggregationService(
                    List.of(adapters),
                    itemStateRepository, labelLinkRepository, labelRepository,
                    suggestionRules, org.mockito.Mockito.mock(com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.class), maxItems);
        }

        @Test
        @DisplayName("page0 と page1 は重複・欠落なく連続する")
        void pagesAreContiguousNoOverlapNoGap() {
            // 単一ソースに 100 件。size=10 で page0/page1 を取り、連続性を検証する。
            FakeAdapter notif =
                    new FakeAdapter(InboxSourceType.NOTIFICATION, notifications(100));
            InboxAggregationService svc = serviceWith(notif);

            InboxPageResponse p0 = svc.getInbox(USER_ID, "ALL", null, null, null, 0, 10);
            InboxPageResponse p1 = svc.getInbox(USER_ID, "ALL", null, null, null, 1, 10);

            assertThat(p0.items()).hasSize(10);
            assertThat(p1.items()).hasSize(10);

            List<Long> ids0 = p0.items().stream().map(InboxItemDto::sourceId).toList();
            List<Long> ids1 = p1.items().stream().map(InboxItemDto::sourceId).toList();

            // 重複なし
            assertThat(ids0).doesNotContainAnyElementsOf(ids1);

            // 欠落なし: 全 100 件を新着順に並べた上位 20 件＝page0(0..9)+page1(10..19) と一致する。
            // notifications() は新着順（id=1000 が最新）なので上位 20 = id 1000..1019。
            List<Long> expectedTop20 = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                expectedTop20.add((long) (1000 + i));
            }
            List<Long> actualTop20 = new ArrayList<>(ids0);
            actualTop20.addAll(ids1);
            assertThat(actualTop20).containsExactlyElementsOf(expectedTop20);
        }

        @Test
        @DisplayName("ソースが新しい順に返しても、『古いが URGENT』は新着 NORMAL 多数があっても page0 先頭に出る")
        void oldUrgentSurfacesOnPage0RegardlessOfSourceOrder() {
            LocalDateTime old = LocalDateTime.of(2025, 1, 1, 0, 0);
            LocalDateTime base = LocalDateTime.of(2026, 6, 1, 0, 0);
            List<InboxItemDto> newestFirst = new ArrayList<>();
            // 新しい NORMAL を多数（30 件）＝size を超える件数で「埋もれ」を再現し、古い URGENT を末尾に置く
            for (int i = 0; i < 30; i++) {
                newestFirst.add(item(InboxSourceType.NOTIFICATION, (long) (2000 + i),
                        InboxPriority.NORMAL, base.minusMinutes(i)));
            }
            newestFirst.add(item(InboxSourceType.NOTIFICATION, 999L, InboxPriority.URGENT, old));
            FakeAdapter notif =
                    new FakeAdapter(InboxSourceType.NOTIFICATION, newestFirst);
            InboxAggregationService svc = serviceWith(notif);

            InboxPageResponse p0 = svc.getInbox(USER_ID, "ALL", null, null, null, 0, 10);

            assertThat(p0.items()).first().satisfies(card -> {
                assertThat(card.priority()).isEqualTo(InboxPriority.URGENT);
                assertThat(card.sourceId()).isEqualTo(999L);
            });
        }

        @Test
        @DisplayName("境界: 全 size 件ちょうどなら hasMore=false、size+1 件なら hasMore=true")
        void hasMoreAtPageBoundary() {
            // size ちょうど（10 件）→ hasMore=false
            FakeAdapter exact =
                    new FakeAdapter(InboxSourceType.NOTIFICATION, notifications(10));
            InboxPageResponse resExact = serviceWith(exact)
                    .getInbox(USER_ID, "ALL", null, null, null, 0, 10);
            assertThat(resExact.items()).hasSize(10);
            assertThat(resExact.hasMore()).isFalse();

            // size+1 件（11 件）→ page0 は 10 件・hasMore=true
            FakeAdapter plusOne =
                    new FakeAdapter(InboxSourceType.NOTIFICATION, notifications(11));
            InboxPageResponse resPlus = serviceWith(plusOne)
                    .getInbox(USER_ID, "ALL", null, null, null, 0, 10);
            assertThat(resPlus.items()).hasSize(10);
            assertThat(resPlus.hasMore()).isTrue();
        }

        @Test
        @DisplayName("1 段目はページに依らず設定の上限で全ソースを読み、2 段目は表示するカードの代表だけを読む")
        void readsAllRowsThenOnlyPageContents() {
            FakeAdapter notif = new FakeAdapter(InboxSourceType.NOTIFICATION, notifications(100));
            FakeAdapter todo = new FakeAdapter(InboxSourceType.TODO_DUE, List.of());

            InboxPageResponse res = serviceWith(notif, todo).getInbox(USER_ID, "ALL", null, null, null, 2, 10);

            assertThat(notif.maxItems).containsExactly(20_000);
            assertThat(todo.maxItems).containsExactly(20_000);
            assertThat(notif.contentIds).hasSize(10)
                    .containsExactlyElementsOf(res.items().stream().map(InboxItemDto::sourceId).toList());
            assertThat(todo.contentIds).isEmpty();
            assertThat(res.truncated()).isFalse();
        }

        @Test
        @DisplayName("1 段目の後に消えた項目のカードは出さない（例外にしない）")
        void vanishedItemIsSkipped() {
            FakeAdapter notif = new FakeAdapter(InboxSourceType.NOTIFICATION, notifications(3)) {
                @Override
                public Map<Long, InboxItemContent> fetchContents(Long userId, List<Long> sourceIds) {
                    Map<Long, InboxItemContent> contents = new java.util.HashMap<>(
                            super.fetchContents(userId, sourceIds));
                    contents.remove(1001L);
                    return contents;
                }
            };

            InboxPageResponse res = serviceWith(notif).getInbox(USER_ID, "ALL", null, null, null, 0, 10);

            assertThat(res.items()).extracting(InboxItemDto::sourceId).containsExactly(1000L, 1002L);
        }

        @Test
        @DisplayName("どれか 1 つのソースが上限を超えたら、一覧・サマリとも truncated=true")
        void truncatedWhenAnySourceExceedsMax() {
            FakeAdapter notif = new FakeAdapter(InboxSourceType.NOTIFICATION, notifications(4));
            FakeAdapter todo = new FakeAdapter(InboxSourceType.TODO_DUE, List.of());

            InboxAggregationService over = serviceWith(3, notif, todo);
            assertThat(over.getInbox(USER_ID, "SNOOZED", null, null, null, 0, 10).truncated()).isTrue();
            assertThat(over.getSummary(USER_ID).truncated()).isTrue();

            InboxAggregationService exact = serviceWith(4, notif, todo);
            assertThat(exact.getInbox(USER_ID, "ALL", null, null, null, 0, 10).truncated()).isFalse();
            assertThat(exact.getSummary(USER_ID).truncated()).isFalse();
        }

        @Test
        @DisplayName("同 priority・同 occurredAt の同着は sourceType→sourceId で決定的順序になる（タイブレーク）")
        void tieBreakDeterministicOrder() {
            LocalDateTime t = LocalDateTime.of(2026, 1, 1, 12, 0);
            // すべて priority=NORMAL・occurredAt=t の同着。sourceType/sourceId だけが異なる。
            FakeAdapter notif = new FakeAdapter(InboxSourceType.NOTIFICATION, List.of(
                    item(InboxSourceType.NOTIFICATION, 3L, InboxPriority.NORMAL, t),
                    item(InboxSourceType.NOTIFICATION, 1L, InboxPriority.NORMAL, t),
                    item(InboxSourceType.NOTIFICATION, 2L, InboxPriority.NORMAL, t)));
            FakeAdapter ann = new FakeAdapter(InboxSourceType.ANNOUNCEMENT, List.of(
                    item(InboxSourceType.ANNOUNCEMENT, 9L, InboxPriority.NORMAL, t)));
            InboxAggregationService svc = serviceWith(notif, ann);

            // 2 回呼んで完全に同じ順序になること（決定性）＋ 期待する全順序であること。
            List<org.assertj.core.groups.Tuple> order1 = svc
                    .getInbox(USER_ID, "ALL", null, null, null, 0, 20).items().stream()
                    .map(it -> org.assertj.core.groups.Tuple.tuple(it.sourceType(), it.sourceId()))
                    .toList();
            List<org.assertj.core.groups.Tuple> order2 = svc
                    .getInbox(USER_ID, "ALL", null, null, null, 0, 20).items().stream()
                    .map(it -> org.assertj.core.groups.Tuple.tuple(it.sourceType(), it.sourceId()))
                    .toList();

            assertThat(order1).isEqualTo(order2);
            // ANNOUNCEMENT < NOTIFICATION（名前昇順）→ ANNOUNCEMENT:9 が先頭、その後 NOTIFICATION を id 昇順。
            assertThat(order1).containsExactly(
                    org.assertj.core.groups.Tuple.tuple(InboxSourceType.ANNOUNCEMENT, 9L),
                    org.assertj.core.groups.Tuple.tuple(InboxSourceType.NOTIFICATION, 1L),
                    org.assertj.core.groups.Tuple.tuple(InboxSourceType.NOTIFICATION, 2L),
                    org.assertj.core.groups.Tuple.tuple(InboxSourceType.NOTIFICATION, 3L));
        }

        @Test
        @DisplayName("名寄せ畳み込み後の件数でページング（hasMore）が決まる")
        void pagingUsesFoldedCount() {
            LocalDateTime now = LocalDateTime.of(2026, 1, 1, 0, 0);
            // 同一 canonicalRef の 2 件（NOTIFICATION + ANNOUNCEMENT）＝畳むと 1 件。
            FakeAdapter notif = new FakeAdapter(InboxSourceType.NOTIFICATION, List.of(
                    itemWithRef(InboxSourceType.NOTIFICATION, 100L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.UNREAD, List.of())));
            FakeAdapter ann = new FakeAdapter(InboxSourceType.ANNOUNCEMENT, List.of(
                    itemWithRef(InboxSourceType.ANNOUNCEMENT, 200L, InboxPriority.NORMAL, now,
                            "BLOG_POST:7", InboxState.UNREAD, List.of())));
            InboxAggregationService svc = serviceWith(notif, ann);

            // 生 2 件だが畳み込み後 1 件。size=1 なら 1 件ちょうど＝hasMore=false（畳み後件数で判定）。
            InboxPageResponse res = svc.getInbox(USER_ID, "ALL", null, null, null, 0, 1);

            assertThat(res.items()).hasSize(1);
            assertThat(res.totalEstimated()).isEqualTo(1L);
            assertThat(res.hasMore()).isFalse();
            assertThat(res.items().get(0).groupCount()).isEqualTo(2);
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // Phase 4 / 案C: 自動ラベリング提案の導出（静的ルール・非永続・重複抑制）
    // ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("自動ラベリング提案（案C・Phase 4）")
    class Suggestions {

        @Test
        @DisplayName("MENTION アイテムには REPLY_NEEDED 提案が出る（色・existingLabelId=null）")
        void mentionSuggestsReplyNeeded() {
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.MENTION, 10L, InboxPriority.HIGH, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());
            // ルールは MENTION → REPLY_NEEDED を返すようスタブ（本体ロジックは別途 Rules テストで検証）
            given(suggestionRules.suggest(eq(InboxSourceType.MENTION), any()))
                    .willReturn(List.of(InboxLabelSuggestion.REPLY_NEEDED));
            // ユーザーは同義ラベルを持たない → existingLabelId=null
            given(labelRepository.findByUserIdOrderBySortOrderAsc(USER_ID)).willReturn(List.of());

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement()
                    .extracting(InboxItemDto::suggestedLabels)
                    .satisfies(s -> {
                        @SuppressWarnings("unchecked")
                        List<SuggestedLabelDto> list = (List<SuggestedLabelDto>) s;
                        assertThat(list).singleElement().satisfies(dto -> {
                            assertThat(dto.suggestionKey()).isEqualTo(InboxLabelSuggestion.REPLY_NEEDED);
                            assertThat(dto.color()).isEqualTo(InboxLabelSuggestion.REPLY_NEEDED.defaultColor());
                            assertThat(dto.existingLabelId()).isNull();
                        });
                    });
        }

        @Test
        @DisplayName("提案対象外の sourceType/priority は suggestedLabels が空")
        void noSuggestionWhenRuleEmpty() {
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.NOTIFICATION, 10L, InboxPriority.NORMAL, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());
            // 既定スタブ（setUp）が空リストを返す → 提案なし

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement()
                    .extracting(InboxItemDto::suggestedLabels)
                    .satisfies(s -> assertThat((List<?>) s).isEmpty());
        }

        @Test
        @DisplayName("重複抑制: 同義ラベルが既に当該アイテムに付与済みなら提案しない（existingLabelId 突合）")
        void suppressedWhenAlreadyAssigned() {
            UUID existingLabelId = UUID.randomUUID();
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.MENTION, 10L, InboxPriority.HIGH, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());
            given(suggestionRules.suggest(eq(InboxSourceType.MENTION), any()))
                    .willReturn(List.of(InboxLabelSuggestion.REPLY_NEEDED));

            // ユーザーは「要返信」(REPLY_NEEDED 既定名) ラベルを手作成済み
            NotificationLabelEntity owned = new NotificationLabelEntity();
            owned.setId(existingLabelId);
            owned.setUserId(USER_ID);
            owned.setName(InboxLabelSuggestion.REPLY_NEEDED.defaultName());
            owned.setSortOrder(0);
            given(labelRepository.findByUserIdOrderBySortOrderAsc(USER_ID)).willReturn(List.of(owned));

            // そのラベルが既に MENTION:10 に付与済み（labelLink → label 解決で labels に乗る）
            var link = new com.mannschaft.app.inbox.entity.InboxLabelLinkEntity();
            link.setLabelId(existingLabelId);
            link.setUserId(USER_ID);
            link.setSourceType(InboxSourceType.MENTION);
            link.setSourceId(10L);
            given(labelLinkRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any()))
                    .willReturn(List.of(link));
            given(labelRepository.findByIdIn(any())).willReturn(List.of(owned));

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            // 既付与のため提案は外れる（空）
            assertThat(res.items()).singleElement()
                    .extracting(InboxItemDto::suggestedLabels)
                    .satisfies(s -> assertThat((List<?>) s).isEmpty());
        }

        @Test
        @DisplayName("名寄せ: 同義ラベルを持つが未付与なら existingLabelId を埋めて提案する")
        void populatesExistingLabelIdWhenOwnedButNotAssigned() {
            UUID existingLabelId = UUID.randomUUID();
            stubSource(notificationAdapter, List.of(
                    item(InboxSourceType.MENTION, 10L, InboxPriority.HIGH, LocalDateTime.now())));
            stubSource(todoDueAdapter, List.of());
            given(itemStateRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any())).willReturn(List.of());
            given(suggestionRules.suggest(eq(InboxSourceType.MENTION), any()))
                    .willReturn(List.of(InboxLabelSuggestion.REPLY_NEEDED));

            NotificationLabelEntity owned = new NotificationLabelEntity();
            owned.setId(existingLabelId);
            owned.setUserId(USER_ID);
            owned.setName(InboxLabelSuggestion.REPLY_NEEDED.defaultName());
            owned.setSortOrder(0);
            given(labelRepository.findByUserIdOrderBySortOrderAsc(USER_ID)).willReturn(List.of(owned));
            // 付与はされていない（labelLink なし）
            given(labelLinkRepository.findByUserIdAndSourceTypeAndSourceIdIn(any(), any(), any()))
                    .willReturn(List.of());

            InboxPageResponse res = service.getInbox(USER_ID, "ALL", null, null, null, 0, 20);

            assertThat(res.items()).singleElement()
                    .extracting(InboxItemDto::suggestedLabels)
                    .satisfies(s -> {
                        @SuppressWarnings("unchecked")
                        List<SuggestedLabelDto> list = (List<SuggestedLabelDto>) s;
                        assertThat(list).singleElement()
                                .satisfies(dto -> assertThat(dto.existingLabelId()).isEqualTo(existingLabelId));
                    });
        }
    }
}
