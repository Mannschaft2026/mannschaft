package com.mannschaft.app.social.announcement;

import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.committee.repository.CommitteeDistributionLogRepository;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.membership.service.RecentMembershipScopeQueryService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.survey.repository.SurveyRepository;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-1）: 告知の委員会（committee）依存の切り離し。
 *
 * <p>委員会は範囲外（マスター裁可 2026-12-06）。範囲外が閉じている間（{@link ExtendedScopeGate#isClosed()}）は、
 * 告知側が委員会のリポジトリへ触れる前に 403 {@code FEATURE_GATE_001} で止める。
 * 開いているときは従来どおり委員会側を呼ぶ（回帰）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("陣 A3-1: 告知の committee 切り離し（単体）")
class AnnouncementCommitteeClosureTest {

    private static final Long COMMITTEE_ID = 77L;
    private static final Long USER_ID = 5L;
    private static final Long LOG_ID = 900L;
    private static final Long ANNOUNCEMENT_ID = 999L;

    @Mock private ExtendedScopeGate extendedScopeGate;

    // ── AnnouncementSourceResolver ──
    @Mock private BlogPostRepository blogPostRepository;
    @Mock private BulletinThreadRepository bulletinThreadRepository;
    @Mock private TimelinePostRepository timelinePostRepository;
    @Mock private CirculationDocumentRepository circulationDocumentRepository;
    @Mock private SurveyRepository surveyRepository;
    @Mock private CommitteeDistributionLogRepository committeeDistributionLogRepository;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @InjectMocks private AnnouncementSourceResolver sourceResolver;

    // ── AnnouncementFeedService ──
    @Mock private AnnouncementFeedRepository feedRepository;
    @Mock private AnnouncementFeedQueryRepository feedQueryRepository;
    @Mock private AnnouncementReadService readService;
    @Mock private AnnouncementCreationService creationService;
    @Mock private AccessControlService accessControlService;
    @Mock private PaymentGateService paymentGateService;
    @Mock private CommitteeMemberRepository committeeMemberRepository;
    @Mock private RecentMembershipScopeQueryService recentMembershipScopeQueryService;
    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;
    @InjectMocks private AnnouncementFeedService feedService;

    private static void assertGateClosed(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001));
    }

    private static void assertBusinessErrorButNotGate(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isNotEqualTo(FeatureGateErrorCode.FEATURE_GATE_001));
    }

    private static AnnouncementFeedEntity committeeFeed() {
        return AnnouncementFeedEntity.builder()
                .scopeType(AnnouncementScopeType.COMMITTEE).scopeId(COMMITTEE_ID)
                .sourceType(AnnouncementSourceType.COMMITTEE_DECISION).sourceId(LOG_ID)
                .authorId(USER_ID + 1).titleCache("t").build();
    }

    @Nested
    @DisplayName("閉鎖中")
    class WhileClosed {

        @BeforeEach
        void close() {
            given(extendedScopeGate.isClosed()).willReturn(true);
            given(extendedScopeGate.isOpen()).willReturn(false);
        }

        @ParameterizedTest(name = "出典 {0} は 403 FEATURE_GATE_001・委員会の配信ログを引かない")
        @EnumSource(value = AnnouncementSourceType.class, names = {"COMMITTEE_DECISION", "COMMITTEE_MINUTES"})
        void 委員会の出典は拒否し配信ログへ触れない(AnnouncementSourceType type) {
            assertGateClosed(() -> sourceResolver.resolveSourceInfo(
                    AnnouncementScopeType.COMMITTEE, COMMITTEE_ID, type, LOG_ID, USER_ID));
            verifyNoInteractions(committeeDistributionLogRepository);
        }

        @ParameterizedTest(name = "TEAM スコープでも出典 {0} は 403・委員会の配信ログを引かない（出典側の条件）")
        @EnumSource(value = AnnouncementSourceType.class, names = {"COMMITTEE_DECISION", "COMMITTEE_MINUTES"})
        void チームスコープでも委員会の出典は拒否し配信ログへ触れない(AnnouncementSourceType type) {
            assertGateClosed(() -> sourceResolver.resolveSourceInfo(
                    AnnouncementScopeType.TEAM, 10L, type, LOG_ID, USER_ID));
            verifyNoInteractions(committeeDistributionLogRepository);
        }

        @Test
        @DisplayName("閉鎖中でも TEAM スコープの告知の削除は従来どおり（委員会ゲートに巻き込まれない）")
        void チーム告知の削除は巻き込まれない() {
            AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder()
                    .scopeType(AnnouncementScopeType.TEAM).scopeId(10L)
                    .sourceType(AnnouncementSourceType.BLOG_POST).sourceId(1L)
                    .authorId(USER_ID + 1).titleCache("t").build();
            given(feedRepository.findById(ANNOUNCEMENT_ID)).willReturn(Optional.of(feed));
            given(accessControlService.isAdminOrAbove(USER_ID, 10L, "TEAM")).willReturn(true);
            feedService.deleteAnnouncement(ANNOUNCEMENT_ID, USER_ID);
            verify(feedRepository).delete(feed);
            verifyNoInteractions(committeeMemberRepository);
        }

        @Test
        @DisplayName("閉鎖中でも TEAM スコープの告知のピン留めは従来どおり")
        void チーム告知のピン留めは巻き込まれない() {
            AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder()
                    .scopeType(AnnouncementScopeType.TEAM).scopeId(10L)
                    .sourceType(AnnouncementSourceType.BLOG_POST).sourceId(1L)
                    .authorId(USER_ID + 1).titleCache("t").build();
            given(feedRepository.findById(ANNOUNCEMENT_ID)).willReturn(Optional.of(feed));
            given(accessControlService.isAdminOrAbove(USER_ID, 10L, "TEAM")).willReturn(true);
            given(feedRepository.countByScopeTypeAndScopeIdAndIsPinnedTrueAndSourceDeletedAtIsNull(
                    AnnouncementScopeType.TEAM, 10L)).willReturn(0L);
            given(feedRepository.save(feed)).willReturn(feed);
            feedService.togglePin(ANNOUNCEMENT_ID, USER_ID);
            verify(feedRepository).save(feed);
            verifyNoInteractions(committeeMemberRepository);
        }

        @Test
        @DisplayName("COMMITTEE スコープは出典が何でも拒否する")
        void 委員会スコープは出典を問わず拒否() {
            assertGateClosed(() -> sourceResolver.resolveSourceInfo(
                    AnnouncementScopeType.COMMITTEE, COMMITTEE_ID, AnnouncementSourceType.BLOG_POST, 1L, USER_ID));
            verifyNoInteractions(blogPostRepository, committeeDistributionLogRepository);
        }

        @Test
        @DisplayName("フィード取得: COMMITTEE スコープは 403・フィードクエリも委員会メンバー照会も呼ばない")
        void 委員会スコープのフィードは拒否() {
            assertGateClosed(() -> feedService.getAnnouncementFeed(
                    AnnouncementScopeType.COMMITTEE, COMMITTEE_ID, USER_ID, "MEMBER", null, 10));
            verify(feedQueryRepository, never()).findByScope(any(), anyLong(), any(), any(), anyInt());
            verifyNoInteractions(committeeMemberRepository);
        }

        @Test
        @DisplayName("削除: 委員会スコープの告知は 403・委員会メンバー照会を呼ばず削除もしない")
        void 委員会告知の削除は拒否() {
            given(feedRepository.findById(ANNOUNCEMENT_ID)).willReturn(Optional.of(committeeFeed()));
            assertGateClosed(() -> feedService.deleteAnnouncement(ANNOUNCEMENT_ID, USER_ID));
            verifyNoInteractions(committeeMemberRepository);
            verify(feedRepository, never()).delete(any());
        }

        @Test
        @DisplayName("ピン留め: 委員会スコープの告知は 403・委員会メンバー照会を呼ばず保存もしない")
        void 委員会告知のピン留めは拒否() {
            given(feedRepository.findById(ANNOUNCEMENT_ID)).willReturn(Optional.of(committeeFeed()));
            assertGateClosed(() -> feedService.togglePin(ANNOUNCEMENT_ID, USER_ID));
            verifyNoInteractions(committeeMemberRepository);
            verify(feedRepository, never()).save(any());
        }

        @Test
        @DisplayName("個人横断フィード: 委員会側（メンバー・配信ログ）を呼ばない")
        void 個人フィードは委員会を呼ばない() {
            given(recentMembershipScopeQueryService.findRecentTeamAndOrganizationScopes(USER_ID, 20))
                    .willReturn(List.of());
            feedService.getPersonalFeed(USER_ID, 10, true);
            verifyNoInteractions(committeeMemberRepository, committeeDistributionLogRepository);
        }
    }

    @Nested
    @DisplayName("ON（回帰）")
    class WhileOpen {

        @BeforeEach
        void open() {
            given(extendedScopeGate.isClosed()).willReturn(false);
            given(extendedScopeGate.isOpen()).willReturn(true);
        }

        @Test
        @DisplayName("委員会の出典は従来どおり配信ログを引く（無ければ従来の業務エラー。FEATURE_GATE_001 ではない）")
        void 委員会の出典は従来どおり() {
            given(committeeDistributionLogRepository.findById(LOG_ID)).willReturn(Optional.empty());
            assertBusinessErrorButNotGate(() -> sourceResolver.resolveSourceInfo(
                    AnnouncementScopeType.COMMITTEE, COMMITTEE_ID, AnnouncementSourceType.COMMITTEE_DECISION,
                    LOG_ID, USER_ID));
            verify(committeeDistributionLogRepository).findById(LOG_ID);
        }

        @Test
        @DisplayName("委員会スコープの削除は従来どおり委員会メンバーを照会する")
        void 委員会告知の削除は従来どおり() {
            AnnouncementFeedEntity feed = committeeFeed();
            given(feedRepository.findById(ANNOUNCEMENT_ID)).willReturn(Optional.of(feed));
            given(committeeMemberRepository.existsByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, USER_ID))
                    .willReturn(true);
            feedService.deleteAnnouncement(ANNOUNCEMENT_ID, USER_ID);
            verify(committeeMemberRepository).existsByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, USER_ID);
            verify(feedRepository).delete(feed);
        }

        @Test
        @DisplayName("委員会スコープのフィードは従来どおり問い合わせる")
        void 委員会フィードは従来どおり() {
            given(feedQueryRepository.findByScope(any(), anyLong(), any(), any(), anyInt()))
                    .willReturn(List.of());
            feedService.getAnnouncementFeed(
                    AnnouncementScopeType.COMMITTEE, COMMITTEE_ID, USER_ID, "MEMBER", null, 10);
            verify(feedQueryRepository).findByScope(any(), anyLong(), any(), any(), anyInt());
        }
    }

    @Test
    @DisplayName("閉鎖中でも TEAM スコープのブログ出典は委員会ゲートを通らない（範囲内は巻き込まない）")
    void チームスコープは巻き込まない() {
        given(extendedScopeGate.isClosed()).willReturn(true);
        given(blogPostRepository.findById(1L)).willReturn(Optional.empty());
        assertBusinessErrorButNotGate(() -> sourceResolver.resolveSourceInfo(
                AnnouncementScopeType.TEAM, 10L, AnnouncementSourceType.BLOG_POST, 1L, USER_ID));
        verify(blogPostRepository).findById(1L);
    }
}
