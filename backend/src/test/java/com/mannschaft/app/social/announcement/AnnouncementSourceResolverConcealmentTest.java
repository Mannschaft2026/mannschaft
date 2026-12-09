package com.mannschaft.app.social.announcement;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.circulation.CirculationStatus;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.cms.PostPriority;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.committee.entity.CommitteeDistributionLogEntity;
import com.mannschaft.app.committee.repository.CommitteeDistributionLogRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.repository.SurveyRepository;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.BDDMockito.given;

/**
 * CMP-261202-1137（案B）試練: {@link AnnouncementSourceResolver} は元コンテンツの拒否理由（他スコープ・個人ブログ・
 * ソーシャルプロフィール・種別とスコープの不整合）を区別せず、すべて不在と同じ {@code ANNOUNCE_006} にする。
 *
 * <p>旧仕様の {@code ANNOUNCE_005}（スコープ不一致 400）・{@code ANNOUNCE_007}（個人ブログ 400）は、
 * sourceId の実在と所属を外部へ教える存在オラクルだった。enum からの削除は実装段で行うため、ここでは
 * 「投げられたコードとメッセージが ANNOUNCE_006 と同一」であることで固定する。</p>
 *
 * <p>作成資格（著者本人 or スコープ ADMIN 以上）の判定は {@link AnnouncementCreationService} 側の責務であり、
 * スコープが一致する元については Resolver は著者 ID を返すだけ（ここで権限による拒否はしない）。
 * DB 障害等の非業務例外は不在へ握りつぶさずそのまま伝播させる（AC-8）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261202-1137 AnnouncementSourceResolver: 拒否理由を区別せず不在と同一（ANNOUNCE_006）")
class AnnouncementSourceResolverConcealmentTest {

    private static final Long TEAM_ID = 10L;
    private static final Long OTHER_TEAM_ID = 11L;
    private static final Long ORG_ID = 20L;
    private static final Long OTHER_ORG_ID = 21L;
    private static final Long COMMITTEE_ID = 30L;
    private static final Long OTHER_COMMITTEE_ID = 31L;
    private static final Long AUTHOR_ID = 100L;
    private static final Long SOURCE_ID = 500L;

    @Mock private BlogPostRepository blogPostRepository;
    @Mock private BulletinThreadRepository bulletinThreadRepository;
    @Mock private TimelinePostRepository timelinePostRepository;
    @Mock private CirculationDocumentRepository circulationDocumentRepository;
    @Mock private SurveyRepository surveyRepository;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private CommitteeDistributionLogRepository committeeDistributionLogRepository;
    /** 範囲外の閉鎖判定。モックの既定は false（開放）で、閉鎖時の拒否は AnnouncementCommitteeClosureTest が固める。 */
    @Mock private ExtendedScopeGate extendedScopeGate;

    @InjectMocks
    private AnnouncementSourceResolver resolver;

    /** 拒否が不在と同一（ANNOUNCE_006・同じメッセージ）であることを確かめる。 */
    private void assertSameAsMissing(String label, AnnouncementScopeType scopeType, Long scopeId,
                                     AnnouncementSourceType sourceType, Long requestUserId) {
        BusinessException e = catchThrowableOfType(
                () -> resolver.resolveSourceInfo(scopeType, scopeId, sourceType, SOURCE_ID, requestUserId),
                BusinessException.class);
        assertThat(e).as(label + ": BusinessException で拒否されること").isNotNull();
        assertThat(e.getErrorCode().getCode()).as(label + ": error.code は不在と同一（ANNOUNCE_005/007 を出さない）")
                .isEqualTo(AnnouncementErrorCode.ANNOUNCE_006.getCode());
        assertThat(e.getMessage()).as(label + ": message は不在と同一（拒否理由を出さない）")
                .isEqualTo(AnnouncementErrorCode.ANNOUNCE_006.getMessage());
    }

    private static BlogPostEntity blog(Long teamId, Long orgId, Long userId, Long socialProfileId) {
        BlogPostEntity post = BlogPostEntity.builder().teamId(teamId).organizationId(orgId).userId(userId)
                .socialProfileId(socialProfileId).authorId(AUTHOR_ID).title("秘匿タイトル").slug("s").body("本文")
                .priority(PostPriority.NORMAL).visibility(Visibility.MEMBERS_ONLY).build();
        return post;
    }

    // ═════════════════════════════════════════════════════════════════════
    // BLOG_POST
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("BLOG_POST")
    class BlogPost {

        @Test
        @DisplayName("他チームの記事を TEAM path で送ると、著者本人でも不在と同一（旧 ANNOUNCE_005）")
        void otherTeam() {
            given(blogPostRepository.findById(SOURCE_ID)).willReturn(Optional.of(blog(OTHER_TEAM_ID, null, null, null)));
            assertSameAsMissing("他チーム", AnnouncementScopeType.TEAM, TEAM_ID, AnnouncementSourceType.BLOG_POST,
                    AUTHOR_ID);
        }

        @Test
        @DisplayName("他組織の記事を ORGANIZATION path で送ると、著者本人でも不在と同一（旧 ANNOUNCE_005）")
        void otherOrganization() {
            given(blogPostRepository.findById(SOURCE_ID)).willReturn(Optional.of(blog(null, OTHER_ORG_ID, null, null)));
            assertSameAsMissing("他組織", AnnouncementScopeType.ORGANIZATION, ORG_ID, AnnouncementSourceType.BLOG_POST,
                    AUTHOR_ID);
        }

        @Test
        @DisplayName("組織の記事を同じ数値 ID のチーム path で送っても不在と同一（スコープ種別の取り違え。旧 ANNOUNCE_005）")
        void scopeKindMismatch() {
            given(blogPostRepository.findById(SOURCE_ID)).willReturn(Optional.of(blog(null, TEAM_ID, null, null)));
            assertSameAsMissing("種別取り違え", AnnouncementScopeType.TEAM, TEAM_ID, AnnouncementSourceType.BLOG_POST,
                    AUTHOR_ID);
        }

        @ParameterizedTest(name = "個人ブログ × {0} path → 不在と同一")
        @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
        @DisplayName("個人ブログの記事は著者本人が送っても不在と同一（旧 ANNOUNCE_007）")
        void personalBlog(AnnouncementScopeType scope) {
            given(blogPostRepository.findById(SOURCE_ID)).willReturn(Optional.of(blog(null, null, AUTHOR_ID, null)));
            assertSameAsMissing("個人ブログ " + scope, scope, scope == AnnouncementScopeType.TEAM ? TEAM_ID : ORG_ID,
                    AnnouncementSourceType.BLOG_POST, AUTHOR_ID);
        }

        @ParameterizedTest(name = "ソーシャルプロフィール記事 × {0} path → 不在と同一")
        @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
        @DisplayName("ソーシャルプロフィール記事は著者本人が送っても不在と同一（旧 ANNOUNCE_007）")
        void socialProfile(AnnouncementScopeType scope) {
            given(blogPostRepository.findById(SOURCE_ID)).willReturn(Optional.of(blog(null, null, null, 77L)));
            assertSameAsMissing("ソーシャルプロフィール " + scope, scope,
                    scope == AnnouncementScopeType.TEAM ? TEAM_ID : ORG_ID, AnnouncementSourceType.BLOG_POST, AUTHOR_ID);
        }

        @Test
        @DisplayName("チームに属する記事でも COMMITTEE path なら不在と同一（旧 ANNOUNCE_005）")
        void committeeScope() {
            given(blogPostRepository.findById(SOURCE_ID)).willReturn(Optional.of(blog(COMMITTEE_ID, null, null, null)));
            assertSameAsMissing("COMMITTEE", AnnouncementScopeType.COMMITTEE, COMMITTEE_ID,
                    AnnouncementSourceType.BLOG_POST, AUTHOR_ID);
        }

        @Test
        @DisplayName("対照: 同スコープの記事は権限に関わらず著者 ID を返す（作成資格の判定は CreationService の責務）")
        void sameScopeReturnsAuthor() {
            given(blogPostRepository.findById(SOURCE_ID)).willReturn(Optional.of(blog(TEAM_ID, null, null, null)));
            AnnouncementSourceResolver.SourceInfo info = resolver.resolveSourceInfo(AnnouncementScopeType.TEAM, TEAM_ID,
                    AnnouncementSourceType.BLOG_POST, SOURCE_ID, 999L);
            assertThat(info.authorId()).isEqualTo(AUTHOR_ID);
            assertThat(info.titleCache()).isEqualTo("秘匿タイトル");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // その他の sourceType
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("BLOG_POST 以外の sourceType")
    class OtherSourceTypes {

        @Test
        @DisplayName("BULLETIN_THREAD: 他チームのスレッドは不在と同一（旧 ANNOUNCE_005）")
        void bulletinOtherTeam() {
            BulletinThreadEntity thread = BulletinThreadEntity.builder().scopeType(ScopeType.TEAM)
                    .scopeId(OTHER_TEAM_ID).authorId(AUTHOR_ID).title("秘匿スレッド").body("本文").build();
            given(bulletinThreadRepository.findById(SOURCE_ID)).willReturn(Optional.of(thread));
            assertSameAsMissing("BULLETIN 他チーム", AnnouncementScopeType.TEAM, TEAM_ID,
                    AnnouncementSourceType.BULLETIN_THREAD, AUTHOR_ID);
        }

        @Test
        @DisplayName("BULLETIN_THREAD: 組織のスレッドを同じ数値 ID のチーム path で送っても不在と同一（旧 ANNOUNCE_005）")
        void bulletinScopeKindMismatch() {
            BulletinThreadEntity thread = BulletinThreadEntity.builder().scopeType(ScopeType.ORGANIZATION)
                    .scopeId(TEAM_ID).authorId(AUTHOR_ID).title("秘匿スレッド").body("本文").build();
            given(bulletinThreadRepository.findById(SOURCE_ID)).willReturn(Optional.of(thread));
            assertSameAsMissing("BULLETIN 種別取り違え", AnnouncementScopeType.TEAM, TEAM_ID,
                    AnnouncementSourceType.BULLETIN_THREAD, AUTHOR_ID);
        }

        @Test
        @DisplayName("TIMELINE_POST: 他組織の投稿は不在と同一（旧 ANNOUNCE_005）")
        void timelineOtherOrganization() {
            TimelinePostEntity post = TimelinePostEntity.builder().scopeType(PostScopeType.ORGANIZATION)
                    .scopeId(OTHER_ORG_ID).userId(AUTHOR_ID).content("秘匿本文").build();
            given(timelinePostRepository.findById(SOURCE_ID)).willReturn(Optional.of(post));
            assertSameAsMissing("TIMELINE 他組織", AnnouncementScopeType.ORGANIZATION, ORG_ID,
                    AnnouncementSourceType.TIMELINE_POST, AUTHOR_ID);
        }

        @Test
        @DisplayName("TIMELINE_POST: 個人タイムラインの投稿は著者本人が送っても不在と同一（旧 ANNOUNCE_005）")
        void timelinePersonal() {
            TimelinePostEntity post = TimelinePostEntity.builder().scopeType(PostScopeType.PERSONAL)
                    .scopeId(TEAM_ID).userId(AUTHOR_ID).content("秘匿本文").build();
            given(timelinePostRepository.findById(SOURCE_ID)).willReturn(Optional.of(post));
            assertSameAsMissing("TIMELINE 個人", AnnouncementScopeType.TEAM, TEAM_ID,
                    AnnouncementSourceType.TIMELINE_POST, AUTHOR_ID);
        }

        @Test
        @DisplayName("CIRCULATION_DOCUMENT: 他チームの公開済み回覧は不在と同一（旧 ANNOUNCE_005）")
        void circulationOtherTeam() {
            CirculationDocumentEntity doc = CirculationDocumentEntity.builder().scopeType("TEAM").scopeId(OTHER_TEAM_ID)
                    .createdBy(AUTHOR_ID).title("秘匿回覧").body("本文").status(CirculationStatus.ACTIVE).build();
            given(circulationDocumentRepository.findById(SOURCE_ID)).willReturn(Optional.of(doc));
            assertSameAsMissing("CIRCULATION 他チーム", AnnouncementScopeType.TEAM, TEAM_ID,
                    AnnouncementSourceType.CIRCULATION_DOCUMENT, AUTHOR_ID);
        }

        @Test
        @DisplayName("SURVEY: 他組織の公開済みアンケートは不在と同一（旧 ANNOUNCE_005）")
        void surveyOtherOrganization() {
            SurveyEntity survey = SurveyEntity.builder().scopeType("ORGANIZATION").scopeId(OTHER_ORG_ID)
                    .createdBy(AUTHOR_ID).title("秘匿アンケート").status(SurveyStatus.PUBLISHED).build();
            given(surveyRepository.findById(SOURCE_ID)).willReturn(Optional.of(survey));
            assertSameAsMissing("SURVEY 他組織", AnnouncementScopeType.ORGANIZATION, ORG_ID,
                    AnnouncementSourceType.SURVEY, AUTHOR_ID);
        }

        @ParameterizedTest(name = "{0} を TEAM path で送る → 不在と同一")
        @EnumSource(value = AnnouncementSourceType.class, names = {"COMMITTEE_DECISION", "COMMITTEE_MINUTES"})
        @DisplayName("COMMITTEE_*: 実在する委員会配信ログを TEAM / ORGANIZATION path で送っても不在と同一（旧 ANNOUNCE_005）")
        void committeeOnTeamAndOrgPath(AnnouncementSourceType type) {
            given(committeeDistributionLogRepository.findById(SOURCE_ID)).willReturn(Optional.of(committeeLog()));
            assertSameAsMissing(type + " TEAM", AnnouncementScopeType.TEAM, TEAM_ID, type, AUTHOR_ID);
            assertSameAsMissing(type + " ORGANIZATION", AnnouncementScopeType.ORGANIZATION, ORG_ID, type, AUTHOR_ID);
        }

        @Test
        @DisplayName("COMMITTEE_DECISION: 他委員会の配信ログを COMMITTEE path で送っても不在と同一（旧 ANNOUNCE_005）")
        void committeeOtherCommittee() {
            given(committeeDistributionLogRepository.findById(SOURCE_ID)).willReturn(Optional.of(committeeLog()));
            assertSameAsMissing("他委員会", AnnouncementScopeType.COMMITTEE, OTHER_COMMITTEE_ID,
                    AnnouncementSourceType.COMMITTEE_DECISION, AUTHOR_ID);
        }

        @ParameterizedTest(name = "{0} → 不在と同一")
        @EnumSource(value = AnnouncementSourceType.class, names = {"TODO", "SCHEDULE", "ADVERTISER_CAMPAIGN"})
        @DisplayName("TODO / SCHEDULE / ADVERTISER_CAMPAIGN はこの経路では常に不在と同一（従来どおり）")
        void wizardOnlyTypes(AnnouncementSourceType type) {
            assertSameAsMissing(type + " TEAM", AnnouncementScopeType.TEAM, TEAM_ID, type, AUTHOR_ID);
            assertSameAsMissing(type + " ORGANIZATION", AnnouncementScopeType.ORGANIZATION, ORG_ID, type, AUTHOR_ID);
        }

        private CommitteeDistributionLogEntity committeeLog() {
            return CommitteeDistributionLogEntity.builder().committeeId(COMMITTEE_ID).contentType("DECISION")
                    .customTitle("秘匿決定").createdBy(AUTHOR_ID).build();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8: 非業務例外は握りつぶさない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-8: 元の取得で DB 障害が起きたら不在（ANNOUNCE_006）へ変換せずそのまま伝播する")
    void dataAccessFailureIsPropagated() {
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("db down");
        given(blogPostRepository.findById(SOURCE_ID)).willThrow(failure);

        Throwable thrown = catchThrowable(() -> resolver.resolveSourceInfo(AnnouncementScopeType.TEAM, TEAM_ID,
                AnnouncementSourceType.BLOG_POST, SOURCE_ID, AUTHOR_ID));

        assertThat(thrown).as("DB 障害は不在へ握りつぶさない").isSameAs(failure);
    }
}
