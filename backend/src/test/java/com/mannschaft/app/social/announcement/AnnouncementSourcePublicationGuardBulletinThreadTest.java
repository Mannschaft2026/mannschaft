package com.mannschaft.app.social.announcement;

import com.mannschaft.app.bulletin.service.BulletinThreadSurveySourceService;
import com.mannschaft.app.bulletin.service.BulletinThreadSurveySourceService.LiveThreads;
import com.mannschaft.app.circulation.service.CirculationPublicationStatusService;
import com.mannschaft.app.cms.service.BlogPostPublicationStatusService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.survey.service.SurveyPublicationStatusService;
import com.mannschaft.app.timeline.service.TimelinePostPublicationStatusService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * ALIC-1: アンケートの専用スレッド（BULLETIN_THREAD）は、親アンケートが SURVEY と同じ基準で公開済みのときだけ
 * 公開済みとする（{@link AnnouncementSourcePublicationGuard} の単体・一括判定）。
 *
 * <p>スレッドと親アンケートの対応は掲示板側 {@link BulletinThreadSurveySourceService}、公開状態の定義はアンケート側
 * {@link SurveyPublicationStatusService} が持つ。本テストは Guard が両者に委ねること、一括判定で親アンケートを
 * SURVEY 種別と合わせて 1 回だけ照会すること、アンケートと無関係のスレッドの挙動が変わらないことを固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AnnouncementSourcePublicationGuard: BULLETIN_THREAD（アンケートの専用スレッド。ALIC-1）")
class AnnouncementSourcePublicationGuardBulletinThreadTest {

    private static final Long THREAD = 900L;
    private static final Long SURVEY = 77L;

    @Mock private BlogPostPublicationStatusService blogStatus;
    @Mock private TimelinePostPublicationStatusService timelineStatus;
    @Mock private SurveyPublicationStatusService surveyStatus;
    @Mock private CirculationPublicationStatusService circulationStatus;
    @Mock private BulletinThreadSurveySourceService bulletinThreadSurveySource;
    @InjectMocks private AnnouncementSourcePublicationGuard guard;

    record Row(AnnouncementSourceType type, Long sourceId) { }

    @Test
    @DisplayName("入口: 親アンケートが公開済みでない（下書き等）専用スレッドは不在と同じ ANNOUNCE_006")
    void draftSurveyThread_rejected() {
        given(bulletinThreadSurveySource.findLiveThreads(List.of(THREAD)))
                .willReturn(new LiveThreads(Set.of(), Map.of(THREAD, SURVEY)));
        given(surveyStatus.isPublished(SURVEY)).willReturn(false);
        assertThatThrownBy(() -> guard.assertPublished(AnnouncementSourceType.BULLETIN_THREAD, THREAD))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo("ANNOUNCE_006"));
    }

    @Test
    @DisplayName("入口: 親アンケートが公開済みなら通る")
    void publishedSurveyThread_ok() {
        given(bulletinThreadSurveySource.findLiveThreads(List.of(THREAD)))
                .willReturn(new LiveThreads(Set.of(), Map.of(THREAD, SURVEY)));
        given(surveyStatus.isPublished(SURVEY)).willReturn(true);
        assertThatCode(() -> guard.assertPublished(AnnouncementSourceType.BULLETIN_THREAD, THREAD))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("回帰: アンケートと無関係の生きているスレッドはアンケート側を照会せず公開済み扱い")
    void plainThread_untouched() {
        given(bulletinThreadSurveySource.findLiveThreads(List.of(THREAD)))
                .willReturn(new LiveThreads(Set.of(THREAD), Map.of()));
        assertThat(guard.isPublished(AnnouncementSourceType.BULLETIN_THREAD, THREAD)).isTrue();
        verify(surveyStatus, never()).isPublished(any());
    }

    /** AC-1138-10 の表（実 DB 版は {@code AnnouncementBulletinThreadDeletedSourceIT#GuardTable}）。 */
    enum ThreadRow {
        LIVE_PLAIN(AnnouncementSourceType.BULLETIN_THREAD, 1L, true),
        LIVE_SURVEY_PUBLISHED_PARENT(AnnouncementSourceType.BULLETIN_THREAD, 2L, true),
        LIVE_SURVEY_DRAFT_PARENT(AnnouncementSourceType.BULLETIN_THREAD, 3L, false),
        DELETED_PLAIN(AnnouncementSourceType.BULLETIN_THREAD, 4L, false),
        DELETED_SURVEY_PUBLISHED_PARENT(AnnouncementSourceType.BULLETIN_THREAD, 5L, false),
        DELETED_SURVEY_DRAFT_PARENT(AnnouncementSourceType.BULLETIN_THREAD, 6L, false),
        ORPHAN(AnnouncementSourceType.BULLETIN_THREAD, 7L, false),
        NULL_THREAD_ID(AnnouncementSourceType.BULLETIN_THREAD, null, false),
        NULL_TYPE(null, 1L, false);

        private final AnnouncementSourceType type;
        private final Long sourceId;
        private final boolean published;

        ThreadRow(AnnouncementSourceType type, Long sourceId, boolean published) {
            this.type = type;
            this.sourceId = sourceId;
            this.published = published;
        }
    }

    /** 掲示板側の答え: 生きているのは 1（通常）・2・3（専用。親は 20・30）だけ。親 20 だけが公開済み。 */
    private void stubTable() {
        lenient().when(bulletinThreadSurveySource.findLiveThreads(any())).thenAnswer(inv -> {
            java.util.Collection<Long> ids = inv.getArgument(0);
            assertThat(ids).as("スレッド ID の null は照会に渡さない").doesNotContainNull();
            Map<Long, Long> parents = new java.util.HashMap<>(Map.of(2L, 20L, 3L, 30L));
            parents.keySet().retainAll(ids);
            return new LiveThreads(ids.contains(1L) ? Set.of(1L) : Set.of(), parents);
        });
        lenient().when(surveyStatus.isPublished(20L)).thenReturn(true);
        lenient().when(surveyStatus.findPublishedIds(any())).thenReturn(Set.of(20L));
    }

    @ParameterizedTest
    @EnumSource(ThreadRow.class)
    @DisplayName("AC-1138-10 単件と一括が同じ行で同じ結果")
    void table_singleAndBatch(ThreadRow row) {
        stubTable();
        assertThat(guard.isPublished(row.type, row.sourceId)).isEqualTo(row.published);
        assertThat(guard.retainPublished(List.of(row), r -> r.type, r -> r.sourceId))
                .hasSize(row.published ? 1 : 0);
    }

    @Test
    @DisplayName("AC-1138-10・11 一括は全行を順序どおり判定し、掲示板側への照会は 1 回")
    void table_batchOnce() {
        stubTable();
        assertThat(guard.retainPublished(List.of(ThreadRow.values()), r -> r.type, r -> r.sourceId))
                .containsExactly(ThreadRow.LIVE_PLAIN, ThreadRow.LIVE_SURVEY_PUBLISHED_PARENT);
        verify(bulletinThreadSurveySource, times(1)).findLiveThreads(any());
    }

    @Test
    @DisplayName("出口: 一括判定は親アンケートを SURVEY 種別と合わせて 1 回で照会し、下書きの親を持つスレッドの行だけ落とす")
    void retainPublished_dropsDraftSurveyThreads() {
        Row survey = new Row(AnnouncementSourceType.SURVEY, 1L);
        Row draftThread = new Row(AnnouncementSourceType.BULLETIN_THREAD, 10L);
        Row publishedThread = new Row(AnnouncementSourceType.BULLETIN_THREAD, 11L);
        Row plainThread = new Row(AnnouncementSourceType.BULLETIN_THREAD, 12L);
        given(bulletinThreadSurveySource.findLiveThreads(List.of(10L, 11L, 12L)))
                .willReturn(new LiveThreads(Set.of(12L), Map.of(10L, 20L, 11L, 21L)));
        given(surveyStatus.findPublishedIds(any())).willAnswer(inv -> {
            java.util.Collection<Long> ids = inv.getArgument(0);
            assertThat(ids).containsExactlyInAnyOrder(1L, 20L, 21L);
            return Set.of(1L, 21L);
        });

        assertThat(guard.retainPublished(List.of(survey, draftThread, publishedThread, plainThread),
                Row::type, Row::sourceId)).containsExactly(survey, publishedThread, plainThread);
        verify(surveyStatus).findPublishedIds(any());
    }
}
