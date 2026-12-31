package com.mannschaft.app.social.announcement;

import com.mannschaft.app.bulletin.service.BulletinThreadSurveySourceService;
import com.mannschaft.app.circulation.service.CirculationPublicationStatusService;
import com.mannschaft.app.cms.service.BlogPostPublicationStatusService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.survey.service.SurveyPublicationStatusService;
import com.mannschaft.app.timeline.service.TimelinePostPublicationStatusService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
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
import static org.mockito.Mockito.never;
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
        given(bulletinThreadSurveySource.findParentSurveyId(THREAD)).willReturn(java.util.Optional.of(SURVEY));
        given(surveyStatus.isPublished(SURVEY)).willReturn(false);
        assertThatThrownBy(() -> guard.assertPublished(AnnouncementSourceType.BULLETIN_THREAD, THREAD))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo("ANNOUNCE_006"));
    }

    @Test
    @DisplayName("入口: 親アンケートが公開済みなら通る")
    void publishedSurveyThread_ok() {
        given(bulletinThreadSurveySource.findParentSurveyId(THREAD)).willReturn(java.util.Optional.of(SURVEY));
        given(surveyStatus.isPublished(SURVEY)).willReturn(true);
        assertThatCode(() -> guard.assertPublished(AnnouncementSourceType.BULLETIN_THREAD, THREAD))
                .doesNotThrowAnyException();
    }

    // CMP-261231-1138（S3）の直す対象: 実在を見せるモックなしで「公開済み」と固定している（retainPublished_dropsDraftSurveyThreads の
    // plainThread 行も同じ）。S3-C では生存スレッドのモックを足す形に直す。
    @Test
    @DisplayName("回帰: アンケートと無関係のスレッドはアンケート側を照会せず公開済み扱い（従来どおり）")
    void plainThread_untouched() {
        given(bulletinThreadSurveySource.findParentSurveyId(THREAD)).willReturn(java.util.Optional.empty());
        assertThat(guard.isPublished(AnnouncementSourceType.BULLETIN_THREAD, THREAD)).isTrue();
        verify(surveyStatus, never()).isPublished(any());
    }

    @Test
    @DisplayName("出口: 一括判定は親アンケートを SURVEY 種別と合わせて 1 回で照会し、下書きの親を持つスレッドの行だけ落とす")
    void retainPublished_dropsDraftSurveyThreads() {
        Row survey = new Row(AnnouncementSourceType.SURVEY, 1L);
        Row draftThread = new Row(AnnouncementSourceType.BULLETIN_THREAD, 10L);
        Row publishedThread = new Row(AnnouncementSourceType.BULLETIN_THREAD, 11L);
        Row plainThread = new Row(AnnouncementSourceType.BULLETIN_THREAD, 12L);
        given(bulletinThreadSurveySource.findParentSurveyIds(List.of(10L, 11L, 12L)))
                .willReturn(Map.of(10L, 20L, 11L, 21L));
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
