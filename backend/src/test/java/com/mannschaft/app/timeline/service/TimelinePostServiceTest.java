package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.timeline.AttachmentType;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.PostedAsType;
import com.mannschaft.app.timeline.TimelineErrorCode;
import com.mannschaft.app.timeline.TimelineMapper;
import com.mannschaft.app.timeline.dto.AttachmentResponse;
import com.mannschaft.app.timeline.dto.CreateAttachmentRequest;
import com.mannschaft.app.timeline.dto.CreatePollRequest;
import com.mannschaft.app.timeline.dto.CreatePostRequest;
import com.mannschaft.app.timeline.dto.PostDetailResponse;
import com.mannschaft.app.timeline.dto.PostResponse;
import com.mannschaft.app.timeline.dto.UpdatePostRequest;
import com.mannschaft.app.timeline.entity.TimelinePostAttachmentEntity;
import com.mannschaft.app.timeline.entity.TimelinePostEditEntity;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostAttachmentRepository;
import com.mannschaft.app.timeline.repository.TimelinePostEditRepository;
import com.mannschaft.app.timeline.repository.TimelinePostReactionRepository;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import com.mannschaft.app.village.entity.enums.VillageSubjectType;
import com.mannschaft.app.village.service.PostingIdentityService;
import com.mannschaft.app.village.service.VillageAccessGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;

/**
 * {@link TimelinePostService} の単体テスト。
 * 投稿CRUD・フィード取得・検索・ピン留めを検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TimelinePostService 単体テスト")
class TimelinePostServiceTest {

    @Mock
    private TimelinePostRepository postRepository;

    @Mock
    private TimelinePostAttachmentRepository attachmentRepository;

    @Mock
    private TimelinePostEditRepository editRepository;

    @Mock
    private TimelinePostReactionRepository reactionRepository;

    @Mock
    private TimelinePollService pollService;

    @Mock
    private TimelineMapper timelineMapper;

    @Mock
    private DomainEventPublisher domainEventPublisher;

    @Mock
    private R2StorageService r2StorageService;

    @Mock
    private StorageQuotaService storageQuotaService;

    @Mock
    private PostingIdentityService postingIdentityService;

    @Mock
    private VillageAccessGate villageAccessGate;
    @Mock
    private com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard extendedScopeTypeGuard;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;
    @Mock
    private com.mannschaft.app.membership.service.MembershipService membershipService;

    @Mock
    private com.mannschaft.app.common.NameResolverService nameResolverService;

    @Mock
    private com.mannschaft.app.team.service.TeamService teamService;

    @Mock
    private com.mannschaft.app.organization.service.OrganizationService organizationService;

    @Mock
    private StorageAccessService storageAccessService;

    @Mock
    private StorageAclService storageAclService;

    @Mock
    private TimelinePostVisibilityAccessGuard postVisibilityGuard;

    @Mock
    private TimelinePostAccessGuard postAccessGuard;

    @Mock
    private TimelineDeliveryScopeResolver deliveryScopeResolver;

    @Mock
    private com.mannschaft.app.timeline.repository.UserMuteRepository muteRepository;

    @Mock
    private TimelineEffortOperationGuard effortOperationGuard;

    @InjectMocks
    private TimelinePostService timelinePostService;

    /**
     * 配下配信の到達範囲は既定で「空」（＝配信で届く上位組織なし）とする。
     *
     * <p>本単体テストの関心は所属スコープの絞り込みと enrich であり、祖先展開そのものは
     * {@code OrganizationHierarchyServiceTest}（単体）と実 DB IT が担当する。ここで
     * 実物を通すと組織階層のスタブが全テストに波及するため、空の Reach で固定する。</p>
     */
    @org.junit.jupiter.api.BeforeEach
    void stubDeliveryScopeResolverAsEmpty() {
        org.mockito.Mockito.lenient().when(deliveryScopeResolver.resolve(
                        org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(new TimelineDeliveryScopeResolver.Reach(List.of(), List.of()));
    }

    /**
     * CMP-261216-0922: TEAM・ORGANIZATION の新規投稿は MEMBER 以上を要する（裁定 D1）。所属の確認だけを主題にする
     * 既存の試験が実効ロール未設定（null＝無資格）で落ちないよう、既定の実効ロールを MEMBER とする。
     * SUPPORTER などを確かめる試験は個別にスタブで上書きする。
     */
    @org.junit.jupiter.api.BeforeEach
    void stubEffectiveRoleAsMember() {
        org.mockito.Mockito.lenient().when(accessControlService.resolveEffectiveRoleName(
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn("MEMBER");
    }

    private static final Long POST_ID = 1L;
    private static final Long USER_ID = 100L;
    private static final Long OTHER_USER_ID = 200L;

    private TimelinePostEntity createPost() {
        return TimelinePostEntity.builder()
                .scopeType(PostScopeType.PUBLIC)
                .scopeId(0L)
                .userId(USER_ID)
                .postedAsType(PostedAsType.USER)
                .content("テスト投稿")
                .status(PostStatus.PUBLISHED)
                .build();
    }

    /**
     * 到達判定（判定順 1・2）を通過した投稿の結果を作る（CMP-261216-0924）。管理操作は投稿を取り直さないので、
     * 投稿には ID を付けておく（ID は {@link #POST_ID}。既に付いていればそのまま）。
     */
    private static ReachableTimelinePost reachable(TimelinePostEntity post,
                                                   TimelinePostAccessGuard.ManagementOperation operation) {
        if (post.getId() == null) {
            try {
                var id = com.mannschaft.app.common.BaseEntity.class.getDeclaredField("id");
                id.setAccessible(true);
                id.set(post, POST_ID);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        return new ReachableTimelinePost(post, operation);
    }

    private PostResponse createPostResponse() {
        return PostResponse.builder()
                .id(POST_ID)
                .scope(new PostResponse.PostScopeDto("PUBLIC", 0L))
                .author(new PostResponse.PostAuthorDto(USER_ID, null, "USER", null))
                .content(new PostResponse.PostContentDto("テスト投稿", null, null, "PUBLISHED", null, false))
                .stats(new PostResponse.PostStatsDto(0, 0, 0, (short) 0, (short) 0))
                .audit(new PostResponse.PostAuditDto(LocalDateTime.now(), LocalDateTime.now()))
                .build();
    }

    @Nested
    @DisplayName("getFeedPage - scope cursor pagination")
    class GetFeedPage {

        @Test
        @DisplayName("TEAM feedはcursorとlimit+1を使い、membership認可を維持する")
        void teamFeedUsesCursorAndOneExtraRowAfterMembershipCheck() {
            Long teamId = 10L;
            given(postRepository.findFeedPageByScopeType(
                    eq(PostScopeType.TEAM), eq(teamId), eq(42L), eq(PageRequest.of(0, 3))))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(List.of())).willReturn(List.of());

            List<PostResponse> result = timelinePostService.getFeedPage(
                    "TEAM", teamId, null, 42L, 2, USER_ID);

            assertThat(result).isEmpty();
            verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, teamId, "TEAM");
            verify(postRepository).findFeedPageByScopeType(
                    PostScopeType.TEAM, teamId, 42L, PageRequest.of(0, 3));
        }

        @Test
        @DisplayName("VILLAGE feedは村ID・cursor・limit+1で取得し現役メンバーを検証する")
        void villageFeedUsesVillageIdCursorAndOneExtraRow() {
            UUID villageId = UUID.randomUUID();
            given(postingIdentityService.isUserVillageMember(villageId, USER_ID)).willReturn(true);
            given(postRepository.findFeedPageByVillageId(
                    villageId, 99L, PageRequest.of(0, 5))).willReturn(List.of());
            given(timelineMapper.toPostResponseList(List.of())).willReturn(List.of());

            List<PostResponse> result = timelinePostService.getFeedPage(
                    "VILLAGE", 0L, villageId, 99L, 4, USER_ID);

            assertThat(result).isEmpty();
            verify(postingIdentityService).isUserVillageMember(villageId, USER_ID);
            verify(postRepository).findFeedPageByVillageId(villageId, 99L, PageRequest.of(0, 5));
        }

        @Test
        @DisplayName("VILLAGE feedは非メンバーを拒否してRepositoryへ進まない")
        void villageFeedRejectsNonMemberBeforeRepositoryCall() {
            UUID villageId = UUID.randomUUID();
            given(postingIdentityService.isUserVillageMember(villageId, USER_ID)).willReturn(false);

            assertThatThrownBy(() -> timelinePostService.getFeedPage(
                    "VILLAGE", 0L, villageId, null, 20, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(com.mannschaft.app.village.VillageErrorCode.NOT_MEMBER));
            verify(postRepository, org.mockito.Mockito.never())
                    .findFeedPageByVillageId(any(), any(), any(PageRequest.class));
        }
    }

    /**
     * enrich 前の生 PostResponse（生 ID のみ・name/slug/user/postedAs 未設定）を作る共通ヘルパー。
     * getFeed / getPinnedPosts / getReplies / getPostDetail#recentReplies の enrich 検証で使う。
     */
    private PostResponse rawFeedPost(long id, String scopeType, Long scopeId,
                                     Long userId, String postedAsType, Long postedAsId) {
        return PostResponse.builder()
                .id(id)
                .scope(new PostResponse.PostScopeDto(scopeType, scopeId))
                .author(new PostResponse.PostAuthorDto(userId, null, postedAsType, postedAsId))
                .content(new PostResponse.PostContentDto("本文", null, null, "PUBLISHED", null, false))
                .stats(new PostResponse.PostStatsDto(0, 0, 0, (short) 0, (short) 0))
                .audit(new PostResponse.PostAuditDto(LocalDateTime.now(), LocalDateTime.now()))
                .build();
    }

    /**
     * enrich が呼ぶ 8 種の名前/slug/アイコン解決をすべて空 Map で lenient スタブする。
     * lenient のため、各テストで一部を strict {@code given} で上書きしても
     * UnnecessaryStubbing にならない（上書きは最後の宣言が優先される）。
     */
    private void stubAllResolversEmpty() {
        org.mockito.Mockito.lenient().when(nameResolverService.resolveTeamNames(anySet())).thenReturn(Map.of());
        org.mockito.Mockito.lenient().when(nameResolverService.resolveOrganizationNames(anySet())).thenReturn(Map.of());
        org.mockito.Mockito.lenient().when(teamService.getSlugsByIds(anySet())).thenReturn(Map.of());
        org.mockito.Mockito.lenient().when(organizationService.getSlugsByIds(anySet())).thenReturn(Map.of());
        org.mockito.Mockito.lenient().when(nameResolverService.resolveTeamIconUrls(anySet())).thenReturn(Map.of());
        org.mockito.Mockito.lenient().when(nameResolverService.resolveOrganizationIconUrls(anySet())).thenReturn(Map.of());
        org.mockito.Mockito.lenient().when(nameResolverService.resolveUserDisplayNames(anySet())).thenReturn(Map.of());
        org.mockito.Mockito.lenient().when(nameResolverService.resolveUserAvatarUrls(anySet())).thenReturn(Map.of());
    }

    @Test
    @DisplayName("AC-村: 村のみ所属でも一括解決した UUID・名前・遷移用 slug を返し limit+1 件を要求する")
    void villageOnlyMyFeed_enrichesIdentityAndRequestsOneExtraRow() {
        UUID villageId = UUID.fromString("018f0000-0000-7000-8000-000000000101");
        VillageAccessGate.VisibleVillage village = new VillageAccessGate.VisibleVillage(
                villageId, "村一", "village-one");
        PostResponse raw = PostResponse.builder()
                .id(10L)
                .scope(new PostResponse.PostScopeDto("VILLAGE", 0L, villageId, null, null))
                .author(new PostResponse.PostAuthorDto(USER_ID, null, "USER", null))
                .content(new PostResponse.PostContentDto("村投稿", null, null, "PUBLISHED", null, false))
                .stats(new PostResponse.PostStatsDto(0, 0, 0, (short) 0, (short) 0))
                .audit(new PostResponse.PostAuditDto(LocalDateTime.now(), LocalDateTime.now()))
                .build();
        given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of());
        given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
        given(postingIdentityService.getActiveVillageIdsByUser(USER_ID)).willReturn(List.of(villageId));
        given(villageAccessGate.findActiveVisibleVillages(List.of(villageId), USER_ID)).willReturn(List.of(village));
        given(postRepository.findMyVillageFeed(anyList(), any(), any(PageRequest.class)))
                .willReturn(List.of());
        given(timelineMapper.toPostResponseList(any())).willReturn(List.of(raw));

        List<PostResponse> result = timelinePostService.getMyFeed(USER_ID, null, 2);

        assertThat(result).singleElement().satisfies(post -> {
            assertThat(post.getScope().scopeVillageId()).isEqualTo(villageId);
            assertThat(post.getScope().name()).isEqualTo("村一");
            assertThat(post.getScope().slug()).isEqualTo("village-one");
        });
        verify(villageAccessGate).findActiveVisibleVillages(List.of(villageId), USER_ID);
        verify(postRepository).findMyVillageFeed(
                eq(List.of(villageId)), isNull(), eq(PageRequest.of(0, 3)));
    }

    @Test
    @DisplayName("AC-ページング: TEAM と VILLAGE の投稿をID降順で合流し、各クエリは limit+1 までに留める")
    void myFeed_mergesTeamAndVillageByIdWithOneExtraRowPerQuery() {
        UUID villageId = UUID.fromString("018f0000-0000-7000-8000-000000000102");
        VillageAccessGate.VisibleVillage village = new VillageAccessGate.VisibleVillage(
                villageId, "村", "village-two");
        TimelinePostEntity teamPost12 = TimelinePostEntity.builder()
                .id(12L).scopeType(PostScopeType.TEAM).scopeId(1L).build();
        TimelinePostEntity teamPost10 = TimelinePostEntity.builder()
                .id(10L).scopeType(PostScopeType.TEAM).scopeId(1L).build();
        TimelinePostEntity villagePost11 = TimelinePostEntity.builder()
                .id(11L).scopeType(PostScopeType.VILLAGE).scopeVillageId(villageId).build();
        TimelinePostEntity villagePost9 = TimelinePostEntity.builder()
                .id(9L).scopeType(PostScopeType.VILLAGE).scopeVillageId(villageId).build();
        given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(1L));
        given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(1L))).willReturn(Set.of(1L));
        given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
        given(postingIdentityService.getActiveVillageIdsByUser(USER_ID)).willReturn(List.of(villageId));
        given(villageAccessGate.findActiveVisibleVillages(List.of(villageId), USER_ID)).willReturn(List.of(village));
        given(postRepository.findMyFeed(anyList(), anyList(), anyList(), anyList(), anyList(), anyList(), isNull(), any(PageRequest.class)))
                .willReturn(List.of(teamPost12, teamPost10));
        given(postRepository.findMyVillageFeed(eq(List.of(villageId)), isNull(), any(PageRequest.class)))
                .willReturn(List.of(villagePost11, villagePost9));
        given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

        timelinePostService.getMyFeed(USER_ID, null, 2);

        ArgumentCaptor<List<TimelinePostEntity>> postsCaptor = ArgumentCaptor.forClass(List.class);
        verify(timelineMapper).toPostResponseList(postsCaptor.capture());
        assertThat(postsCaptor.getValue()).extracting(TimelinePostEntity::getId)
                .containsExactly(12L, 11L, 10L);
        verify(postRepository).findMyFeed(
                eq(List.of(1L)), eq(List.of(-1L)), anyList(), anyList(), anyList(), anyList(),
                isNull(), eq(PageRequest.of(0, 3)));
        verify(postRepository).findMyVillageFeed(eq(List.of(villageId)), isNull(), eq(PageRequest.of(0, 3)));
    }

    @Test
    @DisplayName("A3-5: 閉鎖中は所属する村を集約に含めない（村の所属・可視性を照会せず、村フィードのクエリも発行しない）")
    void myFeed_closedExcludesVillageScope() {
        given(extendedScopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(1L));
        given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(1L))).willReturn(Set.of(1L));
        given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
        given(postRepository.findMyFeed(anyList(), anyList(), anyList(), anyList(), anyList(), anyList(), isNull(), any(PageRequest.class)))
                .willReturn(List.of());
        given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

        timelinePostService.getMyFeed(USER_ID, null, 2);

        org.mockito.Mockito.verifyNoInteractions(villageAccessGate);
        verify(postingIdentityService, org.mockito.Mockito.never()).getActiveVillageIdsByUser(any());
        verify(postRepository, org.mockito.Mockito.never()).findMyVillageFeed(anyList(), any(), any(PageRequest.class));
    }

    @Test
    @DisplayName("配下配信: 閲覧上限で TEAM から外れたチームでも、組織配信の到達計算と空判定には絞り込み前の在籍チームを使う")
    void myFeed_deliveryReachUsesUnfilteredMemberTeams() {
        given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(1L));
        given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(1L))).willReturn(Set.of());
        given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
        given(postingIdentityService.getActiveVillageIdsByUser(USER_ID)).willReturn(List.of());
        given(villageAccessGate.findActiveVisibleVillages(List.of(), USER_ID)).willReturn(List.of());
        given(deliveryScopeResolver.resolve(List.of(1L), List.of()))
                .willReturn(new TimelineDeliveryScopeResolver.Reach(List.of(9L), List.of()));
        given(postRepository.findMyFeed(anyList(), anyList(), anyList(), anyList(), anyList(), anyList(), isNull(), any(PageRequest.class)))
                .willReturn(List.of());
        given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

        timelinePostService.getMyFeed(USER_ID, null, 2);

        verify(deliveryScopeResolver).resolve(List.of(1L), List.of());
        // TEAM 述語には絞り込み後（空 → ダミー）を渡し、距離1の到達組織は残る
        verify(postRepository).findMyFeed(
                eq(List.of(-1L)), eq(List.of(-1L)), eq(List.of(9L)), anyList(), anyList(), anyList(),
                isNull(), eq(PageRequest.of(0, 3)));
    }

    @Test
    @DisplayName("配下配信: 検索でも絞り込み前の在籍チームで到達計算する")
    void search_deliveryReachUsesUnfilteredMemberTeams() {
        given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(1L));
        given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(1L))).willReturn(Set.of());
        given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
        given(postRepository.searchByKeyword(any(), anyList(), anyList(), anyList(), anyList(), any(), anyInt()))
                .willReturn(List.of());
        given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

        timelinePostService.searchPosts("k", 5, USER_ID);

        verify(deliveryScopeResolver).resolve(List.of(1L), List.of());
    }

    @Test
    @DisplayName("配下配信: ユーザー投稿一覧でも絞り込み前の在籍チームで到達計算する")
    void userPosts_deliveryReachUsesUnfilteredMemberTeams() {
        given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(1L));
        given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(1L))).willReturn(Set.of());
        given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
        given(postingIdentityService.getActiveVillageIdsByUser(USER_ID)).willReturn(List.of());
        given(postRepository.findByUserIdVisibleToCaller(any(), any(), anyList(), anyList(), anyList(), anyList(), anyList(), org.mockito.ArgumentMatchers.anyBoolean(), any(PageRequest.class)))
                .willReturn(List.of());
        given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

        timelinePostService.getUserPosts(OTHER_USER_ID, 5, USER_ID);

        verify(deliveryScopeResolver).resolve(List.of(1L), List.of());
    }

    // ========================================
    // createPost
    // ========================================
    @Nested
    @DisplayName("createPost")
    class CreatePost {

        @Test
        @DisplayName("正常系: テキスト投稿を作成できる")
        void テキスト投稿を作成できる() {
            // given
            CreatePostRequest req = new CreatePostRequest("テスト投稿", "PUBLIC", 0L,
                    "USER", null, null, null, null, null, null);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            PostResponse result = timelinePostService.createPost(req, USER_ID);

            // then
            assertThat(result).usingRecursiveComparison().isEqualTo(expected);
            assertThat(result.isMitayo()).isFalse();
            assertThat(result.getMitayoCount()).isZero();
            then(reactionRepository).shouldHaveNoInteractions();
            verify(postRepository).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("CMP-261216-0922 AC-2: TEAM の SUPPORTER は新規投稿できない（MEMBER 以上が必要）")
        void teamSupporterCannotCreate() {
            // 裁定 D1 で「MEMBER は MANAGE_POSTS なしで投稿可・SUPPORTER/GUEST は不可」に改めたため、旧試験
            // （MEMBER は MANAGE_POSTS が無いと投稿不可）を SUPPORTER 拒否の試験へ書き換えた。
            CreatePostRequest req = new CreatePostRequest("test", "TEAM", 10L,
                    "USER", null, null, null, null, null, null);
            given(accessControlService.isAdminOrAbove(USER_ID, 10L, "TEAM")).willReturn(false);
            given(accessControlService.resolveEffectiveRoleName(USER_ID, 10L, "TEAM")).willReturn("SUPPORTER");

            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verify(postRepository, never()).save(any());
        }

        @Test
        @DisplayName("CMP-261216-0922 AC-1: TEAM の MEMBER は MANAGE_POSTS なしで新規投稿できる")
        void teamMemberWithoutManagePostsCanCreate() {
            CreatePostRequest req = new CreatePostRequest("test", "TEAM", 10L,
                    "USER", null, null, null, null, null, null);
            given(accessControlService.isAdminOrAbove(USER_ID, 10L, "TEAM")).willReturn(false);
            given(accessControlService.resolveEffectiveRoleName(USER_ID, 10L, "TEAM")).willReturn("MEMBER");
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            verify(postRepository).save(any(TimelinePostEntity.class));
            verify(accessControlService, never()).hasPermission(any(), any(), any(), any());
        }

        @Test
        @DisplayName("正常系: VILLAGEスコープ投稿はPostingIdentityServiceで検証される")
        void VILLAGEスコープ投稿はPostingIdentityServiceで検証される() {
            // given
            UUID villageId = UUID.randomUUID();
            Long orgSubjectId = 89L;
            // 完全コンストラクタ（12 引数・scopeId は String）で scopeVillageId まで指定
            CreatePostRequest req = new CreatePostRequest("村への告知", "VILLAGE", "0",
                    "ORGANIZATION", orgSubjectId, null, null, null, null, null, null, villageId);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            timelinePostService.createPost(req, USER_ID);

            // then: PostingIdentityService が ORGANIZATION=89 で検証されること
            verify(postingIdentityService).validatePostingIdentity(
                    eq(USER_ID), eq(villageId), eq(VillageSubjectType.ORGANIZATION), eq(orgSubjectId));
        }

        @Test
        @DisplayName("正常系: 予約投稿の場合はSCHEDULEDステータスで作成される")
        void 予約投稿の場合はSCHEDULEDステータスで作成される() {
            // given
            LocalDateTime scheduledAt = LocalDateTime.now().plusDays(1);
            CreatePostRequest req = new CreatePostRequest("予約投稿", "PUBLIC", 0L,
                    "USER", null, null, null, scheduledAt, null, null);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            PostResponse result = timelinePostService.createPost(req, USER_ID);

            // then
            assertThat(result).isNotNull();
            verify(postRepository).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("正常系: リプライの場合は親投稿のリプライ数がインクリメントされる")
        void リプライの場合は親投稿のリプライ数がインクリメントされる() {
            // given
            Long parentId = 10L;
            CreatePostRequest req = new CreatePostRequest("リプライ", "PUBLIC", 0L,
                    "USER", null, parentId, null, null, null, null);
            TimelinePostEntity savedPost = createPost();
            TimelinePostEntity parent = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(postRepository.findById(parentId)).willReturn(Optional.of(parent));
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);
            given(postVisibilityGuard.isVisible(parent, USER_ID)).willReturn(true);

            // when
            timelinePostService.createPost(req, USER_ID);

            // then
            verify(postRepository).findById(parentId);
        }

        @Test
        @DisplayName("正常系[情報漏洩防止]: TEAMスコープ投稿へのリプライは親と同じTEAMスコープで作成される")
        void TEAMスコープ投稿へのリプライは親スコープを継承する() {
            // given
            Long parentId = 10L;
            Long teamId = 50L;
            // リクエストには scope 情報を入れない（FE は content と parentId のみ送る）
            CreatePostRequest req = new CreatePostRequest("チームへのリプライ", null, null,
                    "USER", null, parentId, null, null, null, null);
            // 親投稿は TEAM スコープ
            TimelinePostEntity parentPost = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.TEAM)
                    .scopeId(teamId)
                    .userId(USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("チームの元投稿")
                    .status(PostStatus.PUBLISHED)
                    .build();
            TimelinePostEntity savedReply = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.TEAM)
                    .scopeId(teamId)
                    .userId(USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("チームへのリプライ")
                    .parentId(parentId)
                    .status(PostStatus.PUBLISHED)
                    .build();
            PostResponse expected = createPostResponse();

            given(postRepository.findById(parentId)).willReturn(Optional.of(parentPost));
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedReply);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);
            // 認可根治 Wave7: 継承後の実効スコープ（親の TEAM）に対して到達可否が評価される
            given(postVisibilityGuard.isVisible(parentPost, USER_ID)).willReturn(true);

            // when
            timelinePostService.createPost(req, USER_ID);

            // then: save に渡されたエンティティのスコープが親と同じ TEAM/teamId であること
            // （リクエストの scopeType=null → PUBLIC デフォルトではなく、親の TEAM が継承される）
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            // 最初の save 呼び出し（リプライ投稿の保存）をキャプチャ
            verify(postRepository, org.mockito.Mockito.atLeastOnce()).save(cap.capture());
            TimelinePostEntity capturedReply = cap.getAllValues().stream()
                    .filter(e -> parentId.equals(e.getParentId()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("リプライエンティティが save されていない"));
            assertThat(capturedReply.getScopeType())
                    .as("リプライのscopeTypeは親のTEAMを継承していること（PUBLIC化による情報漏洩がないこと）")
                    .isEqualTo(PostScopeType.TEAM);
            assertThat(capturedReply.getScopeId())
                    .as("リプライのscopeIdは親のteamIdを継承していること")
                    .isEqualTo(teamId);
        }

        @Test
        @DisplayName("正常系[情報漏洩防止]: ORGANIZATIONスコープ投稿へのリプライも親スコープを継承する")
        void ORGANIZATIONスコープ投稿へのリプライは親スコープを継承する() {
            // given
            Long parentId = 20L;
            Long orgId = 70L;
            CreatePostRequest req = new CreatePostRequest("組織へのリプライ", null, null,
                    "USER", null, parentId, null, null, null, null);
            TimelinePostEntity parentPost = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.ORGANIZATION)
                    .scopeId(orgId)
                    .userId(USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("組織の元投稿")
                    .status(PostStatus.PUBLISHED)
                    .build();
            TimelinePostEntity savedReply = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.ORGANIZATION)
                    .scopeId(orgId)
                    .userId(USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("組織へのリプライ")
                    .parentId(parentId)
                    .status(PostStatus.PUBLISHED)
                    .build();
            PostResponse expected = createPostResponse();

            given(postRepository.findById(parentId)).willReturn(Optional.of(parentPost));
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedReply);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);
            // 認可根治 Wave7: 継承後の実効スコープ（親の ORGANIZATION）に対して到達可否が評価される
            given(postVisibilityGuard.isVisible(parentPost, USER_ID)).willReturn(true);

            // when
            timelinePostService.createPost(req, USER_ID);

            // then: ORGANIZATION スコープが継承されること
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository, org.mockito.Mockito.atLeastOnce()).save(cap.capture());
            TimelinePostEntity capturedReply = cap.getAllValues().stream()
                    .filter(e -> parentId.equals(e.getParentId()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("リプライエンティティが save されていない"));
            assertThat(capturedReply.getScopeType())
                    .as("リプライのscopeTypeは親のORGANIZATIONを継承していること")
                    .isEqualTo(PostScopeType.ORGANIZATION);
            assertThat(capturedReply.getScopeId())
                    .as("リプライのscopeIdは親のorgIdを継承していること")
                    .isEqualTo(orgId);
        }

        @Test
        @DisplayName("異常系[認可根治Wave6]: 非メンバーがTEAM投稿へ継承リプライするとPOST_NOT_FOUND・保存されない")
        void 非メンバーの継承リプライは拒否される() {
            // given: リクエストは PUBLIC を申告するが、実際に保存されるスコープは親の TEAM
            Long parentId = 10L;
            Long teamId = 50L;
            CreatePostRequest req = new CreatePostRequest("継承リプライ", "PUBLIC", 0L,
                    "USER", null, parentId, null, null, null, null);
            TimelinePostEntity parentPost = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.TEAM)
                    .scopeId(teamId)
                    .userId(OTHER_USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("チームの元投稿")
                    .status(PostStatus.PUBLISHED)
                    .build();
            given(postRepository.findById(parentId)).willReturn(Optional.of(parentPost));
            given(postVisibilityGuard.isVisible(parentPost, USER_ID)).willReturn(false);

            // when & then
            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
            then(postRepository).should(org.mockito.Mockito.never()).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("異常系[認可根治Wave6]: 他人のPERSONAL投稿への継承リプライはPOST_NOT_FOUND")
        void 他人のPERSONAL投稿への継承リプライは拒否される() {
            // given
            Long parentId = 11L;
            CreatePostRequest req = new CreatePostRequest("継承リプライ", "PUBLIC", 0L,
                    "USER", null, parentId, null, null, null, null);
            TimelinePostEntity parentPost = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.PERSONAL)
                    .scopeId(OTHER_USER_ID)
                    .userId(OTHER_USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("他人の個人投稿")
                    .status(PostStatus.PUBLISHED)
                    .build();
            given(postRepository.findById(parentId)).willReturn(Optional.of(parentPost));

            // when & then
            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
            then(postRepository).should(org.mockito.Mockito.never()).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("異常系[認可根治Wave6]: 見えない投稿はリポストできない（POST_NOT_FOUND・保存されない）")
        void 見えない投稿のリポストは拒否される() {
            // given
            Long repostOfId = 21L;
            Long teamId = 51L;
            CreatePostRequest req = new CreatePostRequest("リポスト試み", "PUBLIC", 0L,
                    "USER", null, null, repostOfId, null, null, null);
            TimelinePostEntity original = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.TEAM)
                    .scopeId(teamId)
                    .userId(OTHER_USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("非公開チームの投稿")
                    .status(PostStatus.PUBLISHED)
                    .build();
            given(postRepository.findById(repostOfId)).willReturn(Optional.of(original));
            given(postVisibilityGuard.isVisible(original, USER_ID)).willReturn(false);

            // when & then
            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
            then(postRepository).should(org.mockito.Mockito.never()).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("異常系: 存在しない親投稿へのリプライはPOST_NOT_FOUNDエラー")
        void 存在しない親投稿へのリプライはエラー() {
            // given
            Long parentId = 999L;
            CreatePostRequest req = new CreatePostRequest("リプライ試み", null, null,
                    "USER", null, parentId, null, null, null, null);
            given(postRepository.findById(parentId)).willReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
            // 親が見つからない場合は投稿は保存されない
            then(postRepository).should(org.mockito.Mockito.never()).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("正常系: リポストの場合は元投稿のリポスト数がインクリメントされる")
        void リポストの場合は元投稿のリポスト数がインクリメントされる() {
            // given
            Long repostOfId = 20L;
            CreatePostRequest req = new CreatePostRequest(null, "PUBLIC", 0L,
                    "USER", null, null, repostOfId, null, null, null);
            TimelinePostEntity savedPost = createPost();
            TimelinePostEntity original = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(postRepository.findById(repostOfId)).willReturn(Optional.of(original));
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);
            given(postVisibilityGuard.isVisible(original, USER_ID)).willReturn(true);

            // when
            timelinePostService.createPost(req, USER_ID);

            // then
            verify(postRepository).findById(repostOfId);
        }

        @Test
        @DisplayName("正常系: 投票付き投稿を作成できる")
        void 投票付き投稿を作成できる() {
            // given
            CreatePollRequest pollReq = new CreatePollRequest("質問？", List.of("A", "B"), null);
            CreatePostRequest req = new CreatePostRequest("投票付き", "PUBLIC", 0L,
                    "USER", null, null, null, null, pollReq, null);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            timelinePostService.createPost(req, USER_ID);

            // then
            verify(pollService).createPoll(any(), eq(pollReq));
        }

        @Test
        @DisplayName("異常系: コンテンツが空でリポストでも投票でもない場合はエラー")
        void コンテンツが空でリポストでも投票でもない場合はエラー() {
            // given
            CreatePostRequest req = new CreatePostRequest("", "PUBLIC", 0L,
                    "USER", null, null, null, null, null, null);

            // when & then
            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.EMPTY_POST_CONTENT));
        }

        @Test
        @DisplayName("異常系: 添付ファイルが10件を超過するとエラー")
        void 添付ファイルが10件を超過するとエラー() {
            // given
            List<CreateAttachmentRequest> attachments = java.util.stream.IntStream.range(0, 11)
                    .mapToObj(i -> new CreateAttachmentRequest("IMAGE", "key" + i, "file" + i + ".jpg",
                            1024L, "image/jpeg", null, null, null, null, null, null, null, null, null, null, null,
                            null, null, null, null, null, null))
                    .toList();
            CreatePostRequest req = new CreatePostRequest("テスト", "PUBLIC", 0L,
                    "USER", null, null, null, null, null, attachments);

            // when & then
            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.MAX_ATTACHMENTS_EXCEEDED));
        }

        @Test
        @DisplayName("認AC-31 リプライは親の deliveryScope を継承する（クライアント指定の DIRECT で潰さない）")
        void リプライは親のdeliveryScopeを継承する() {
            Long parentId = 10L;
            Long orgId = 60L;
            // FE は content と parentId のみ送る。deliveryScope 未指定＝既定 DIRECT のまま届く。
            CreatePostRequest req = new CreatePostRequest("配信投稿へのリプライ", null, (Long) null,
                    "USER", null, parentId, null, null, null, null);
            TimelinePostEntity parentPost = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.ORGANIZATION)
                    .scopeId(orgId)
                    .userId(OTHER_USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("配下配信された元投稿")
                    .status(PostStatus.PUBLISHED)
                    .deliveryScope(com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS)
                    .build();

            given(postRepository.findById(parentId)).willReturn(Optional.of(parentPost));
            given(postVisibilityGuard.isVisible(parentPost, USER_ID)).willReturn(true);
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            // リプライ経路では save が2回呼ばれる（1回目=リプライ本体、2回目=親のリプライ数更新）
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository, org.mockito.Mockito.times(2)).save(cap.capture());
            TimelinePostEntity savedReply = cap.getAllValues().get(0);
            // 親と同じ配信範囲でなければ、返信者自身から 404 になる（フィードには出るのに直リンク404）
            assertThat(savedReply.getDeliveryScope())
                    .isEqualTo(com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS);
            assertThat(savedReply.getScopeId()).isEqualTo(orgId);
        }

        // 配下配信: deliveryScope の既定値と透過保存
        @Test
        @DisplayName("配AC-6 deliveryScope 省略時は DIRECT で保存される")
        void deliveryScope省略時はDIRECT() {
            CreatePostRequest req = new CreatePostRequest("配信既定", "ORGANIZATION", 50L,
                    "USER", null, null, null, null, null, null);
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository).save(cap.capture());
            assertThat(cap.getValue().getDeliveryScope())
                    .isEqualTo(com.mannschaft.app.timeline.PostDeliveryScope.DIRECT);
        }

        @Test
        @DisplayName("配AC-10 TEAM 投稿でも指定値はそのまま保存される（配信範囲には寄与しない）")
        void TEAM投稿でもdeliveryScopeは保存される() {
            CreatePostRequest req = new CreatePostRequest("配信指定", "TEAM", "50",
                    "USER", null, null, null, null, null, null, null, null,
                    com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS);
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository).save(cap.capture());
            assertThat(cap.getValue().getDeliveryScope())
                    .isEqualTo(com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS);
        }

        // ─────────────────────────────────────────────────────────────
        // 配下配信の送信権限ゲート（CHILDREN / DESCENDANTS は組織の ADMIN / DEPUTY_ADMIN のみ）
        //
        // 配下配信は「投稿が届く人の集合」を組織階層ぶん広げる操作であり、組織名義投稿
        // （posted_as_type=ORGANIZATION）が既に ADMIN/DEPUTY_ADMIN を要求しているのに対し
        // 影響範囲がより広い。そこで同じ作法（AccessControlService#checkAdminOrAbove）に揃える。
        // ─────────────────────────────────────────────────────────────

        @Test
        @DisplayName("配権AC-1/2 ORGANIZATION + DESCENDANTS の新規投稿は ADMIN/DEPUTY_ADMIN 検証を通る")
        void 配下配信DESCENDANTSはADMIN検証を経て保存される() {
            Long orgId = 60L;
            CreatePostRequest req = new CreatePostRequest("配下配信", "ORGANIZATION", "60",
                    "USER", null, null, null, null, null, null, null, null,
                    com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS);
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class)))
                    .willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            // 在籍確認に加えて ADMIN/DEPUTY_ADMIN 確認が課されていること
            then(scopeContentAccessGate).should().checkMembershipForWrite(USER_ID, orgId, "ORGANIZATION");
            then(accessControlService).should().checkAdminOrAbove(USER_ID, orgId, "ORGANIZATION");
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository).save(cap.capture());
            assertThat(cap.getValue().getDeliveryScope())
                    .isEqualTo(com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS);
        }

        @Test
        @DisplayName("配権AC-3/4 ADMIN/DEPUTY_ADMIN でないと DESCENDANTS は COMMON_002 で拒否され保存もされない")
        void 配下配信DESCENDANTSは権限不足で拒否される() {
            Long orgId = 60L;
            CreatePostRequest req = new CreatePostRequest("配下配信", "ORGANIZATION", "60",
                    "USER", null, null, null, null, null, null, null, null,
                    com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS);
            org.mockito.Mockito.doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessControlService).checkAdminOrAbove(USER_ID, orgId, "ORGANIZATION");

            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));

            // 配権AC-8: 副作用ゼロ（save もイベント発行も起きない）
            then(postRepository).shouldHaveNoInteractions();
            then(domainEventPublisher).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("配権AC-5 CHILDREN でも同じゲートが課される（拒否）")
        void 配下配信CHILDRENも権限不足で拒否される() {
            Long orgId = 60L;
            CreatePostRequest req = new CreatePostRequest("配下配信", "ORGANIZATION", "60",
                    "USER", null, null, null, null, null, null, null, null,
                    com.mannschaft.app.timeline.PostDeliveryScope.CHILDREN);
            org.mockito.Mockito.doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessControlService).checkAdminOrAbove(USER_ID, orgId, "ORGANIZATION");

            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));

            then(postRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("配権AC-5 CHILDREN も ADMIN/DEPUTY_ADMIN なら通る")
        void 配下配信CHILDRENはADMIN検証を経て保存される() {
            Long orgId = 60L;
            CreatePostRequest req = new CreatePostRequest("配下配信", "ORGANIZATION", "60",
                    "USER", null, null, null, null, null, null, null, null,
                    com.mannschaft.app.timeline.PostDeliveryScope.CHILDREN);
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class)))
                    .willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            then(accessControlService).should().checkAdminOrAbove(USER_ID, orgId, "ORGANIZATION");
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository).save(cap.capture());
            assertThat(cap.getValue().getDeliveryScope())
                    .isEqualTo(com.mannschaft.app.timeline.PostDeliveryScope.CHILDREN);
        }

        @Test
        @DisplayName("配権AC-6 非退行: DIRECT（および省略時）は ADMIN/DEPUTY_ADMIN を要求しない")
        void 配下配信DIRECTはADMIN検証を課さない() {
            CreatePostRequest req = new CreatePostRequest("直接配信", "ORGANIZATION", "60",
                    "USER", null, null, null, null, null, null, null, null,
                    com.mannschaft.app.timeline.PostDeliveryScope.DIRECT);
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class)))
                    .willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            then(accessControlService).should(org.mockito.Mockito.never())
                    .checkAdminOrAbove(anyLong(), anyLong(), anyString());
            verify(postRepository).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("配権AC-6 非退行: deliveryScope 省略時も ADMIN/DEPUTY_ADMIN を要求しない")
        void 配下配信省略時はADMIN検証を課さない() {
            CreatePostRequest req = new CreatePostRequest("既定配信", "ORGANIZATION", 60L,
                    "USER", null, null, null, null, null, null);
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class)))
                    .willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            then(accessControlService).should(org.mockito.Mockito.never())
                    .checkAdminOrAbove(anyLong(), anyLong(), anyString());
        }

        @Test
        @DisplayName("配権AC-7 陰性対照: 返信（親からの継承経路）には ADMIN/DEPUTY_ADMIN を課さない")
        void 継承経路の返信にはADMIN検証を課さない() {
            Long parentId = 10L;
            Long orgId = 60L;
            // FE は content と parentId のみ送る。親が DESCENDANTS でも返信者に権限は要求しない。
            CreatePostRequest req = new CreatePostRequest("配信投稿への返信", null, (Long) null,
                    "USER", null, parentId, null, null, null, null);
            TimelinePostEntity parentPost = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.ORGANIZATION)
                    .scopeId(orgId)
                    .userId(OTHER_USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("配下配信された元投稿")
                    .status(PostStatus.PUBLISHED)
                    .deliveryScope(com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS)
                    .build();
            given(postRepository.findById(parentId)).willReturn(Optional.of(parentPost));
            given(postVisibilityGuard.isVisible(parentPost, USER_ID)).willReturn(true);
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class)))
                    .willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            then(accessControlService).should(org.mockito.Mockito.never())
                    .checkAdminOrAbove(anyLong(), anyLong(), anyString());
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository, org.mockito.Mockito.times(2)).save(cap.capture());
            assertThat(cap.getAllValues().get(0).getDeliveryScope())
                    .isEqualTo(com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS);
        }

        @Test
        @DisplayName("配権AC-9 TEAM の非 DIRECT 指定にはゲートを課さない（配信範囲に寄与しないため）")
        void TEAMの非DIRECT指定にはゲートを課さない() {
            CreatePostRequest req = new CreatePostRequest("配信指定", "TEAM", "50",
                    "USER", null, null, null, null, null, null, null, null,
                    com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS);
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class)))
                    .willReturn(createPostResponse());

            timelinePostService.createPost(req, USER_ID);

            then(accessControlService).should(org.mockito.Mockito.never())
                    .checkAdminOrAbove(anyLong(), anyLong(), anyString());
        }

        // F09.13 Phase 2-α-2: status 指定による DRAFT 起票
        @Test
        @DisplayName("正常系: status=DRAFT を指定するとDRAFTで保存される")
        void status_DRAFT指定でDRAFT保存() {
            // given
            CreatePostRequest req = new CreatePostRequest("下書き投稿", "TEAM", 50L,
                    "USER", null, null, null, /* scheduledAt */ null, null, null,
                    /* status */ PostStatus.DRAFT);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            timelinePostService.createPost(req, USER_ID);

            // then: save に渡されたエンティティの status が DRAFT であること
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository).save(cap.capture());
            assertThat(cap.getValue().getStatus()).isEqualTo(PostStatus.DRAFT);

            // DRAFT 起票時は TimelinePostCreatedEvent が発行されないこと
            verify(domainEventPublisher, org.mockito.Mockito.never())
                    .publish(any(com.mannschaft.app.timeline.event.TimelinePostCreatedEvent.class));
        }

        @Test
        @DisplayName("正常系: status=DRAFT は scheduledAt より優先される")
        void status_DRAFTはscheduledAtより優先() {
            // given: scheduledAt があっても status=DRAFT を尊重する
            LocalDateTime scheduledAt = LocalDateTime.now().plusDays(1);
            CreatePostRequest req = new CreatePostRequest("下書き優先", "TEAM", 50L,
                    "USER", null, null, null, scheduledAt, null, null, PostStatus.DRAFT);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            timelinePostService.createPost(req, USER_ID);

            // then
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository).save(cap.capture());
            assertThat(cap.getValue().getStatus()).isEqualTo(PostStatus.DRAFT);
        }

        @Test
        @DisplayName("正常系: status=null + scheduledAt なし は PUBLISHED で保存される（既存挙動）")
        void status_null_PUBLISHED維持() {
            // given
            CreatePostRequest req = new CreatePostRequest("通常投稿", "PUBLIC", 0L,
                    "USER", null, null, null, null, null, null, /* status */ null);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            timelinePostService.createPost(req, USER_ID);

            // then
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository).save(cap.capture());
            assertThat(cap.getValue().getStatus()).isEqualTo(PostStatus.PUBLISHED);
        }

        @Test
        @DisplayName("異常系: TEAMスコープで非メンバーが投稿しようとすると403")
        void TEAMスコープで非メンバーが投稿すると403() {
            // given
            Long teamId = 50L;
            CreatePostRequest req = new CreatePostRequest("非メンバー投稿", "TEAM", teamId,
                    "USER", null, null, null, null, null, null);
            org.mockito.Mockito.doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkMembershipForWrite(USER_ID, teamId, "TEAM");

            // when & then
            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));

            // postRepository.save は呼ばれないこと（メンバーシップチェックで弾かれる）
            then(postRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("異常系: ORGANIZATIONスコープで非メンバーが投稿しようとすると403")
        void ORGANIZATIONスコープで非メンバーが投稿すると403() {
            // given
            Long orgId = 60L;
            CreatePostRequest req = new CreatePostRequest("非メンバー投稿", "ORGANIZATION", orgId,
                    "USER", null, null, null, null, null, null);
            org.mockito.Mockito.doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkMembershipForWrite(USER_ID, orgId, "ORGANIZATION");

            // when & then
            assertThatThrownBy(() -> timelinePostService.createPost(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));

            // postRepository.save は呼ばれないこと（メンバーシップチェックで弾かれる）
            then(postRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("正常系: TEAMスコープでメンバーが投稿すると保存される")
        void TEAMスコープでメンバーが投稿すると保存される() {
            // given: accessControlService.checkMembership は void なのでデフォルト（何もしない）
            Long teamId = 50L;
            CreatePostRequest req = new CreatePostRequest("チームメンバー投稿", "TEAM", teamId,
                    "USER", null, null, null, null, null, null);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            PostResponse result = timelinePostService.createPost(req, USER_ID);

            // then
            assertThat(result).isNotNull();
            verify(scopeContentAccessGate).checkMembershipForWrite(USER_ID, teamId, "TEAM");
            verify(postRepository).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("正常系: ORGANIZATIONスコープでメンバーが投稿すると保存される")
        void ORGANIZATIONスコープでメンバーが投稿すると保存される() {
            // given: accessControlService.checkMembership は void なのでデフォルト（何もしない）
            Long orgId = 70L;
            CreatePostRequest req = new CreatePostRequest("組織メンバー投稿", "ORGANIZATION", orgId,
                    "USER", null, null, null, null, null, null);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            PostResponse result = timelinePostService.createPost(req, USER_ID);

            // then
            assertThat(result).isNotNull();
            verify(scopeContentAccessGate).checkMembershipForWrite(USER_ID, orgId, "ORGANIZATION");
            verify(postRepository).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("AC-1: 解決済みscopeId版で投稿すると、slug文字列でなく解決済みLong IDが永続化される")
        void 解決済みscopeId版_解決済みLongIDが永続化される() {
            // given: コントローラーが slug "team-000092" を内部ID 92 に解決して渡すケース
            Long resolvedTeamId = 92L;
            CreatePostRequest req = new CreatePostRequest(
                    "チーム投稿", "TEAM", "team-000092", "USER", null, null, null,
                    null, null, null, null, null);
            TimelinePostEntity savedPost = createPost();
            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class)))
                    .willReturn(createPostResponse());

            // when: 3引数版（解決済みID版）を直接呼ぶ
            timelinePostService.createPost(req, resolvedTeamId, USER_ID);

            // then: 永続化された scopeId は slug ではなく解決済み Long、会員チェックも解決済みIDで
            verify(scopeContentAccessGate).checkMembershipForWrite(USER_ID, resolvedTeamId, "TEAM");
            ArgumentCaptor<TimelinePostEntity> cap = ArgumentCaptor.forClass(TimelinePostEntity.class);
            verify(postRepository).save(cap.capture());
            assertThat(cap.getValue().getScopeType()).isEqualTo(PostScopeType.TEAM);
            assertThat(cap.getValue().getScopeId()).isEqualTo(resolvedTeamId);
        }

        @Test
        @DisplayName("AC-4: 解決済みscopeId版でも非メンバーは解決済みIDで会員チェックされ403・save非実行")
        void 解決済みscopeId版_非メンバーは403() {
            // given: slug は解決済みで内部ID 92 が渡る。その ID で会員チェックが効くこと
            Long resolvedTeamId = 92L;
            CreatePostRequest req = new CreatePostRequest(
                    "非メンバー投稿", "TEAM", "team-000092", "USER", null, null, null,
                    null, null, null, null, null);
            org.mockito.Mockito.doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkMembershipForWrite(USER_ID, resolvedTeamId, "TEAM");

            // when & then
            assertThatThrownBy(() -> timelinePostService.createPost(req, resolvedTeamId, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            then(postRepository).shouldHaveNoInteractions();
        }
    }

    // ========================================
    // createSystemPost
    // ========================================
    @Nested
    @DisplayName("createSystemPost")
    class CreateSystemPost {

        @Test
        @DisplayName("正常系: TEAMスコープで非メンバーユーザーでもメンバーシップチェックなしで投稿できる")
        void TEAMスコープで非メンバーでもシステム投稿できる() {
            // given: accessControlService は一切呼ばれない想定
            Long teamId = 50L;
            CreatePostRequest req = new CreatePostRequest("【物件履歴】自動投稿テスト", "TEAM", teamId,
                    "USER", null, null, null, null, null, null);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            PostResponse result = timelinePostService.createSystemPost(req, USER_ID);

            // then: 正常に投稿が作成される
            assertThat(result).isNotNull();
            assertThat(result.isMitayo()).isFalse();
            assertThat(result.getMitayoCount()).isZero();
            then(reactionRepository).shouldHaveNoInteractions();
            verify(postRepository).save(any(TimelinePostEntity.class));
            // メンバーシップチェックは呼ばれないこと
            then(accessControlService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("正常系: ORGANIZATIONスコープでもメンバーシップチェックなしで投稿できる")
        void ORGANIZATIONスコープでもシステム投稿できる() {
            // given: accessControlService は一切呼ばれない想定
            Long orgId = 70L;
            CreatePostRequest req = new CreatePostRequest("【物件履歴】組織自動投稿", "ORGANIZATION", orgId,
                    "USER", null, null, null, null, null, null);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            PostResponse result = timelinePostService.createSystemPost(req, USER_ID);

            // then: 正常に投稿が作成される
            assertThat(result).isNotNull();
            assertThat(result.isMitayo()).isFalse();
            assertThat(result.getMitayoCount()).isZero();
            then(reactionRepository).shouldHaveNoInteractions();
            verify(postRepository).save(any(TimelinePostEntity.class));
            // メンバーシップチェックは呼ばれないこと
            then(accessControlService).shouldHaveNoInteractions();
        }
    }

    @Test
    @DisplayName("新規の村行事投稿は未反応0件を返しリアクションを集計しない")
    void newVillagePostDoesNotQueryReactions() {
        UUID villageId = UUID.randomUUID();
        given(postRepository.save(any(TimelinePostEntity.class))).willReturn(createPost());
        given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(createPostResponse());

        PostResponse result = timelinePostService.createSystemVillagePost(villageId,
                com.mannschaft.app.village.entity.enums.VillageEventNotificationType.EVENT_UPCOMING,
                UUID.randomUUID(), "村行事投稿");

        assertThat(result.isMitayo()).isFalse();
        assertThat(result.getMitayoCount()).isZero();
        then(reactionRepository).shouldHaveNoInteractions();
    }

    // ========================================
    // updatePost
    // ========================================
    @Nested
    @DisplayName("updatePost")
    class UpdatePost {

        @Test
        @DisplayName("正常系: 投稿を更新し編集履歴が記録される")
        void 投稿を更新し編集履歴が記録される() {
            // given
            TimelinePostEntity post = createPost();
            UpdatePostRequest req = new UpdatePostRequest("更新内容");
            PostResponse expected = createPostResponse();

            LocalDateTime written = LocalDateTime.of(2026, 12, 23, 10, 0);
            given(postRepository.updateContentIfUnchanged(POST_ID, "更新内容", 0)).willReturn(1);
            given(postRepository.findUpdatedAt(POST_ID)).willReturn(Optional.of(written));
            given(editRepository.save(any(TimelinePostEditEntity.class)))
                    .willReturn(TimelinePostEditEntity.builder().build());
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            PostResponse result = timelinePostService.updatePost(
                    reachable(post, TimelinePostAccessGuard.ManagementOperation.EDIT), req, USER_ID);

            // then: 投稿は取り直さず（findById・save を呼ばない）、変える列だけを取得時の編集回数を条件に書く。
            // 応答の更新日時は書いた後の DB の値
            assertThat(result).usingRecursiveComparison().ignoringFields("audit").isEqualTo(expected);
            assertThat(result.getAudit().updatedAt()).isEqualTo(written);
            assertThat(result.getAudit().createdAt()).isEqualTo(expected.getAudit().createdAt());
            ArgumentCaptor<TimelinePostEditEntity> edit = ArgumentCaptor.forClass(TimelinePostEditEntity.class);
            verify(editRepository).save(edit.capture());
            assertThat(edit.getValue().getContentBefore()).isEqualTo("テスト投稿");
            assertThat(post.getContent()).isEqualTo("更新内容");
            assertThat(post.getEditCount()).isEqualTo((short) 1);
            then(postRepository).should(never()).findById(anyLong());
            then(postRepository).should(never()).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("異常系: 並行して削除されていれば（条件付き UPDATE が 0 行・未削除の行が無い）不在と同じ 404 で、編集履歴を残さない")
        void 並行削除なら404() {
            TimelinePostEntity post = createPost();
            given(postRepository.updateContentIfUnchanged(POST_ID, "更新", 0)).willReturn(0);
            given(postRepository.findLiveStatus(POST_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> timelinePostService.updatePost(
                    reachable(post, TimelinePostAccessGuard.ManagementOperation.EDIT),
                    new UpdatePostRequest("更新"), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
            then(editRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("異常系: 到達判定の後に HIDDEN になっていれば（0 行・状態 HIDDEN）403 TIMELINE_002 で、編集履歴を残さない")
        void 判定後にHIDDENなら403() {
            TimelinePostEntity post = createPost();
            given(postRepository.updateContentIfUnchanged(POST_ID, "更新", 0)).willReturn(0);
            given(postRepository.findLiveStatus(POST_ID)).willReturn(Optional.of("HIDDEN"));

            assertThatThrownBy(() -> timelinePostService.updatePost(
                    reachable(post, TimelinePostAccessGuard.ManagementOperation.EDIT),
                    new UpdatePostRequest("更新"), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.NOT_POST_OWNER));
            then(editRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("異常系: 取得後に他の編集が入っていれば（0 行・状態は公開のまま）409 COMMON_003 で、編集履歴を残さない")
        void 並行編集なら409() {
            TimelinePostEntity post = createPost();
            given(postRepository.updateContentIfUnchanged(POST_ID, "更新", 0)).willReturn(0);
            given(postRepository.findLiveStatus(POST_ID)).willReturn(Optional.of("PUBLISHED"));

            assertThatThrownBy(() -> timelinePostService.updatePost(
                    reachable(post, TimelinePostAccessGuard.ManagementOperation.EDIT),
                    new UpdatePostRequest("更新"), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_003));
            then(editRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("異常系: 別の管理操作の到達判定の結果では編集できない（削除の判定は所属を外れた本人も通すため）")
        void 別操作の到達判定は流用できない() {
            TimelinePostEntity post = createPost();

            assertThatThrownBy(() -> timelinePostService.updatePost(
                    reachable(post, TimelinePostAccessGuard.ManagementOperation.DELETE),
                    new UpdatePostRequest("更新"), USER_ID))
                    .isInstanceOf(IllegalArgumentException.class);
            then(postRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("異常系: 他人の投稿を更新しようとするとエラー")
        void 他人の投稿を更新しようとするとエラー() {
            // given
            TimelinePostEntity post = createPost();
            UpdatePostRequest req = new UpdatePostRequest("更新");
            // 認可根治 Wave7: 所有者判定は TimelinePostAccessGuard へ委譲されるためスタブする
            org.mockito.BDDMockito.willThrow(new BusinessException(TimelineErrorCode.NOT_POST_OWNER))
                    .given(postAccessGuard).checkCanEdit(OTHER_USER_ID, post);

            // when & then
            assertThatThrownBy(() -> timelinePostService.updatePost(
                    reachable(post, TimelinePostAccessGuard.ManagementOperation.EDIT), req, OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.NOT_POST_OWNER));
        }

        @Test
        @DisplayName("異常系: 空コンテンツで更新しようとするとエラー")
        void 空コンテンツで更新しようとするとエラー() {
            // given
            TimelinePostEntity post = createPost();
            UpdatePostRequest req = new UpdatePostRequest("");

            // when & then
            assertThatThrownBy(() -> timelinePostService.updatePost(
                    reachable(post, TimelinePostAccessGuard.ManagementOperation.EDIT), req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.EMPTY_POST_CONTENT));
        }
    }

    // ========================================
    // deletePost
    // ========================================
    @Nested
    @DisplayName("deletePost")
    class DeletePost {

        @Test
        @DisplayName("正常系: 投稿を論理削除できる")
        void 投稿を論理削除できる() {
            // given
            TimelinePostEntity post = createPost();
            given(postRepository.softDeleteIfNotDeleted(POST_ID)).willReturn(1);
            // F13 Phase 4-γ: 添付ファイルなしの場合
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of());

            // when
            timelinePostService.deletePost(reachable(post, TimelinePostAccessGuard.ManagementOperation.DELETE), USER_ID);

            // then: 投稿は取り直さず、条件付き UPDATE で論理削除する
            verify(postRepository).softDeleteIfNotDeleted(POST_ID);
            assertThat(post.getDeletedAt()).isNotNull();
            assertThat(post.getStatus()).isEqualTo(PostStatus.DELETED);
            then(postRepository).should(never()).findById(anyLong());
            then(postRepository).should(never()).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("異常系: 他人の投稿は削除できない")
        void 他人の投稿は削除できない() {
            // given
            TimelinePostEntity post = createPost();
            // 認可根治 Wave7: 所有者判定は TimelinePostAccessGuard へ委譲される（先にスローするため
            // attachmentRepository は呼ばれない）
            org.mockito.BDDMockito.willThrow(new BusinessException(TimelineErrorCode.NOT_POST_OWNER))
                    .given(postAccessGuard).checkCanDelete(OTHER_USER_ID, post);

            // when & then
            assertThatThrownBy(() -> timelinePostService.deletePost(reachable(post, TimelinePostAccessGuard.ManagementOperation.DELETE), OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.NOT_POST_OWNER));
        }

        /** 指定 parentId を親に持つ返信投稿を作る（削除対象）。 */
        private TimelinePostEntity createReply(Long parentId) {
            return TimelinePostEntity.builder()
                    .scopeType(PostScopeType.PUBLIC)
                    .scopeId(0L)
                    .userId(USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("返信")
                    .parentId(parentId)
                    .status(PostStatus.PUBLISHED)
                    .build();
        }

        /** 指定 replyCount を持つ親投稿を作る。 */
        private TimelinePostEntity createParentWithReplyCount(int replyCount) {
            return TimelinePostEntity.builder()
                    .scopeType(PostScopeType.PUBLIC)
                    .scopeId(0L)
                    .userId(USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("親投稿")
                    .status(PostStatus.PUBLISHED)
                    .replyCount(replyCount)
                    .build();
        }

        @Test
        @DisplayName("AC-A: 返信を削除すると親投稿のreply_countが-1される（作成時+1と対称）")
        void AC_A_返信削除で親のリプライ数がデクリメントされる() {
            // given: 親は reply_count=1、その返信を削除する
            Long parentId = 10L;
            TimelinePostEntity reply = createReply(parentId);
            TimelinePostEntity parent = createParentWithReplyCount(1);
            given(postRepository.findById(parentId)).willReturn(Optional.of(parent));
            given(postRepository.softDeleteIfNotDeleted(POST_ID)).willReturn(1);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of());

            // when
            timelinePostService.deletePost(reachable(reply, TimelinePostAccessGuard.ManagementOperation.DELETE), USER_ID);

            // then: 親の reply_count が 1 → 0 に減算され、親が保存される
            assertThat(parent.getReplyCount()).isEqualTo(0);
            verify(postRepository).save(parent);
        }

        @Test
        @DisplayName("AC-B: 既に削除済みの返信を再削除しても親のreply_countは二重に減らない（冪等）")
        void AC_B_削除済み返信の再削除で二重デクリメントしない() {
            // given: 到達判定の後に並行して削除された返信。条件付き UPDATE（deleted_at IS NULL）が 0 行になるので
            // 2 度目の削除は POST_NOT_FOUND となり、親デクリメントには到達しない。
            TimelinePostEntity reply = createReply(10L);
            given(postRepository.softDeleteIfNotDeleted(POST_ID)).willReturn(0);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of());

            // when & then
            assertThatThrownBy(() -> timelinePostService.deletePost(reachable(reply, TimelinePostAccessGuard.ManagementOperation.DELETE), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
            // 親の取得・save（デクリメント）は一切走らない
            then(postRepository).should(org.mockito.Mockito.never()).findById(anyLong());
            then(postRepository).should(org.mockito.Mockito.never()).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("AC-C: 返信でない通常投稿の削除は他投稿のreply_countに影響しない")
        void AC_C_通常投稿の削除は親デクリメントを行わない() {
            // given: parentId=null の通常投稿
            TimelinePostEntity post = createPost();
            given(postRepository.softDeleteIfNotDeleted(POST_ID)).willReturn(1);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of());

            // when
            timelinePostService.deletePost(reachable(post, TimelinePostAccessGuard.ManagementOperation.DELETE), USER_ID);

            // then: findById は呼ばない（削除対象は到達判定の結果を使い、親デクリメント用の lookup も無い）、
            // 書き込みは削除対象自身の条件付き UPDATE の 1 回のみ
            verify(postRepository, never()).findById(anyLong());
            verify(postRepository, never()).save(any(TimelinePostEntity.class));
            verify(postRepository, org.mockito.Mockito.times(1)).softDeleteIfNotDeleted(POST_ID);
        }

        @Test
        @DisplayName("AC-D: 親のreply_countが既に0でも返信削除で負数にならない（0でクランプ）")
        void AC_D_親リプライ数0で返信削除しても負数にならない() {
            // given: 親の reply_count が既に 0（整合ズレ状態）
            Long parentId = 10L;
            TimelinePostEntity reply = createReply(parentId);
            TimelinePostEntity parent = createParentWithReplyCount(0);
            given(postRepository.findById(parentId)).willReturn(Optional.of(parent));
            given(postRepository.softDeleteIfNotDeleted(POST_ID)).willReturn(1);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of());

            // when
            timelinePostService.deletePost(reachable(reply, TimelinePostAccessGuard.ManagementOperation.DELETE), USER_ID);

            // then: -1 にならず 0 でクランプされる
            assertThat(parent.getReplyCount()).isEqualTo(0);
        }

        @Test
        @DisplayName("AC-E: 親が既に削除済みでも返信削除は例外を投げない（減算スキップ）")
        void AC_E_親削除済みでも返信削除は安全() {
            // given: 親は削除済みで findById が空を返す
            Long parentId = 10L;
            TimelinePostEntity reply = createReply(parentId);
            given(postRepository.findById(parentId)).willReturn(Optional.empty());
            given(postRepository.softDeleteIfNotDeleted(POST_ID)).willReturn(1);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of());

            // when & then: 例外を投げず、返信自身は削除される
            org.assertj.core.api.Assertions.assertThatCode(
                    () -> timelinePostService.deletePost(reachable(reply, TimelinePostAccessGuard.ManagementOperation.DELETE), USER_ID))
                    .doesNotThrowAnyException();
            verify(postRepository).softDeleteIfNotDeleted(POST_ID);
        }
    }

    // ========================================
    // getFeed
    // ========================================
    @Nested
    @DisplayName("getFeed")
    class GetFeed {

        @Test
        @DisplayName("正常系: スコープ別フィードを取得できる")
        void スコープ別フィードを取得できる() {
            // given
            List<TimelinePostEntity> posts = List.of(createPost());
            List<PostResponse> expected = List.of(createPostResponse());

            given(postRepository.findFeedByScopeType(eq(PostScopeType.PUBLIC), eq(0L), any(PageRequest.class)))
                    .willReturn(posts);
            given(timelineMapper.toPostResponseList(posts)).willReturn(expected);

            // when
            List<PostResponse> result = timelinePostService.getFeed("PUBLIC", 0L, null, 10, USER_ID);

            // then
            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("TEAM feedはMANAGE_POSTS権限がなくても閲覧できる")
        void teamFeedRemainsReadableWithoutManagePosts() {
            Long teamId = 10L;
            TimelinePostEntity post = TimelinePostEntity.builder()
                    .id(1L)
                    .scopeType(PostScopeType.TEAM)
                    .scopeId(teamId)
                    .userId(USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("team post")
                    .status(PostStatus.PUBLISHED)
                    .build();
            PostResponse response = rawFeedPost(1L, "TEAM", teamId, USER_ID, "USER", null);
            given(postRepository.findFeedByScopeType(eq(PostScopeType.TEAM), eq(teamId), any(PageRequest.class)))
                    .willReturn(List.of(post));
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of(response));
            stubAllResolversEmpty();

            List<PostResponse> result = timelinePostService.getFeed("TEAM", teamId, null, 10, USER_ID);

            assertThat(result).hasSize(1);
            verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, teamId, "TEAM");
        }

        @Test
        @DisplayName("正常系: sizeが0以下の場合はデフォルトサイズ20件で取得する")
        void sizeが0以下の場合はデフォルトサイズで取得する() {
            // given
            given(postRepository.findFeedByScopeType(eq(PostScopeType.PUBLIC), eq(0L), any(PageRequest.class)))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when
            timelinePostService.getFeed("PUBLIC", 0L, null, 0, USER_ID);

            // then
            verify(postRepository).findFeedByScopeType(eq(PostScopeType.PUBLIC), eq(0L), eq(PageRequest.of(0, 20)));
        }

        @Test
        @DisplayName("正常系: VILLAGEスコープはscopeVillageIdで絞り込まれる（現役メンバーのみ）")
        void VILLAGEスコープはscopeVillageIdで絞り込まれる() {
            // given
            UUID villageId = UUID.randomUUID();
            List<TimelinePostEntity> posts = List.of(createPost());
            List<PostResponse> expected = List.of(createPostResponse());

            given(postingIdentityService.isUserVillageMember(villageId, USER_ID)).willReturn(true);
            given(postRepository.findFeedByVillageId(eq(villageId), any(PageRequest.class)))
                    .willReturn(posts);
            given(timelineMapper.toPostResponseList(posts)).willReturn(expected);

            // when
            List<PostResponse> result = timelinePostService.getFeed("VILLAGE", 0L, villageId, 20, USER_ID);

            // then
            assertThat(result).hasSize(1);
            verify(postRepository).findFeedByVillageId(eq(villageId), any(PageRequest.class));
        }

        @Test
        @DisplayName("正常系: VILLAGEスコープでscopeVillageIdがnullの場合は空リストを返す")
        void VILLAGEスコープでscopeVillageIdがnullの場合は空リストを返す() {
            // when
            List<PostResponse> result = timelinePostService.getFeed("VILLAGE", 0L, null, 20, USER_ID);

            // then
            assertThat(result).isEmpty();
            verify(postRepository, org.mockito.Mockito.never())
                    .findFeedByVillageId(any(), any());
        }

        @Test
        @DisplayName("異常系[認可根治Wave3-B7t]: VILLAGEスコープで非メンバーはVILLAGE_007（NOT_MEMBER）")
        void VILLAGEスコープで非メンバーはNOT_MEMBER() {
            // given
            UUID villageId = UUID.randomUUID();
            given(postingIdentityService.isUserVillageMember(villageId, USER_ID)).willReturn(false);

            // when & then
            assertThatThrownBy(() -> timelinePostService.getFeed("VILLAGE", 0L, villageId, 20, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(com.mannschaft.app.village.VillageErrorCode.NOT_MEMBER));
            then(postRepository).should(org.mockito.Mockito.never()).findFeedByVillageId(any(), any());
        }

        @Test
        @DisplayName("異常系[認可根治Wave3-B7t]: TEAMスコープで非メンバーは403（COMMON_002）")
        void TEAMスコープで非メンバーは403() {
            // given
            Long teamId = 50L;
            org.mockito.Mockito.doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, teamId, "TEAM");

            // when & then
            assertThatThrownBy(() -> timelinePostService.getFeed("TEAM", teamId, null, 20, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            then(postRepository).should(org.mockito.Mockito.never())
                    .findFeedByScopeType(any(), any(), any());
        }
    }

    // ========================================
    // getMyFeed（個人集約タイムライン enrich）
    // ========================================
    @Nested
    @DisplayName("getMyFeed enrich（投稿元・著者・代理主体の付与）")
    class GetMyFeedEnrich {

        private static final Long TEAM_ID = 50L;
        private static final Long ORG_ID = 70L;

        /** enrich 前の生 PostResponse（生 ID のみ・name/slug/user/postedAs 未設定）を作る。 */
        private PostResponse rawPost(long id, String scopeType, Long scopeId,
                                     Long userId, String postedAsType, Long postedAsId) {
            return PostResponse.builder()
                    .id(id)
                    .scope(new PostResponse.PostScopeDto(scopeType, scopeId))
                    .author(new PostResponse.PostAuthorDto(userId, null, postedAsType, postedAsId))
                    .content(new PostResponse.PostContentDto("本文", null, null, "PUBLISHED", null, false))
                    .stats(new PostResponse.PostStatsDto(0, 0, 0, (short) 0, (short) 0))
                    .audit(new PostResponse.PostAuditDto(LocalDateTime.now(), LocalDateTime.now()))
                    .build();
        }

        /** membership・repo・mapper の共通スタブ（mapper は与えた raw リストをそのまま返す）。 */
        private void givenFeed(List<PostResponse> rawPosts) {
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(TEAM_ID));
            given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(TEAM_ID))).willReturn(Set.of(TEAM_ID));
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of(ORG_ID));
            given(postRepository.findMyFeed(anyList(), anyList(), anyList(), anyList(), anyList(), anyList(), any(), any(PageRequest.class)))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(rawPosts);
        }

        @Test
        @DisplayName("AC-1: TEAM発にteamName+slug、ORG発にorgName+slugが付与される")
        void AC1_投稿元のname_slugが付与される() {
            // given
            PostResponse teamPost = rawPost(1L, "TEAM", TEAM_ID, 100L, "USER", null);
            PostResponse orgPost = rawPost(2L, "ORGANIZATION", ORG_ID, 101L, "USER", null);
            givenFeed(List.of(teamPost, orgPost));

            given(nameResolverService.resolveTeamNames(anySet())).willReturn(Map.of(TEAM_ID, "チームA"));
            given(nameResolverService.resolveOrganizationNames(anySet())).willReturn(Map.of(ORG_ID, "組織B"));
            given(teamService.getSlugsByIds(anySet())).willReturn(Map.of(TEAM_ID, "team-a"));
            given(organizationService.getSlugsByIds(anySet())).willReturn(Map.of(ORG_ID, "org-b"));
            given(nameResolverService.resolveTeamIconUrls(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveOrganizationIconUrls(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveUserDisplayNames(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveUserAvatarUrls(anySet())).willReturn(Map.of());

            // when
            List<PostResponse> result = timelinePostService.getMyFeed(USER_ID, null, 20);

            // then
            assertThat(result).hasSize(2);
            assertThat(result.get(0).getScope().name()).isEqualTo("チームA");
            assertThat(result.get(0).getScope().slug()).isEqualTo("team-a");
            assertThat(result.get(1).getScope().name()).isEqualTo("組織B");
            assertThat(result.get(1).getScope().slug()).isEqualTo("org-b");
        }

        @Test
        @DisplayName("AC-2: 著者 user{displayName, avatarUrl} が付与される")
        void AC2_著者のuserが付与される() {
            // given
            PostResponse teamPost = rawPost(1L, "TEAM", TEAM_ID, 100L, "USER", null);
            givenFeed(List.of(teamPost));

            given(nameResolverService.resolveTeamNames(anySet())).willReturn(Map.of(TEAM_ID, "チームA"));
            given(nameResolverService.resolveOrganizationNames(anySet())).willReturn(Map.of());
            given(teamService.getSlugsByIds(anySet())).willReturn(Map.of(TEAM_ID, "team-a"));
            given(organizationService.getSlugsByIds(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveTeamIconUrls(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveOrganizationIconUrls(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveUserDisplayNames(anySet())).willReturn(Map.of(100L, "山田太郎"));
            given(nameResolverService.resolveUserAvatarUrls(anySet()))
                    .willReturn(Map.of(100L, "https://cdn/avatar.png"));

            // when
            List<PostResponse> result = timelinePostService.getMyFeed(USER_ID, null, 20);

            // then
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getUser()).isNotNull();
            assertThat(result.get(0).getUser().id()).isEqualTo(100L);
            assertThat(result.get(0).getUser().displayName()).isEqualTo("山田太郎");
            assertThat(result.get(0).getUser().avatarUrl()).isEqualTo("https://cdn/avatar.png");
        }

        @Test
        @DisplayName("AC-3: postedAs=TEAM で代理主体名/ロゴが付与され、USER は null")
        void AC3_代理主体が付与されUSERはnull() {
            // given: 1件は TEAM 代理投稿、1件は USER 投稿
            Long proxyTeamId = 55L;
            PostResponse proxyPost = rawPost(1L, "TEAM", TEAM_ID, 100L, "TEAM", proxyTeamId);
            PostResponse userPost = rawPost(2L, "TEAM", TEAM_ID, 101L, "USER", null);
            givenFeed(List.of(proxyPost, userPost));

            given(nameResolverService.resolveTeamNames(anySet()))
                    .willReturn(Map.of(TEAM_ID, "チームA", proxyTeamId, "代理チーム"));
            given(nameResolverService.resolveOrganizationNames(anySet())).willReturn(Map.of());
            given(teamService.getSlugsByIds(anySet())).willReturn(Map.of(TEAM_ID, "team-a"));
            given(organizationService.getSlugsByIds(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveTeamIconUrls(anySet()))
                    .willReturn(Map.of(proxyTeamId, "https://cdn/logo.png"));
            given(nameResolverService.resolveOrganizationIconUrls(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveUserDisplayNames(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveUserAvatarUrls(anySet())).willReturn(Map.of());

            // when
            List<PostResponse> result = timelinePostService.getMyFeed(USER_ID, null, 20);

            // then
            assertThat(result.get(0).getPostedAs()).isNotNull();
            assertThat(result.get(0).getPostedAs().type()).isEqualTo("TEAM");
            assertThat(result.get(0).getPostedAs().id()).isEqualTo(proxyTeamId);
            assertThat(result.get(0).getPostedAs().name()).isEqualTo("代理チーム");
            assertThat(result.get(0).getPostedAs().displayName()).isEqualTo("代理チーム");
            assertThat(result.get(0).getPostedAs().logoUrl()).isEqualTo("https://cdn/logo.png");
            // USER 投稿は postedAs 無し
            assertThat(result.get(1).getPostedAs()).isNull();
        }

        @Test
        @DisplayName("AC-4: 投稿N件でも各バッチ解決は種別ごとに1回だけ呼ばれる（N+1回避）")
        void AC4_バッチ解決は種別ごとに1回のみ() {
            // given: 3件（別々のチーム・別々の著者）
            List<PostResponse> raws = List.of(
                    rawPost(1L, "TEAM", 51L, 100L, "USER", null),
                    rawPost(2L, "TEAM", 52L, 101L, "USER", null),
                    rawPost(3L, "TEAM", 53L, 102L, "USER", null));
            givenFeed(raws);

            given(nameResolverService.resolveTeamNames(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveOrganizationNames(anySet())).willReturn(Map.of());
            given(teamService.getSlugsByIds(anySet())).willReturn(Map.of());
            given(organizationService.getSlugsByIds(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveTeamIconUrls(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveOrganizationIconUrls(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveUserDisplayNames(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveUserAvatarUrls(anySet())).willReturn(Map.of());

            // when
            timelinePostService.getMyFeed(USER_ID, null, 20);

            // then: 各解決メソッドは 3 投稿分ではなく 1 回のみ呼ばれる
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveTeamNames(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveOrganizationNames(anySet());
            verify(teamService, org.mockito.Mockito.times(1)).getSlugsByIds(anySet());
            verify(organizationService, org.mockito.Mockito.times(1)).getSlugsByIds(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveTeamIconUrls(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveOrganizationIconUrls(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveUserDisplayNames(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveUserAvatarUrls(anySet());
            // 著者IDの和集合（100/101/102）が 1 回で渡ること
            ArgumentCaptor<Set<Long>> cap = ArgumentCaptor.forClass(Set.class);
            verify(nameResolverService).resolveUserDisplayNames(cap.capture());
            assertThat(cap.getValue()).containsExactlyInAnyOrder(100L, 101L, 102L);
        }

        @Test
        @DisplayName("AC-5: 退会/削除で名前解決できない場合は既定文言へフォールバック（例外なし）")
        void AC5_フォールバックで例外を投げない() {
            // given: 全解決マップが空（team削除・user退会を模す）
            PostResponse teamPost = rawPost(1L, "TEAM", TEAM_ID, 100L, "USER", null);
            givenFeed(List.of(teamPost));

            given(nameResolverService.resolveTeamNames(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveOrganizationNames(anySet())).willReturn(Map.of());
            given(teamService.getSlugsByIds(anySet())).willReturn(Map.of());
            given(organizationService.getSlugsByIds(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveTeamIconUrls(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveOrganizationIconUrls(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveUserDisplayNames(anySet())).willReturn(Map.of());
            given(nameResolverService.resolveUserAvatarUrls(anySet())).willReturn(Map.of());

            // when
            List<PostResponse> result = timelinePostService.getMyFeed(USER_ID, null, 20);

            // then: フォールバック文言・slug/avatar は null・例外なし
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getScope().name()).isEqualTo("不明なチーム");
            assertThat(result.get(0).getScope().slug()).isNull();
            assertThat(result.get(0).getUser().displayName()).isEqualTo("不明なユーザー");
            assertThat(result.get(0).getUser().avatarUrl()).isNull();
        }

        @Test
        @DisplayName("正常系: 所属が空なら repo を叩かず空リスト（enrich も走らない）")
        void 所属が空なら空リスト() {
            // given
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of());
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());

            // when
            List<PostResponse> result = timelinePostService.getMyFeed(USER_ID, null, 20);

            // then
            assertThat(result).isEmpty();
            verify(postRepository, org.mockito.Mockito.never())
                    .findMyFeed(anyList(), anyList(), anyList(), anyList(), anyList(), anyList(), any(), any(PageRequest.class));
            then(nameResolverService).shouldHaveNoInteractions();
        }
    }

        @Test
        @DisplayName("AC-村のみ: TEAM/ORG 非所属でも現役村 ID を解決して個人集約フィードに含める")
        void 村のみ所属でも現役村IDを解決する() {
            // given: TEAM/ORG が空でも、退村・BAN 済みを除外する村の現役所属は存在する。
            UUID villageId = UUID.randomUUID();
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of());
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
            given(postingIdentityService.getActiveVillageIdsByUser(USER_ID)).willReturn(List.of(villageId));

            // when
            timelinePostService.getMyFeed(USER_ID, null, 20);

            // then: 実装は VILLAGE の scopeVillageId IN 条件へ渡す村 ID を必ず解決する。
            verify(postingIdentityService).getActiveVillageIdsByUser(USER_ID);
        }
    // ========================================
    // togglePin
    // ========================================
    @Nested
    @DisplayName("togglePin")
    class TogglePin {

        @Test
        @DisplayName("正常系: ピン留め状態を切り替えられる")
        void ピン留め状態を切り替えられる() {
            // given
            TimelinePostEntity post = createPost();
            PostResponse expected = createPostResponse();

            LocalDateTime written = LocalDateTime.of(2026, 12, 23, 10, 0);
            given(postRepository.updatePinnedIfNotDeleted(POST_ID, true)).willReturn(1);
            given(postRepository.findUpdatedAt(POST_ID)).willReturn(Optional.of(written));
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            PostResponse result = timelinePostService.togglePin(reachable(post, TimelinePostAccessGuard.ManagementOperation.PIN), true, USER_ID);

            // then: 投稿は取り直さず、条件付き UPDATE で書く。応答の更新日時は書いた後の DB の値
            assertThat(result).usingRecursiveComparison().ignoringFields("audit").isEqualTo(expected);
            assertThat(result.getAudit().updatedAt()).isEqualTo(written);
            assertThat(post.getIsPinned()).isTrue();
            then(postRepository).should(never()).findById(anyLong());
            then(postRepository).should(never()).save(any(TimelinePostEntity.class));
        }

        @Test
        @DisplayName("異常系: 並行して削除されていれば（条件付き UPDATE が 0 行）不在と同じ 404")
        void 並行削除なら404() {
            TimelinePostEntity post = createPost();
            given(postRepository.updatePinnedIfNotDeleted(POST_ID, true)).willReturn(0);

            assertThatThrownBy(() -> timelinePostService.togglePin(reachable(post, TimelinePostAccessGuard.ManagementOperation.PIN), true, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
            assertThat(post.getIsPinned()).isFalse();
        }
    }

    // ========================================
    // searchPosts
    // ========================================
    @Nested
    @DisplayName("searchPosts")
    class SearchPosts {

        @Test
        @DisplayName("正常系: キーワードで投稿を検索できる（可視scope絞り込み込みでリポジトリへ委譲）")
        void キーワードで投稿を検索できる() {
            // given: 所属チーム/組織を持つユーザー
            Long teamId = 50L;
            Long orgId = 70L;
            List<TimelinePostEntity> posts = List.of(createPost());
            List<PostResponse> expected = List.of(createPostResponse());

            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(teamId));
            given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(teamId))).willReturn(Set.of(teamId));
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of(orgId));
            given(postRepository.searchByKeyword(
                    eq("テスト"), eq(List.of(teamId)), eq(List.of(orgId)), anyList(), anyList(), eq(USER_ID), eq(10)))
                    .willReturn(posts);
            given(timelineMapper.toPostResponseList(posts)).willReturn(expected);

            // when
            List<PostResponse> result = timelinePostService.searchPosts("テスト", 10, USER_ID);

            // then
            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("正常系: limitが0以下の場合はデフォルトサイズ20で検索する")
        void limitが0以下の場合はデフォルトサイズで検索する() {
            // given
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of());
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
            given(postRepository.searchByKeyword(
                    eq("テスト"), eq(List.of(-1L)), eq(List.of(-1L)), anyList(), anyList(), eq(USER_ID), eq(20)))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when
            timelinePostService.searchPosts("テスト", 0, USER_ID);

            // then
            verify(postRepository).searchByKeyword(eq("テスト"), eq(List.of(-1L)), eq(List.of(-1L)), anyList(), anyList(), eq(USER_ID), eq(20));
        }

        @Test
        @DisplayName("正常系[認可根治Wave3-B7t]: 所属が空でもIN()エラーにせずダミー値(-1L)で検索する")
        void 所属が空でもダミー値で安全に検索する() {
            // given: 所属チーム/組織ゼロのユーザー
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of());
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
            given(postRepository.searchByKeyword(any(), anyList(), anyList(), anyList(), anyList(), any(), anyInt()))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when & then: 例外を投げない（PUBLIC/PERSONAL自分投稿は引き続き検索される）
            org.assertj.core.api.Assertions.assertThatCode(
                    () -> timelinePostService.searchPosts("テスト", 10, USER_ID))
                    .doesNotThrowAnyException();
            verify(postRepository).searchByKeyword(eq("テスト"), eq(List.of(-1L)), eq(List.of(-1L)), anyList(), anyList(), eq(USER_ID), eq(10));
        }
    }

    // ========================================
    // getPostDetail
    // ========================================
    @Nested
    @DisplayName("getPostDetail")
    class GetPostDetail {

        @Test
        @DisplayName("正常系: 投稿詳細を取得できる")
        void 投稿詳細を取得できる() {
            // given
            TimelinePostEntity post = createPost();
            List<TimelinePostAttachmentEntity> attachments = List.of();
            List<AttachmentResponse> attachmentResponses = List.of();

            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(true);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(attachments);
            given(pollService.getPollByPostId(POST_ID, USER_ID)).willReturn(null);

            // when
            PostDetailResponse result = timelinePostService.getPostDetail(POST_ID, USER_ID);

            // then
            assertThat(result).isNotNull();
            assertThat(result.getContent().content()).isEqualTo("テスト投稿");
            assertThat(result.getAuthor().userId()).isEqualTo(USER_ID);
        }

        // リアクションサマリーテストは絵文字リアクション機能（countByPostIdGroupByEmoji）実装時に追加予定

        @Test
        @DisplayName("異常系: 投稿が存在しない場合はエラー")
        void 投稿が存在しない場合はエラー() {
            // given
            given(postRepository.findById(POST_ID)).willReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> timelinePostService.getPostDetail(POST_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
        }

        @Test
        @DisplayName("AC-13: recentReplies は会話の古い順（createdAt昇順）・先頭最大5件に切られ enrich される")
        void AC13_recentRepliesが含まれる() {
            // given: 親投稿。返信は 6 件以上存在するが、詳細は先頭5件のみプレビューする。
            // 単体テストではリポジトリ mock が LIMIT を適用しないため、
            // 「PageRequest.of(0,5) で問い合わせる」ことで DB 側 LIMIT 5 を強制する契約を検証する。
            // mock 返却は LIMIT 5 の DB 結果を模し、ASC 先頭5件（id/createdAt 昇順の 11..15）とする。
            TimelinePostEntity post = createPost();
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(true);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of());
            given(pollService.getPollByPostId(POST_ID, USER_ID)).willReturn(null);

            // DB は createdAt 昇順・先頭5件（id 11〜15）を返す。id=16 の6件目は LIMIT 5 で含まれない。
            List<TimelinePostEntity> firstFiveEntities = List.of(
                    createPost(), createPost(), createPost(), createPost(), createPost());
            given(postRepository.findRepliesByParentId(eq(POST_ID), eq(PageRequest.of(0, 5))))
                    .willReturn(firstFiveEntities);
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of(
                    rawFeedPost(11L, "TEAM", 50L, 100L, "USER", null),
                    rawFeedPost(12L, "TEAM", 50L, 101L, "USER", null),
                    rawFeedPost(13L, "TEAM", 50L, 102L, "USER", null),
                    rawFeedPost(14L, "TEAM", 50L, 103L, "USER", null),
                    rawFeedPost(15L, "TEAM", 50L, 104L, "USER", null)));
            stubAllResolversEmpty();
            given(nameResolverService.resolveUserDisplayNames(anySet()))
                    .willReturn(Map.of(100L, "返信者A"));

            // when
            PostDetailResponse result = timelinePostService.getPostDetail(POST_ID, USER_ID);

            // then: 先頭5件に切られる（6件目 id=16 は含まれない）
            assertThat(result.getRecentReplies()).isNotNull();
            assertThat(result.getRecentReplies()).hasSize(5);
            assertThat(result.getRecentReplies()).extracting(PostResponse::getId)
                    .doesNotContain(16L);
            // 会話の古い順（createdAt昇順＝id 11→15）で並ぶこと（順序が保たれる）
            assertThat(result.getRecentReplies()).extracting(PostResponse::getId)
                    .containsExactly(11L, 12L, 13L, 14L, 15L);
            // enrich が適用されている（著者名の付与）
            assertThat(result.getRecentReplies().get(0).getUser()).isNotNull();
            assertThat(result.getRecentReplies().get(0).getUser().displayName()).isEqualTo("返信者A");
            // 先頭5件に制限するため PageRequest(0,5) で取得すること（DB 側 LIMIT が上限の実体）
            verify(postRepository).findRepliesByParentId(eq(POST_ID), eq(PageRequest.of(0, 5)));
        }

        // ----------------------------------------
        // 認可根治 Wave3-B7t: BOLA 対策（post自身のscopeでmembership検証）
        // ----------------------------------------

        private TimelinePostEntity scopedPost(PostScopeType scopeType, Long scopeId, UUID villageId, Long ownerId) {
            return TimelinePostEntity.builder()
                    .scopeType(scopeType)
                    .scopeId(scopeId)
                    .scopeVillageId(villageId)
                    .userId(ownerId)
                    .postedAsType(PostedAsType.USER)
                    .content("scoped")
                    .status(PostStatus.PUBLISHED)
                    .build();
        }

        @Test
        @DisplayName("異常系[BOLA]: TEAMスコープ投稿を非メンバーが取得するとPOST_NOT_FOUND（404）")
        void TEAMスコープ投稿を非メンバーが取得するとPOST_NOT_FOUND() {
            // given
            Long teamId = 50L;
            TimelinePostEntity post = scopedPost(PostScopeType.TEAM, teamId, null, OTHER_USER_ID);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(false);

            // when & then
            assertThatThrownBy(() -> timelinePostService.getPostDetail(POST_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
        }

        @Test
        @DisplayName("正常系[BOLA]: TEAMスコープ投稿は正当メンバーが取得できる")
        void TEAMスコープ投稿は正当メンバーが取得できる() {
            // given
            Long teamId = 50L;
            TimelinePostEntity post = scopedPost(PostScopeType.TEAM, teamId, null, OTHER_USER_ID);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(true);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID)).willReturn(List.of());
            given(pollService.getPollByPostId(POST_ID, USER_ID)).willReturn(null);
            given(postRepository.findRepliesByParentId(eq(POST_ID), any())).willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when
            PostDetailResponse result = timelinePostService.getPostDetail(POST_ID, USER_ID);

            // then
            assertThat(result).isNotNull();
        }

        @Test
        @DisplayName("異常系[BOLA]: VILLAGEスコープ投稿を非メンバーが取得するとPOST_NOT_FOUND（404）")
        void VILLAGEスコープ投稿を非メンバーが取得するとPOST_NOT_FOUND() {
            // given
            UUID villageId = UUID.randomUUID();
            TimelinePostEntity post = scopedPost(PostScopeType.VILLAGE, 0L, villageId, OTHER_USER_ID);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(false);

            // when & then
            assertThatThrownBy(() -> timelinePostService.getPostDetail(POST_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
        }

        @Test
        @DisplayName("異常系[BOLA]: PERSONALスコープ投稿を本人以外が取得するとPOST_NOT_FOUND（404）")
        void PERSONALスコープ投稿を本人以外が取得するとPOST_NOT_FOUND() {
            // given
            given(postRepository.findById(POST_ID))
                    .willReturn(Optional.of(scopedPost(PostScopeType.PERSONAL, OTHER_USER_ID, null, OTHER_USER_ID)));

            // when & then
            assertThatThrownBy(() -> timelinePostService.getPostDetail(POST_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
        }

        @Test
        @DisplayName("正常系[BOLA]: PERSONALスコープ投稿は本人が取得できる")
        void PERSONALスコープ投稿は本人が取得できる() {
            // given
            TimelinePostEntity post = scopedPost(PostScopeType.PERSONAL, USER_ID, null, USER_ID);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(true);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID)).willReturn(List.of());
            given(pollService.getPollByPostId(POST_ID, USER_ID)).willReturn(null);
            given(postRepository.findRepliesByParentId(eq(POST_ID), any())).willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when
            PostDetailResponse result = timelinePostService.getPostDetail(POST_ID, USER_ID);

            // then
            assertThat(result).isNotNull();
        }
    }

    // ========================================
    // getUserPosts
    // ========================================
    @Nested
    @DisplayName("getUserPosts")
    class GetUserPosts {

        /** membershipService/postingIdentityService の空所属スタブ（ダミー -1L / nilUUID 前提）。 */
        private void givenCallerHasNoMemberships(Long callerUserId) {
            given(membershipService.getActiveTeamIdsByUser(callerUserId)).willReturn(List.of());
            given(membershipService.getActiveOrgIdsByUser(callerUserId)).willReturn(List.of());
            given(postingIdentityService.getActiveVillageIdsByUser(callerUserId)).willReturn(List.of());
        }

        @Test
        @DisplayName("正常系[認可根治Wave3-B7t]: 本人が自分の投稿一覧を取得できる（scope不問）")
        void 本人は自分の投稿一覧を取得できる() {
            // given: 自分が閲覧者（callerUserId == targetUserId）
            List<TimelinePostEntity> posts = List.of(createPost());
            List<PostResponse> expected = List.of(createPostResponse());
            givenCallerHasNoMemberships(USER_ID);

            given(postRepository.findByUserIdVisibleToCaller(
                    eq(USER_ID), eq(USER_ID), eq(List.of(-1L)), eq(List.of(-1L)), anyList(), anyList(), anyList(), org.mockito.ArgumentMatchers.anyBoolean(), any(PageRequest.class)))
                    .willReturn(posts);
            given(timelineMapper.toPostResponseList(posts)).willReturn(expected);

            // when
            List<PostResponse> result = timelinePostService.getUserPosts(USER_ID, 10, USER_ID);

            // then
            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("正常系: sizeが0以下の場合はデフォルトサイズで取得する")
        void sizeが0以下の場合はデフォルトサイズで取得する() {
            // given
            givenCallerHasNoMemberships(USER_ID);
            given(postRepository.findByUserIdVisibleToCaller(
                    eq(USER_ID), eq(USER_ID), eq(List.of(-1L)), eq(List.of(-1L)), anyList(), anyList(), anyList(), org.mockito.ArgumentMatchers.anyBoolean(), any(PageRequest.class)))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when
            timelinePostService.getUserPosts(USER_ID, 0, USER_ID);

            // then
            verify(postRepository).findByUserIdVisibleToCaller(
                    eq(USER_ID), eq(USER_ID), eq(List.of(-1L)), eq(List.of(-1L)), anyList(), anyList(), anyList(), org.mockito.ArgumentMatchers.anyBoolean(), eq(PageRequest.of(0, 20)));
        }

        @Test
        @DisplayName("正常系[認可根治Wave3-B7t/BOLA]: 他人が閲覧する場合は可視scopeをリポジトリへ渡す（自所属チーム）")
        void 他人が閲覧する場合は可視scopeを渡す() {
            // given: OTHER_USER_ID の投稿を USER_ID が閲覧。USER_ID は teamId=50 所属
            Long teamId = 50L;
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(teamId));
            given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(teamId))).willReturn(Set.of(teamId));
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
            given(postingIdentityService.getActiveVillageIdsByUser(USER_ID)).willReturn(List.of());
            given(postRepository.findByUserIdVisibleToCaller(
                    eq(OTHER_USER_ID), eq(USER_ID), eq(List.of(teamId)), eq(List.of(-1L)), anyList(), anyList(), anyList(), org.mockito.ArgumentMatchers.anyBoolean(), any(PageRequest.class)))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when
            timelinePostService.getUserPosts(OTHER_USER_ID, 10, USER_ID);

            // then: 呼び出し元の所属 teamId でリポジトリに絞り込みが渡ること（PERSONAL・非所属scopeはリポジトリ側で除外）
            verify(postRepository).findByUserIdVisibleToCaller(
                    eq(OTHER_USER_ID), eq(USER_ID), eq(List.of(teamId)), eq(List.of(-1L)), anyList(), anyList(), anyList(), org.mockito.ArgumentMatchers.anyBoolean(), any(PageRequest.class));
        }

        @Test
        @DisplayName("A3-5(H3): 閉鎖中は村の所属を照会せず、村の投稿を除く指定（excludeVillage=true）をリポジトリへ渡す")
        void 閉鎖中は村の投稿を除く() {
            given(extendedScopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of());
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
            given(postRepository.findByUserIdVisibleToCaller(
                    eq(OTHER_USER_ID), eq(USER_ID), anyList(), anyList(), anyList(), anyList(), anyList(),
                    eq(true), any(PageRequest.class))).willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            timelinePostService.getUserPosts(OTHER_USER_ID, 10, USER_ID);

            verify(postingIdentityService, org.mockito.Mockito.never()).getActiveVillageIdsByUser(any());
            verify(postRepository).findByUserIdVisibleToCaller(
                    eq(OTHER_USER_ID), eq(USER_ID), anyList(), anyList(), anyList(), anyList(), anyList(),
                    eq(true), any(PageRequest.class));
        }
    }

    // ========================================
    // getReplies
    // ========================================
    @Nested
    @DisplayName("getReplies")
    class GetReplies {

        @Test
        @DisplayName("正常系: リプライ一覧を取得できる（enrich 適用・カーソル対応）")
        void リプライ一覧を取得できる() {
            // given: 親投稿は PUBLIC スコープ（常に可視）
            Long parentId = 5L;
            TimelinePostEntity parent = createPost();
            List<TimelinePostEntity> replies = List.of(createPost());
            List<PostResponse> mapped = List.of(createPostResponse());

            given(postRepository.findById(parentId)).willReturn(Optional.of(parent));
            given(postVisibilityGuard.isVisible(parent, USER_ID)).willReturn(true);
            given(postRepository.findRepliesByParentIdAfterCursor(eq(parentId), any(), any(PageRequest.class)))
                    .willReturn(replies);
            given(timelineMapper.toPostResponseList(replies)).willReturn(mapped);

            // when
            List<PostResponse> result = timelinePostService.getReplies(parentId, null, 10, USER_ID);

            // then
            assertThat(result).hasSize(1);
            verify(postRepository).findRepliesByParentIdAfterCursor(
                    eq(parentId), isNull(), eq(PageRequest.of(0, 11)));
        }

        @Test
        @DisplayName("正常系: sizeが0以下の場合はデフォルトサイズで取得する")
        void sizeが0以下_デフォルトサイズ() {
            // given
            Long parentId = 5L;
            TimelinePostEntity parent = createPost();
            given(postRepository.findById(parentId)).willReturn(Optional.of(parent));
            given(postVisibilityGuard.isVisible(parent, USER_ID)).willReturn(true);
            given(postRepository.findRepliesByParentIdAfterCursor(eq(parentId), any(), any(PageRequest.class)))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when
            timelinePostService.getReplies(parentId, null, -1, USER_ID);

            // then
            verify(postRepository).findRepliesByParentIdAfterCursor(eq(parentId), isNull(), eq(PageRequest.of(0, 21)));
        }

        @Test
        @DisplayName("正常系: cursor 指定時はそのカーソルでリポジトリを呼ぶ")
        void cursor指定時はカーソルでリポジトリを呼ぶ() {
            // given
            Long parentId = 5L;
            Long cursor = 42L;
            TimelinePostEntity parent = createPost();
            given(postRepository.findById(parentId)).willReturn(Optional.of(parent));
            given(postVisibilityGuard.isVisible(parent, USER_ID)).willReturn(true);
            given(postRepository.findRepliesByParentIdAfterCursor(eq(parentId), eq(cursor), any(PageRequest.class)))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when
            timelinePostService.getReplies(parentId, cursor, 20, USER_ID);

            // then
            verify(postRepository).findRepliesByParentIdAfterCursor(eq(parentId), eq(cursor), eq(PageRequest.of(0, 21)));
        }

        @Test
        @DisplayName("異常系[BOLA/認可根治Wave3-B7t]: 親投稿がTEAMスコープで非メンバーはPOST_NOT_FOUND（404）")
        void 親投稿がTEAMスコープで非メンバーはPOST_NOT_FOUND() {
            // given
            Long parentId = 5L;
            Long teamId = 50L;
            TimelinePostEntity parent = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.TEAM)
                    .scopeId(teamId)
                    .userId(OTHER_USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("親投稿")
                    .status(PostStatus.PUBLISHED)
                    .build();
            given(postRepository.findById(parentId)).willReturn(Optional.of(parent));
            given(postVisibilityGuard.isVisible(parent, USER_ID)).willReturn(false);

            // when & then
            assertThatThrownBy(() -> timelinePostService.getReplies(parentId, null, 20, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.POST_NOT_FOUND));
            then(postRepository).should(org.mockito.Mockito.never())
                    .findRepliesByParentIdAfterCursor(any(), any(), any());
        }

        @Test
        @DisplayName("正常系[BOLA]: 親投稿がTEAMスコープでも正当メンバーはリプライを取得できる")
        void 親投稿がTEAMスコープでも正当メンバーは取得できる() {
            // given
            Long parentId = 5L;
            Long teamId = 50L;
            TimelinePostEntity parent = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.TEAM)
                    .scopeId(teamId)
                    .userId(OTHER_USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("親投稿")
                    .status(PostStatus.PUBLISHED)
                    .build();
            given(postRepository.findById(parentId)).willReturn(Optional.of(parent));
            given(postVisibilityGuard.isVisible(parent, USER_ID)).willReturn(true);
            given(postRepository.findRepliesByParentIdAfterCursor(eq(parentId), any(), any(PageRequest.class)))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when & then: 例外を投げない
            org.assertj.core.api.Assertions.assertThatCode(
                    () -> timelinePostService.getReplies(parentId, null, 20, USER_ID))
                    .doesNotThrowAnyException();
        }
    }

    // ========================================
    // getFeed enrich（AC-1〜4,6: フィードにも著者・投稿元・代理主体を付与）
    // ========================================
    @Nested
    @DisplayName("getFeed enrich（PR: タイムライン著者名/投稿元/代理主体の付与）")
    class GetFeedEnrich {

        private static final Long TEAM_ID = 50L;
        private static final Long ORG_ID = 70L;

        private void givenFeedEntities() {
            given(postRepository.findFeedByScopeType(any(PostScopeType.class), any(), any(PageRequest.class)))
                    .willReturn(List.of(createPost()));
        }

        @Test
        @DisplayName("AC-1 getFeed: 各投稿に著者 user{displayName, avatarUrl} が付与される（非null）")
        void AC1_getFeed_userが付与される() {
            // given
            givenFeedEntities();
            given(timelineMapper.toPostResponseList(any()))
                    .willReturn(List.of(rawFeedPost(1L, "TEAM", TEAM_ID, 100L, "USER", null)));
            stubAllResolversEmpty();
            given(nameResolverService.resolveUserDisplayNames(anySet())).willReturn(Map.of(100L, "山田太郎"));
            given(nameResolverService.resolveUserAvatarUrls(anySet())).willReturn(Map.of(100L, "https://cdn/a.png"));
            given(nameResolverService.resolveTeamNames(anySet())).willReturn(Map.of(TEAM_ID, "チームA"));
            given(teamService.getSlugsByIds(anySet())).willReturn(Map.of(TEAM_ID, "team-a"));

            // when
            List<PostResponse> result = timelinePostService.getFeed("TEAM", TEAM_ID, null, 20, USER_ID);

            // then
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getUser()).isNotNull();
            assertThat(result.get(0).getUser().id()).isEqualTo(100L);
            assertThat(result.get(0).getUser().displayName()).isEqualTo("山田太郎");
            assertThat(result.get(0).getUser().avatarUrl()).isEqualTo("https://cdn/a.png");
        }

        @Test
        @DisplayName("AC-2 getFeed: 代理投稿 postedAs(TEAM) の名前/ロゴが付与され、USER は null")
        void AC2_getFeed_代理主体が付与される() {
            // given: 1件は TEAM 代理投稿、1件は USER 投稿
            Long proxyTeamId = 55L;
            givenFeedEntities();
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of(
                    rawFeedPost(1L, "TEAM", TEAM_ID, 100L, "TEAM", proxyTeamId),
                    rawFeedPost(2L, "TEAM", TEAM_ID, 101L, "USER", null)));
            stubAllResolversEmpty();
            given(nameResolverService.resolveTeamNames(anySet()))
                    .willReturn(Map.of(TEAM_ID, "チームA", proxyTeamId, "代理チーム"));
            given(nameResolverService.resolveTeamIconUrls(anySet()))
                    .willReturn(Map.of(proxyTeamId, "https://cdn/logo.png"));

            // when
            List<PostResponse> result = timelinePostService.getFeed("TEAM", TEAM_ID, null, 20, USER_ID);

            // then
            assertThat(result.get(0).getPostedAs()).isNotNull();
            assertThat(result.get(0).getPostedAs().type()).isEqualTo("TEAM");
            assertThat(result.get(0).getPostedAs().id()).isEqualTo(proxyTeamId);
            assertThat(result.get(0).getPostedAs().name()).isEqualTo("代理チーム");
            assertThat(result.get(0).getPostedAs().logoUrl()).isEqualTo("https://cdn/logo.png");
            assertThat(result.get(1).getPostedAs()).isNull();
        }

        @Test
        @DisplayName("AC-3 getFeed: scope.name/slug は TEAM/ORGANIZATION のみ付与、PUBLIC は null")
        void AC3_getFeed_scope名slugはTEAM_ORGのみ() {
            // given: TEAM / ORGANIZATION / PUBLIC の3件
            givenFeedEntities();
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of(
                    rawFeedPost(1L, "TEAM", TEAM_ID, 100L, "USER", null),
                    rawFeedPost(2L, "ORGANIZATION", ORG_ID, 101L, "USER", null),
                    rawFeedPost(3L, "PUBLIC", 0L, 102L, "USER", null)));
            stubAllResolversEmpty();
            given(nameResolverService.resolveTeamNames(anySet())).willReturn(Map.of(TEAM_ID, "チームA"));
            given(nameResolverService.resolveOrganizationNames(anySet())).willReturn(Map.of(ORG_ID, "組織B"));
            given(teamService.getSlugsByIds(anySet())).willReturn(Map.of(TEAM_ID, "team-a"));
            given(organizationService.getSlugsByIds(anySet())).willReturn(Map.of(ORG_ID, "org-b"));

            // when
            List<PostResponse> result = timelinePostService.getFeed("PUBLIC", 0L, null, 20, USER_ID);

            // then
            assertThat(result.get(0).getScope().name()).isEqualTo("チームA");
            assertThat(result.get(0).getScope().slug()).isEqualTo("team-a");
            assertThat(result.get(1).getScope().name()).isEqualTo("組織B");
            assertThat(result.get(1).getScope().slug()).isEqualTo("org-b");
            // PUBLIC は enrich 対象外 → name/slug は null のまま
            assertThat(result.get(2).getScope().name()).isNull();
            assertThat(result.get(2).getScope().slug()).isNull();
        }

        @Test
        @DisplayName("AC-4 getFeed: 投稿N件でも各バッチ解決は種別ごとに1回だけ（N+1回避）")
        void AC4_getFeed_バッチ解決は種別ごとに1回のみ() {
            // given: 別々のチーム・別々の著者 3件
            givenFeedEntities();
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of(
                    rawFeedPost(1L, "TEAM", 51L, 100L, "USER", null),
                    rawFeedPost(2L, "TEAM", 52L, 101L, "USER", null),
                    rawFeedPost(3L, "TEAM", 53L, 102L, "USER", null)));
            stubAllResolversEmpty();

            // when
            timelinePostService.getFeed("TEAM", 51L, null, 20, USER_ID);

            // then: 各解決メソッドは 3 投稿分ではなく 1 回のみ
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveTeamNames(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveOrganizationNames(anySet());
            verify(teamService, org.mockito.Mockito.times(1)).getSlugsByIds(anySet());
            verify(organizationService, org.mockito.Mockito.times(1)).getSlugsByIds(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveTeamIconUrls(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveOrganizationIconUrls(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveUserDisplayNames(anySet());
            verify(nameResolverService, org.mockito.Mockito.times(1)).resolveUserAvatarUrls(anySet());
        }

        @Test
        @DisplayName("AC-6 getFeed: 投稿0件（enrich対象IDが空）でも例外なく空リストを返す（解決は呼ばない）")
        void AC6_getFeed_空でも安全() {
            // given
            given(postRepository.findFeedByScopeType(any(PostScopeType.class), any(), any(PageRequest.class)))
                    .willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            // when
            List<PostResponse> result = timelinePostService.getFeed("PUBLIC", 0L, null, 20, USER_ID);

            // then: 例外なし・空・名前解決は一切呼ばれない
            assertThat(result).isEmpty();
            then(nameResolverService).shouldHaveNoInteractions();
            then(teamService).shouldHaveNoInteractions();
            then(organizationService).shouldHaveNoInteractions();
        }
    }

    // ========================================
    // getPinnedPosts enrich（AC-5）
    // ========================================
    @Nested
    @DisplayName("getPinnedPosts enrich")
    class GetPinnedPostsEnrich {

        private static final Long TEAM_ID = 50L;

        @Test
        @DisplayName("AC-5 getPinnedPosts: ピン留め投稿にも著者/投稿元 enrich が適用される")
        void AC5_getPinnedPosts_enrich適用() {
            // given
            given(postRepository.findPinnedPosts(PostScopeType.TEAM, TEAM_ID))
                    .willReturn(List.of(createPost()));
            given(timelineMapper.toPostResponseList(any()))
                    .willReturn(List.of(rawFeedPost(1L, "TEAM", TEAM_ID, 100L, "USER", null)));
            stubAllResolversEmpty();
            given(nameResolverService.resolveTeamNames(anySet())).willReturn(Map.of(TEAM_ID, "チームA"));
            given(teamService.getSlugsByIds(anySet())).willReturn(Map.of(TEAM_ID, "team-a"));
            given(nameResolverService.resolveUserDisplayNames(anySet())).willReturn(Map.of(100L, "山田太郎"));

            // when
            List<PostResponse> result = timelinePostService.getPinnedPosts("TEAM", TEAM_ID, USER_ID);

            // then
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getScope().name()).isEqualTo("チームA");
            assertThat(result.get(0).getScope().slug()).isEqualTo("team-a");
            assertThat(result.get(0).getUser()).isNotNull();
            assertThat(result.get(0).getUser().displayName()).isEqualTo("山田太郎");
        }
    }

    // ========================================
    // getPinnedPosts
    // ========================================
    @Nested
    @DisplayName("getPinnedPosts")
    class GetPinnedPosts {

        @Test
        @DisplayName("正常系: ピン留め投稿一覧を取得できる")
        void ピン留め投稿一覧を取得できる() {
            // given
            List<TimelinePostEntity> posts = List.of(createPost());
            List<PostResponse> expected = List.of(createPostResponse());

            given(postRepository.findPinnedPosts(PostScopeType.PUBLIC, 0L)).willReturn(posts);
            given(timelineMapper.toPostResponseList(posts)).willReturn(expected);

            // when
            List<PostResponse> result = timelinePostService.getPinnedPosts("PUBLIC", 0L, USER_ID);

            // then
            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("異常系[認可根治Wave3-B7t]: ORGANIZATIONスコープで非メンバーは403（COMMON_002）")
        void ORGANIZATIONスコープで非メンバーは403() {
            // given
            Long orgId = 60L;
            org.mockito.Mockito.doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, orgId, "ORGANIZATION");

            // when & then
            assertThatThrownBy(() -> timelinePostService.getPinnedPosts("ORGANIZATION", orgId, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            then(postRepository).should(org.mockito.Mockito.never()).findPinnedPosts(any(), any());
        }
    }

    // ========================================
    // createPost 追加パターン
    // ========================================
    @Nested
    @DisplayName("createPost 追加パターン")
    class CreatePostAdditional {

        @Test
        @DisplayName("正常系: 添付ファイル付き投稿を作成できる")
        void 添付ファイル付き投稿を作成できる() {
            // given
            List<CreateAttachmentRequest> attachments = List.of(
                    new CreateAttachmentRequest("IMAGE", "key1", "file1.jpg",
                            1024L, "image/jpeg", (short) 800, (short) 600, null, null, null, null, null, null, null, null, null,
                            null, null, null, null, null, null)
            );
            CreatePostRequest req = new CreatePostRequest("添付付き", "PUBLIC", 0L,
                    "USER", null, null, null, null, null, attachments);
            TimelinePostEntity savedPost = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(attachmentRepository.save(any(TimelinePostAttachmentEntity.class)))
                    .willAnswer(invocation -> {
                        TimelinePostAttachmentEntity entity = invocation.getArgument(0);
                        return entity.toBuilder().id(1L).build();
                    });
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);

            // when
            PostResponse result = timelinePostService.createPost(req, USER_ID);

            // then
            assertThat(result).isNotNull();
            verify(attachmentRepository).save(any(TimelinePostAttachmentEntity.class));
        }

        @Test
        @DisplayName("正常系: contentがnullでもrepostOfIdがあれば作成できる")
        void contentがnullでもrepostOfIdがあれば作成できる() {
            // given
            Long repostOfId = 20L;
            CreatePostRequest req = new CreatePostRequest(null, "PUBLIC", 0L,
                    "USER", null, null, repostOfId, null, null, null);
            TimelinePostEntity savedPost = createPost();
            TimelinePostEntity original = createPost();
            PostResponse expected = createPostResponse();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(postRepository.findById(repostOfId)).willReturn(Optional.of(original));
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).willReturn(expected);
            given(postVisibilityGuard.isVisible(original, USER_ID)).willReturn(true);

            // when
            PostResponse result = timelinePostService.createPost(req, USER_ID);

            // then
            assertThat(result).isNotNull();
        }
    }

    // ========================================
    // togglePin 追加パターン
    // ========================================
    @Nested
    @DisplayName("togglePin 追加パターン")
    class TogglePinAdditional {

        @Test
        @DisplayName("異常系: 他人の投稿のピン留めは変更不可")
        void 他人の投稿のピン留めは変更不可() {
            // given
            TimelinePostEntity post = createPost();
            // 認可根治 Wave7: 所有者判定は TimelinePostAccessGuard へ委譲されるためスタブする
            org.mockito.BDDMockito.willThrow(new BusinessException(TimelineErrorCode.NOT_POST_OWNER))
                    .given(postAccessGuard).checkCanPin(OTHER_USER_ID, post);

            // when & then
            assertThatThrownBy(() -> timelinePostService.togglePin(reachable(post, TimelinePostAccessGuard.ManagementOperation.PIN), true, OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(TimelineErrorCode.NOT_POST_OWNER));
        }
    }

    // ========================================
    // F13 Phase 4-γ: StorageQuota 統合テスト
    // ========================================
    @Nested
    @DisplayName("F13 Phase 4-γ: StorageQuota 統合")
    class StorageQuotaIntegration {

        private static final Long TEAM_ID = 50L;
        private static final Long ATTACHMENT_ID = 999L;

        @Test
        @DisplayName("正常系: IMAGE 添付付き投稿でcreatePost時にrecordUploadが呼ばれる（TEAM スコープ）")
        void 正常系_IMAGE_createPost_recordUpload_TEAM() {
            // given
            List<CreateAttachmentRequest> attachments = List.of(
                    new CreateAttachmentRequest("IMAGE", "timeline/TEAM/50/tmp/uuid.jpg", "photo.jpg",
                            2048L, "image/jpeg", (short) 800, (short) 600,
                            null, null, null, null, null, null, null, null, null,
                            null, null, null, null, null, null)
            );
            CreatePostRequest req = new CreatePostRequest("チーム投稿", "TEAM", TEAM_ID,
                    "USER", null, null, null, null, null, attachments);
            TimelinePostEntity savedPost = TimelinePostEntity.builder()
                    .scopeType(PostScopeType.TEAM)
                    .scopeId(TEAM_ID)
                    .userId(USER_ID)
                    .postedAsType(PostedAsType.USER)
                    .content("チーム投稿")
                    .status(PostStatus.PUBLISHED)
                    .build();

            given(postRepository.save(any(TimelinePostEntity.class))).willReturn(savedPost);
            given(attachmentRepository.save(any(TimelinePostAttachmentEntity.class)))
                    .willAnswer(inv -> {
                        TimelinePostAttachmentEntity entity = inv.getArgument(0);
                        // リフレクションで id を設定
                        try {
                            var f = entity.getClass().getDeclaredField("id");
                            f.setAccessible(true);
                            f.set(entity, ATTACHMENT_ID);
                        } catch (ReflectiveOperationException e) {
                            throw new RuntimeException(e);
                        }
                        return entity;
                    });
            given(timelineMapper.toPostResponse(any(TimelinePostEntity.class)))
                    .willReturn(PostResponse.builder()
                            .id(POST_ID)
                            .scope(new PostResponse.PostScopeDto("TEAM", TEAM_ID))
                            .author(new PostResponse.PostAuthorDto(USER_ID, null, "USER", null))
                            .content(new PostResponse.PostContentDto("チーム投稿", null, null, "PUBLISHED", null, false))
                            .stats(new PostResponse.PostStatsDto(0, 0, 0, (short) 0, (short) 0))
                            .audit(new PostResponse.PostAuditDto(LocalDateTime.now(), LocalDateTime.now()))
                            .build());

            // when
            timelinePostService.createPost(req, USER_ID);

            // then: TEAM スコープで一括の within-quota が 1 回呼ばれる（CMP-261217-0206。目安の checkQuota は呼ばない）
            then(storageQuotaService).should()
                    .recordUploadsWithinQuota(StorageScopeType.TEAM, TEAM_ID,
                            List.of(new com.mannschaft.app.common.storage.quota.StorageQuotaService.UploadUsage(
                                    ATTACHMENT_ID, 2048L)),
                            StorageFeatureType.TIMELINE, "timeline_post_attachments", USER_ID);
            then(storageQuotaService).shouldHaveNoMoreInteractions();
            then(storageAclService).should().claimPending(
                    eq("timeline/TEAM/50/tmp/uuid.jpg"), eq(USER_ID), eq(StorageAclScope.team(TEAM_ID)),
                    eq(new StorageAclContentReference("TIMELINE_SCOPE", "TEAM:" + TEAM_ID)),
                    eq(new StorageAclAttachmentBinding("TIMELINE_POST_ATTACHMENT", ATTACHMENT_ID.toString())));
        }

        @Test
        @DisplayName("正常系: 添付なし投稿でdeletePost時にrecordDeletionは呼ばれない")
        void 正常系_添付なし_deletePost_recordDeletionは呼ばれない() {
            // given
            TimelinePostEntity post = createPost();
            given(postRepository.softDeleteIfNotDeleted(POST_ID)).willReturn(1);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of());

            // when
            timelinePostService.deletePost(reachable(post, TimelinePostAccessGuard.ManagementOperation.DELETE), USER_ID);

            // then
            then(storageQuotaService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("正常系: deletePost で IMAGE 添付の recordDeletion が呼ばれる")
        void 正常系_deletePost_IMAGE_recordDeletion() {
            // given
            TimelinePostEntity post = createPost(); // PUBLIC スコープ
            TimelinePostAttachmentEntity att = TimelinePostAttachmentEntity.builder()
                    .timelinePostId(POST_ID)
                    .attachmentType(AttachmentType.IMAGE)
                    .fileKey("timeline/PUBLIC/0/tmp/uuid.jpg")
                    .fileSize(4096L)
                    .mimeType("image/jpeg")
                    .sortOrder((short) 0)
                    .build();
            // リフレクションで id 設定
            try {
                var f = att.getClass().getDeclaredField("id");
                f.setAccessible(true);
                f.set(att, ATTACHMENT_ID);
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }

            given(postRepository.softDeleteIfNotDeleted(POST_ID)).willReturn(1);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of(att));

            // when
            timelinePostService.deletePost(reachable(post, TimelinePostAccessGuard.ManagementOperation.DELETE), USER_ID);

            // then: PERSONAL スコープ（PUBLIC はフォールバック）で recordDeletion が呼ばれる
            then(storageQuotaService).should()
                    .recordDeletion(eq(StorageScopeType.PERSONAL), eq(USER_ID), eq(4096L),
                            eq(StorageFeatureType.TIMELINE),
                            eq("timeline_post_attachments"), eq(ATTACHMENT_ID), eq(USER_ID));
            then(storageAclService).should().releaseClaimed(eq("timeline/PUBLIC/0/tmp/uuid.jpg"),
                    eq(new StorageAclAttachmentBinding("TIMELINE_POST_ATTACHMENT", ATTACHMENT_ID.toString())));
            ArgumentCaptor<com.mannschaft.app.common.storage.S3ObjectDeleteEvent> deleteEventCaptor =
                    ArgumentCaptor.forClass(com.mannschaft.app.common.storage.S3ObjectDeleteEvent.class);
            then(domainEventPublisher).should().publish(deleteEventCaptor.capture());
            assertThat(deleteEventCaptor.getValue().s3Keys()).containsExactly("timeline/PUBLIC/0/tmp/uuid.jpg");
        }

        @Test
        @DisplayName("正常系: VIDEO_LINK 型は recordDeletion の対象外")
        void 正常系_deletePost_VIDEO_LINK_recordDeletion対象外() {
            // given
            TimelinePostEntity post = createPost();
            TimelinePostAttachmentEntity att = TimelinePostAttachmentEntity.builder()
                    .timelinePostId(POST_ID)
                    .attachmentType(AttachmentType.VIDEO_LINK)
                    .videoUrl("https://youtube.com/watch?v=xxx")
                    .fileSize(null) // URL リンクはファイルサイズなし
                    .sortOrder((short) 0)
                    .build();

            given(postRepository.softDeleteIfNotDeleted(POST_ID)).willReturn(1);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of(att));

            // when
            timelinePostService.deletePost(reachable(post, TimelinePostAccessGuard.ManagementOperation.DELETE), USER_ID);

            // then: VIDEO_LINK は対象外なので recordDeletion は呼ばれない
            then(storageQuotaService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("正常系_resolveScope: TEAM スコープ判定")
        void resolveScope_TEAM() {
            TimelinePostService.ScopeResolution scope =
                    timelinePostService.resolveScope("TEAM", TEAM_ID, USER_ID);
            assertThat(scope.scopeType()).isEqualTo(StorageScopeType.TEAM);
            assertThat(scope.scopeId()).isEqualTo(TEAM_ID);
        }

        @Test
        @DisplayName("正常系_resolveScope: ORGANIZATION スコープ判定")
        void resolveScope_ORGANIZATION() {
            TimelinePostService.ScopeResolution scope =
                    timelinePostService.resolveScope("ORGANIZATION", 60L, USER_ID);
            assertThat(scope.scopeType()).isEqualTo(StorageScopeType.ORGANIZATION);
            assertThat(scope.scopeId()).isEqualTo(60L);
        }

        @Test
        @DisplayName("正常系_resolveScope: PUBLIC → PERSONAL フォールバック")
        void resolveScope_PUBLIC_PERSONAL() {
            TimelinePostService.ScopeResolution scope =
                    timelinePostService.resolveScope("PUBLIC", 0L, USER_ID);
            assertThat(scope.scopeType()).isEqualTo(StorageScopeType.PERSONAL);
            assertThat(scope.scopeId()).isEqualTo(USER_ID);
        }
    }

    // ========================================
    // issue #2424: 村タイムライン画像添付の署名URL化（BE/FE契約不一致の根治）
    // ========================================
    @Nested
    @DisplayName("issue #2424 画像添付の署名URL化")
    class AttachmentSignedUrl {

        /** timeline 画像の R2 生キー（DB に保存される形）。 */
        private static final String IMAGE_KEY = "timeline/PUBLIC/0/tmp/abc-123.jpg";
        /** MediaUrlResolver が返す署名付き表示 URL（presign の証跡 X-Amz-Signature を含む）。 */
        private static final String SIGNED_URL =
                "https://r2.example.com/" + IMAGE_KEY
                        + "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Expires=3600&X-Amz-Signature=deadbeef";
        private static final String VIDEO_KEY = "timeline/PUBLIC/0/tmp/video-123.mp4";
        private static final String SIGNED_VIDEO_URL =
                "https://r2.example.com/" + VIDEO_KEY
                        + "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Expires=3600&X-Amz-Signature=cafebabe";

        /** Mapper 変換直後の生 AttachmentResponse（image.url/thumbnailUrl は未解決＝null）を作る。 */
        private AttachmentResponse rawImageResponse(long id, String fileKey) {
            return AttachmentResponse.builder()
                    .id(id)
                    .attachmentType("IMAGE")
                    .file(new AttachmentResponse.AttachmentFileDto(fileKey, "photo.jpg", 2048L, "image/jpeg"))
                    .image(new AttachmentResponse.AttachmentImageDto((short) 800, (short) 600, null, null))
                    .sortOrder((short) 0)
                    .build();
        }

        private TimelinePostAttachmentEntity imageEntity(Long postId, String fileKey) {
            return TimelinePostAttachmentEntity.builder()
                    .id(9L)
                    .timelinePostId(postId)
                    .attachmentType(AttachmentType.IMAGE)
                    .fileKey(fileKey)
                    .build();
        }

        private TimelinePostAttachmentEntity videoEntity(Long postId, String fileKey) {
            return TimelinePostAttachmentEntity.builder()
                    .id(10L)
                    .timelinePostId(postId)
                    .attachmentType(AttachmentType.VIDEO_FILE)
                    .fileKey(fileKey)
                    .build();
        }

        private AttachmentResponse rawVideoResponse(long id, String fileKey) {
            return AttachmentResponse.builder()
                    .id(id)
                    .attachmentType("VIDEO_FILE")
                    .file(new AttachmentResponse.AttachmentFileDto(fileKey, "video.mp4", 4096L, "video/mp4"))
                    .video(new AttachmentResponse.AttachmentVideoDto(
                            null, "https://cdn.example.com/thumb.jpg", "動画", "thumb-key",
                            42, "h264", (short) 1280, (short) 720, "READY"))
                    .sortOrder((short) 0)
                    .build();
        }

        @Test
        @DisplayName("AC-1 投稿詳細: 画像添付の image.url/thumbnailUrl に署名URL（X-Amz-Signature を含む）が入る")
        void AC1_詳細で画像に署名URLが入る() {
            // given: PUBLIC 投稿（誰でも可視）に画像添付1件
            TimelinePostEntity post = createPost();
            TimelinePostAttachmentEntity entity = imageEntity(POST_ID, IMAGE_KEY);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(true);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of(entity));
            given(timelineMapper.toAttachmentResponse(entity))
                    .willReturn(rawImageResponse(9L, IMAGE_KEY));
            given(storageAccessService.generateDownloadUrlsForList(anyCollection(), any()))
                    .willReturn(Map.of(IMAGE_KEY, SIGNED_URL));
            given(reactionRepository.existsByTimelinePostIdAndUserId(POST_ID, USER_ID)).willReturn(false);
            given(reactionRepository.countByTimelinePostId(POST_ID)).willReturn(0L);
            given(pollService.getPollByPostId(POST_ID, USER_ID)).willReturn(null);

            // when
            PostDetailResponse result = timelinePostService.getPostDetail(POST_ID, USER_ID);

            // then: image に署名URLが割り当てられ、値は presign 証跡を含む
            assertThat(result.getAttachments()).hasSize(1);
            AttachmentResponse.AttachmentImageDto img = result.getAttachments().get(0).getImage();
            assertThat(img.url()).isEqualTo(SIGNED_URL);
            assertThat(img.url()).contains("X-Amz-Signature");
            assertThat(img.thumbnailUrl()).contains("X-Amz-Signature");
            // width/height は保持される
            assertThat(img.imageWidth()).isEqualTo((short) 800);
        }

        @Test
        @DisplayName("AC-2 feed（PostResponse）: attachments 配列が入り、画像は署名URL付き")
        void AC2_一覧に添付配列と署名URLが入る() {
            // given: PUBLIC feed に1投稿・画像添付1件
            given(postRepository.findFeedByScopeType(any(PostScopeType.class), any(), any(PageRequest.class)))
                    .willReturn(List.of(createPost()));
            given(timelineMapper.toPostResponseList(any()))
                    .willReturn(List.of(rawFeedPost(POST_ID, "PUBLIC", 0L, USER_ID, "USER", null)));
            stubAllResolversEmpty();
            TimelinePostAttachmentEntity entity = imageEntity(POST_ID, IMAGE_KEY);
            given(attachmentRepository.findByTimelinePostIdInOrderByTimelinePostIdAscSortOrderAsc(anyCollection()))
                    .willReturn(List.of(entity));
            given(timelineMapper.toAttachmentResponse(entity)).willReturn(rawImageResponse(9L, IMAGE_KEY));
            given(storageAccessService.generateDownloadUrlsForList(anyCollection(), any()))
                    .willReturn(Map.of(IMAGE_KEY, SIGNED_URL));

            // when
            List<PostResponse> result = timelinePostService.getFeed("PUBLIC", 0L, null, 20, USER_ID);

            // then: feed の投稿にも attachments が入り、画像は署名URL
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getAttachments()).hasSize(1);
            assertThat(result.get(0).getAttachments().get(0).getImage().url()).contains("X-Amz-Signature");
        }

        @Test
        @DisplayName("AC-3 添付0件の投稿でも例外なく空配列を返す（feed）")
        void AC3_添付0件でも空配列() {
            given(postRepository.findFeedByScopeType(any(PostScopeType.class), any(), any(PageRequest.class)))
                    .willReturn(List.of(createPost()));
            given(timelineMapper.toPostResponseList(any()))
                    .willReturn(List.of(rawFeedPost(POST_ID, "PUBLIC", 0L, USER_ID, "USER", null)));
            stubAllResolversEmpty();
            given(attachmentRepository.findByTimelinePostIdInOrderByTimelinePostIdAscSortOrderAsc(anyCollection()))
                    .willReturn(List.of());

            // when
            List<PostResponse> result = timelinePostService.getFeed("PUBLIC", 0L, null, 20, USER_ID);

            // then: attachments は null ではなく空配列
            assertThat(result).hasSize(1);
            assertThat(result.get(0).getAttachments()).isNotNull().isEmpty();
        }

        @Test
        @DisplayName("AC-4 N+1回避: 投稿N件×添付でも resolveAll と一括取得は各1回だけ")
        void AC4_N件でも解決は1回だけ() {
            // given: 3投稿・各1画像
            given(postRepository.findFeedByScopeType(any(PostScopeType.class), any(), any(PageRequest.class)))
                    .willReturn(List.of(createPost(), createPost(), createPost()));
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of(
                    rawFeedPost(1L, "PUBLIC", 0L, 100L, "USER", null),
                    rawFeedPost(2L, "PUBLIC", 0L, 101L, "USER", null),
                    rawFeedPost(3L, "PUBLIC", 0L, 102L, "USER", null)));
            stubAllResolversEmpty();
            given(attachmentRepository.findByTimelinePostIdInOrderByTimelinePostIdAscSortOrderAsc(anyCollection()))
                    .willReturn(List.of(
                            imageEntity(1L, "timeline/PUBLIC/0/tmp/a.jpg"),
                            imageEntity(2L, "timeline/PUBLIC/0/tmp/b.jpg"),
                            imageEntity(3L, "timeline/PUBLIC/0/tmp/c.jpg")));
            given(storageAccessService.generateDownloadUrlsForList(anyCollection(), any()))
                    .willReturn(Map.of());

            // when
            timelinePostService.getFeed("PUBLIC", 0L, null, 20, USER_ID);

            // then: 添付の一括取得も署名解決も 1 回のみ（ループ内 resolve なし）
            verify(attachmentRepository, org.mockito.Mockito.times(1))
                    .findByTimelinePostIdInOrderByTimelinePostIdAscSortOrderAsc(anyCollection());
            verify(storageAccessService, org.mockito.Mockito.times(1))
                    .generateDownloadUrlsForList(anyCollection(), any());
        }

        @Test
        @DisplayName("ACL不一致の画像添付は投稿詳細から除外される")
        void ACL不一致画像は投稿詳細から除外される() {
            TimelinePostEntity post = createPost();
            TimelinePostAttachmentEntity entity = imageEntity(POST_ID, IMAGE_KEY);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(true);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of(entity));
            given(storageAccessService.generateDownloadUrlsForList(anyCollection(), any()))
                    .willReturn(Map.of());
            given(reactionRepository.existsByTimelinePostIdAndUserId(POST_ID, USER_ID)).willReturn(false);
            given(reactionRepository.countByTimelinePostId(POST_ID)).willReturn(0L);
            given(pollService.getPollByPostId(POST_ID, USER_ID)).willReturn(null);

            PostDetailResponse result = timelinePostService.getPostDetail(POST_ID, USER_ID);

            assertThat(result.getAttachments()).isEmpty();
        }

        @Test
        @DisplayName("動画添付はACL照合済み署名URLをvideoUrlへ設定しメタデータを保持する")
        void 動画添付に署名URLを設定する() {
            TimelinePostEntity post = createPost();
            TimelinePostAttachmentEntity entity = videoEntity(POST_ID, VIDEO_KEY);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(true);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of(entity));
            given(timelineMapper.toAttachmentResponse(entity))
                    .willReturn(rawVideoResponse(10L, VIDEO_KEY));
            given(storageAccessService.generateDownloadUrlsForList(anyCollection(), any()))
                    .willReturn(Map.of(VIDEO_KEY, SIGNED_VIDEO_URL));
            given(reactionRepository.existsByTimelinePostIdAndUserId(POST_ID, USER_ID)).willReturn(false);
            given(reactionRepository.countByTimelinePostId(POST_ID)).willReturn(0L);
            given(pollService.getPollByPostId(POST_ID, USER_ID)).willReturn(null);

            PostDetailResponse result = timelinePostService.getPostDetail(POST_ID, USER_ID);

            assertThat(result.getAttachments()).hasSize(1);
            AttachmentResponse.AttachmentVideoDto video = result.getAttachments().get(0).getVideo();
            assertThat(video.videoUrl()).isEqualTo(SIGNED_VIDEO_URL).contains("X-Amz-Signature");
            assertThat(video.videoProcessingStatus()).isEqualTo("READY");
            assertThat(video.videoCodec()).isEqualTo("h264");
            assertThat(video.videoWidth()).isEqualTo((short) 1280);
        }

        @Test
        @DisplayName("ACL不一致の動画添付は投稿詳細から除外される")
        void ACL不一致動画は投稿詳細から除外される() {
            TimelinePostEntity post = createPost();
            TimelinePostAttachmentEntity entity = videoEntity(POST_ID, VIDEO_KEY);
            given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
            given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(true);
            given(attachmentRepository.findByTimelinePostIdOrderBySortOrderAsc(POST_ID))
                    .willReturn(List.of(entity));
            given(storageAccessService.generateDownloadUrlsForList(anyCollection(), any()))
                    .willReturn(Map.of());
            given(reactionRepository.existsByTimelinePostIdAndUserId(POST_ID, USER_ID)).willReturn(false);
            given(reactionRepository.countByTimelinePostId(POST_ID)).willReturn(0L);
            given(pollService.getPollByPostId(POST_ID, USER_ID)).willReturn(null);

            PostDetailResponse result = timelinePostService.getPostDetail(POST_ID, USER_ID);

            assertThat(result.getAttachments()).isEmpty();
        }
    }
    @Test
    @DisplayName("CMP-261026-1912: feedの実JSONがみたよ状態と件数を必ず持つ")
    void feedJsonContainsMitayoContract() {
        given(postRepository.findFeedByScopeType(eq(PostScopeType.PUBLIC), eq(0L), any(PageRequest.class)))
                .willReturn(List.of(createPost()));
        given(timelineMapper.toPostResponseList(any())).willReturn(List.of(createPostResponse()));

        List<PostResponse> result = timelinePostService.getFeed("PUBLIC", 0L, null, 10, USER_ID);
        com.fasterxml.jackson.databind.JsonNode json = new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules().valueToTree(result);

        assertThat(json.get(0).has("mitayo")).isTrue();
        assertThat(json.get(0).get("mitayo").isBoolean()).isTrue();
        assertThat(json.get(0).get("mitayo").booleanValue()).isFalse();
        assertThat(json.get(0).has("mitayoCount")).isTrue();
        assertThat(json.get(0).get("mitayoCount").isIntegralNumber()).isTrue();
        assertThat(json.get(0).get("mitayoCount").intValue()).isZero();
    }
    @Test
    @DisplayName("CMP-261026-1912: 混在500投稿のみたよ集計は1回で著者と閲覧者を区別する")
    void mitayoBatchHandlesFiveHundredPosts() {
        List<PostResponse> posts = java.util.stream.LongStream.rangeClosed(1, 500)
                .mapToObj(id -> createPostResponse().toBuilder().id(id).build()).toList();
        given(postRepository.findPinnedPosts(PostScopeType.PUBLIC, 0L)).willReturn(List.of());
        given(timelineMapper.toPostResponseList(List.of())).willReturn(posts);
        given(reactionRepository.summarizeByPostIds(any(), eq(OTHER_USER_ID))).willReturn(List.of(
                reactionSummary(1L, 3, 1), reactionSummary(2L, 2, 0), reactionSummary(500L, 1, 1)));

        List<PostResponse> result = timelinePostService.getPinnedPosts("PUBLIC", 0L, OTHER_USER_ID);

        assertThat(result).hasSize(500);
        assertThat(result.get(0).isMitayo()).isTrue();
        assertThat(result.get(0).getMitayoCount()).isEqualTo(3);
        assertThat(result.get(1).isMitayo()).isFalse();
        assertThat(result.get(1).getMitayoCount()).isEqualTo(2);
        assertThat(result.get(2).isMitayo()).isFalse();
        assertThat(result.get(2).getMitayoCount()).isZero();
        assertThat(result.get(499).isMitayo()).isTrue();
        verify(reactionRepository).summarizeByPostIds(posts.stream().map(PostResponse::getId).toList(), OTHER_USER_ID);
        verify(reactionRepository, never()).existsByTimelinePostIdAndUserId(any(), any());
        verify(reactionRepository, never()).countByTimelinePostId(any());
    }

    @Test
    @DisplayName("CMP-261026-1912: 空フィードではみたよ集計を呼ばない")
    void emptyFeedDoesNotQueryMitayo() {
        given(postRepository.findPinnedPosts(PostScopeType.PUBLIC, 0L)).willReturn(List.of());
        given(timelineMapper.toPostResponseList(List.of())).willReturn(List.of());
        assertThat(timelinePostService.getPinnedPosts("PUBLIC", 0L, USER_ID)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(reactionRepository);
    }

    @Test
    @DisplayName("CMP-261026-1912: みたよ集計の失敗を未反応0件として隠さない")
    void mitayoQueryFailurePropagates() {
        given(postRepository.findPinnedPosts(PostScopeType.PUBLIC, 0L)).willReturn(List.of());
        given(timelineMapper.toPostResponseList(List.of())).willReturn(List.of(createPostResponse()));
        given(reactionRepository.summarizeByPostIds(List.of(POST_ID), USER_ID))
                .willThrow(new IllegalStateException("集計失敗"));
        assertThatThrownBy(() -> timelinePostService.getPinnedPosts("PUBLIC", 0L, USER_ID))
                .isInstanceOf(IllegalStateException.class).hasMessage("集計失敗");
    }

    @Test
    @DisplayName("softDeleteOwnPersonalPosts: 自分の PERSONAL 投稿だけ論理削除・取得は1回・save しない")
    void softDeleteOwnPersonalPosts_deletesOnlyOwnPersonal() {
        TimelinePostEntity own = createPersonalPost(11L, USER_ID, USER_ID);
        TimelinePostEntity team = TimelinePostEntity.builder()
                .scopeType(PostScopeType.TEAM).scopeId(42L).userId(USER_ID).content("t").build();
        TimelinePostEntity othersPersonal = createPersonalPost(13L, OTHER_USER_ID, OTHER_USER_ID);
        TimelinePostEntity foreignAuthored = createPersonalPost(14L, USER_ID, OTHER_USER_ID);
        List<Long> ids = List.of(11L, 12L, 13L, 14L);
        given(postRepository.findAllById(ids)).willReturn(List.of(own, team, othersPersonal, foreignAuthored));

        timelinePostService.softDeleteOwnPersonalPosts(ids, USER_ID);

        assertThat(own.getDeletedAt()).isNotNull();
        assertThat(team.getDeletedAt()).isNull();
        assertThat(othersPersonal.getDeletedAt()).isNull();
        assertThat(foreignAuthored.getDeletedAt()).isNull();
        verify(postRepository, org.mockito.Mockito.times(1)).findAllById(ids);
        verify(postRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("softDeleteOwnPersonalPosts: 空・null なら Repository を呼ばない")
    void softDeleteOwnPersonalPosts_emptyDoesNothing() {
        timelinePostService.softDeleteOwnPersonalPosts(List.of(), USER_ID);
        timelinePostService.softDeleteOwnPersonalPosts(null, USER_ID);
        org.mockito.Mockito.verifyNoInteractions(postRepository);
    }

    @Test
    @DisplayName("softDeleteOwnPersonalPosts: 既に削除済み・存在しない ID でも例外にならない")
    void softDeleteOwnPersonalPosts_missingOrAlreadyDeleted() {
        TimelinePostEntity deleted = createPersonalPost(21L, USER_ID, USER_ID);
        deleted.softDelete();
        given(postRepository.findAllById(List.of(21L, 22L))).willReturn(List.of(deleted));

        timelinePostService.softDeleteOwnPersonalPosts(List.of(21L, 22L), USER_ID);

        assertThat(deleted.getDeletedAt()).isNotNull();
    }

    @Test
    @DisplayName("saveActionMemoPost: 指定スコープ・投稿者・本文だけで保存し ID を返す（副作用の Service は呼ばない）")
    void saveActionMemoPost_savesOnlyGivenValues() {
        given(postRepository.save(org.mockito.ArgumentMatchers.any(TimelinePostEntity.class)))
                .willAnswer(inv -> {
                    TimelinePostEntity p = inv.getArgument(0);
                    org.springframework.test.util.ReflectionTestUtils.setField(p, "id", 7777L);
                    return p;
                });

        Long id = timelinePostService.saveActionMemoPost(PostScopeType.TEAM, 42L, USER_ID, "本文");

        assertThat(id).isEqualTo(7777L);
        org.mockito.ArgumentCaptor<TimelinePostEntity> captor =
                org.mockito.ArgumentCaptor.forClass(TimelinePostEntity.class);
        verify(postRepository, org.mockito.Mockito.times(1)).save(captor.capture());
        assertThat(captor.getValue().getScopeType()).isEqualTo(PostScopeType.TEAM);
        assertThat(captor.getValue().getScopeId()).isEqualTo(42L);
        assertThat(captor.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(captor.getValue().getContent()).isEqualTo("本文");
    }

    private TimelinePostEntity createPersonalPost(Long id, Long scopeId, Long authorId) {
        TimelinePostEntity post = TimelinePostEntity.builder()
                .scopeType(PostScopeType.PERSONAL).scopeId(scopeId).userId(authorId).content("p").build();
        org.springframework.test.util.ReflectionTestUtils.setField(post, "id", id);
        return post;
    }

    private TimelinePostReactionRepository.PostReactionSummary reactionSummary(Long postId, long count, long viewerCount) {
        return new TimelinePostReactionRepository.PostReactionSummary() {
            public Long getPostId() { return postId; }
            public long getReactionCount() { return count; }
            public long getViewerReactionCount() { return viewerCount; }
        };
    }
    // ========================================
    // 親チーム上限（CMP-261124-0159 AC-0159-12）
    // ========================================

    @Nested
    @DisplayName("親チーム上限（非公開チームの中身は正式メンバー以上だけ）")
    class MembersOnlyCap {

        @Test
        @DisplayName("AC-0159-12 getMyFeed: 在籍していても上限を越えるチーム（門が除外）の投稿は母集団に入れない")
        void マイフィードは門が除外したチームを母集団に入れない() {
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(1L, 2L));
            given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(1L, 2L))).willReturn(Set.of(1L));
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
            given(postingIdentityService.getActiveVillageIdsByUser(USER_ID)).willReturn(List.of());
            given(postRepository.findMyFeed(eq(List.of(1L)), anyList(), anyList(), anyList(), anyList(), anyList(),
                    any(), any(PageRequest.class))).willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            timelinePostService.getMyFeed(USER_ID, null, 20);

            verify(postRepository).findMyFeed(eq(List.of(1L)), anyList(), anyList(), anyList(), anyList(), anyList(),
                    any(), any(PageRequest.class));
        }

        @Test
        @DisplayName("AC-0159-12 getUserPosts: 閲覧者の可視チームは門が除外した後の集合だけを渡す")
        void ユーザー投稿一覧は門が除外したチームを渡さない() {
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(50L, 51L));
            given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(50L, 51L))).willReturn(Set.of(50L));
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
            given(postingIdentityService.getActiveVillageIdsByUser(USER_ID)).willReturn(List.of());
            given(postRepository.findByUserIdVisibleToCaller(
                    eq(OTHER_USER_ID), eq(USER_ID), eq(List.of(50L)), eq(List.of(-1L)), anyList(), anyList(), anyList(),
                    org.mockito.ArgumentMatchers.anyBoolean(), any(PageRequest.class))).willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            timelinePostService.getUserPosts(OTHER_USER_ID, 10, USER_ID);

            verify(postRepository).findByUserIdVisibleToCaller(
                    eq(OTHER_USER_ID), eq(USER_ID), eq(List.of(50L)), eq(List.of(-1L)), anyList(), anyList(), anyList(),
                    org.mockito.ArgumentMatchers.anyBoolean(), any(PageRequest.class));
        }

        @Test
        @DisplayName("AC-0159-12 searchPosts: 検索の母集団も門が除外したチームを含まない")
        void 検索は門が除外したチームを母集団に入れない() {
            given(membershipService.getActiveTeamIdsByUser(USER_ID)).willReturn(List.of(50L, 51L));
            given(scopeContentAccessGate.filterAccessibleTeamIds(USER_ID, List.of(50L, 51L))).willReturn(Set.of(50L));
            given(membershipService.getActiveOrgIdsByUser(USER_ID)).willReturn(List.of());
            given(postRepository.searchByKeyword(eq("テスト"), eq(List.of(50L)), eq(List.of(-1L)), anyList(), anyList(),
                    eq(USER_ID), eq(10))).willReturn(List.of());
            given(timelineMapper.toPostResponseList(any())).willReturn(List.of());

            timelinePostService.searchPosts("テスト", 10, USER_ID);

            verify(postRepository).searchByKeyword(eq("テスト"), eq(List.of(50L)), eq(List.of(-1L)), anyList(), anyList(),
                    eq(USER_ID), eq(10));
        }
    }


    // ========================================
    // CMP-261217-0206 A6 タイムライン添付の付け替え（ループの後に一括の within-quota を 1 回）
    // ========================================
    @Nested
    @DisplayName("CMP-261217-0206 A6 タイムライン添付は一括の within-quota を 1 回")
    class WithinQuota0206 {

        private static final Long TEAM_ID = 50L;
        private final java.util.concurrent.atomic.AtomicLong attachmentIds = new java.util.concurrent.atomic.AtomicLong(900L);

        private CreateAttachmentRequest attachment(String type, String fileKey, Long fileSize, String videoUrl) {
            return new CreateAttachmentRequest(type, fileKey, "f", fileSize, "image/jpeg", null, null,
                    videoUrl, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null);
        }

        private CreateAttachmentRequest image(int n, Long size) {
            return attachment("IMAGE", "timeline/TEAM/50/tmp/" + n + ".jpg", size, null);
        }

        private CreateAttachmentRequest videoFile(int n, Long size) {
            return attachment("VIDEO_FILE", "timeline/TEAM/50/tmp/" + n + ".mp4", size, null);
        }

        private void givenSavable() {
            given(postRepository.save(any(TimelinePostEntity.class))).willAnswer(inv -> inv.getArgument(0));
            org.mockito.Mockito.lenient().when(attachmentRepository.save(any(TimelinePostAttachmentEntity.class)))
                    .thenAnswer(inv -> {
                        TimelinePostAttachmentEntity entity = inv.getArgument(0);
                        try {
                            var f = entity.getClass().getDeclaredField("id");
                            f.setAccessible(true);
                            f.set(entity, attachmentIds.incrementAndGet());
                        } catch (ReflectiveOperationException e) {
                            throw new RuntimeException(e);
                        }
                        return entity;
                    });
            org.mockito.Mockito.lenient().when(r2StorageService.objectExists(anyString())).thenReturn(true);
            // 超過の試験では応答に変換されないので lenient にする
            org.mockito.Mockito.lenient().when(timelineMapper.toPostResponse(any(TimelinePostEntity.class))).thenReturn(PostResponse.builder()
                    .id(POST_ID)
                    .scope(new PostResponse.PostScopeDto("TEAM", TEAM_ID))
                    .author(new PostResponse.PostAuthorDto(USER_ID, null, "USER", null))
                    .content(new PostResponse.PostContentDto("チーム投稿", null, null, "PUBLISHED", null, false))
                    .stats(new PostResponse.PostStatsDto(0, 0, 0, (short) 0, (short) 0))
                    .audit(new PostResponse.PostAuditDto(LocalDateTime.now(), LocalDateTime.now()))
                    .build());
        }

        private CreatePostRequest teamPost(List<CreateAttachmentRequest> attachments, PostStatus status) {
            return new CreatePostRequest("チーム投稿", "TEAM", TEAM_ID, "USER", null, null, null, null, null,
                    attachments, status);
        }

        private com.mannschaft.app.common.storage.quota.StorageQuotaService.UploadUsage usage(long id, long size) {
            return new com.mannschaft.app.common.storage.quota.StorageQuotaService.UploadUsage(id, size);
        }

        @Test
        @DisplayName("AC-20a IMAGE 2 件と VIDEO_FILE 1 件なら、一括の within-quota を 3 件の合計で 1 回だけ呼ぶ")
        void AC20a_IMAGE2件とVIDEO_FILE1件は一括withinQuotaを1回() {
            givenSavable();

            timelinePostService.createPost(teamPost(List.of(image(1, 100L), image(2, 200L), videoFile(3, 300L)), null),
                    USER_ID);

            then(storageQuotaService).should(org.mockito.Mockito.times(1)).recordUploadsWithinQuota(
                    StorageScopeType.TEAM, TEAM_ID, List.of(usage(901L, 100L), usage(902L, 200L), usage(903L, 300L)),
                    StorageFeatureType.TIMELINE, "timeline_post_attachments", USER_ID);
            then(storageQuotaService).shouldHaveNoMoreInteractions();
        }

        @Test
        @DisplayName("AC-20b URL 埋め込みの動画（VIDEO_LINK）は fileSize があっても計上しない")
        void AC20b_URL埋め込みの動画は計上しない() {
            givenSavable();

            timelinePostService.createPost(teamPost(List.of(image(1, 100L),
                    attachment("VIDEO_LINK", null, 999L, "https://youtube.com/watch?v=x")), null), USER_ID);

            then(storageQuotaService).should().recordUploadsWithinQuota(StorageScopeType.TEAM, TEAM_ID,
                    List.of(usage(901L, 100L)), StorageFeatureType.TIMELINE, "timeline_post_attachments", USER_ID);
            then(storageQuotaService).shouldHaveNoMoreInteractions();
        }

        @Test
        @DisplayName("AC-20c fileSize が null や 0 の添付は計上しない")
        void AC20c_fileSizeがnullや0の添付は計上しない() {
            givenSavable();

            timelinePostService.createPost(teamPost(List.of(image(1, null), image(2, 0L), image(3, 300L)), null),
                    USER_ID);

            then(storageQuotaService).should().recordUploadsWithinQuota(StorageScopeType.TEAM, TEAM_ID,
                    List.of(usage(903L, 300L)), StorageFeatureType.TIMELINE, "timeline_post_attachments", USER_ID);
            then(storageQuotaService).shouldHaveNoMoreInteractions();
        }

        @Test
        @DisplayName("AC-20d 計上対象が 0 件（リンクだけ・サイズ 0 だけ）なら within-quota を呼ばない（ロックを取らない）")
        void AC20d_計上対象が0件ならwithinQuotaを呼ばない() {
            givenSavable();

            timelinePostService.createPost(teamPost(List.of(
                    attachment("LINK_PREVIEW", null, null, null), image(2, 0L)), null), USER_ID);

            then(storageQuotaService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("AC-21a Property の自動投稿（createSystemPost・添付 null）では容量の API を一切呼ばない")
        void AC21a_添付nullのシステム投稿は容量APIを呼ばない() {
            givenSavable();

            timelinePostService.createSystemPost(teamPost(null, null), USER_ID);

            then(storageQuotaService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("AC-21b createSystemPost に添付を直接渡したときも AC-20a と同じ一括の within-quota を通る")
        void AC21b_システム投稿に添付を渡しても一括withinQuotaを通る() {
            givenSavable();

            timelinePostService.createSystemPost(
                    teamPost(List.of(image(1, 100L), image(2, 200L), videoFile(3, 300L)), null), USER_ID);

            then(storageQuotaService).should(org.mockito.Mockito.times(1)).recordUploadsWithinQuota(
                    StorageScopeType.TEAM, TEAM_ID, List.of(usage(901L, 100L), usage(902L, 200L), usage(903L, 300L)),
                    StorageFeatureType.TIMELINE, "timeline_post_attachments", USER_ID);
            then(storageQuotaService).shouldHaveNoMoreInteractions();
        }

        @Test
        @DisplayName("AC-21c status=DRAFT で添付 2 件なら、下書きの時点で一括の within-quota で計上する（F04.1:1781）")
        void AC21c_下書きでもwithinQuotaで計上する() {
            givenSavable();

            timelinePostService.createPost(teamPost(List.of(image(1, 100L), image(2, 200L)), PostStatus.DRAFT),
                    USER_ID);

            then(storageQuotaService).should().recordUploadsWithinQuota(StorageScopeType.TEAM, TEAM_ID,
                    List.of(usage(901L, 100L), usage(902L, 200L)), StorageFeatureType.TIMELINE,
                    "timeline_post_attachments", USER_ID);
            then(storageQuotaService).shouldHaveNoMoreInteractions();
        }

        @Test
        @DisplayName("容量超過なら 409（既存の文言）にする")
        void 容量超過は409() {
            givenSavable();
            org.mockito.BDDMockito.willThrow(new com.mannschaft.app.common.storage.quota.StorageQuotaExceededException(
                            StorageScopeType.TEAM, TEAM_ID, 300L, 100L, 120L))
                    .given(storageQuotaService).recordUploadsWithinQuota(any(), anyLong(), any(), any(), anyString(),
                            anyLong());

            assertThatThrownBy(() -> timelinePostService.createPost(
                    teamPost(List.of(image(1, 100L), image(2, 200L)), null), USER_ID))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((org.springframework.web.server.ResponseStatusException) ex)
                            .getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT));
        }

        @Test
        @DisplayName("AC-32 添付 10 件でも容量 API の呼び出しは一括の within-quota 1 回だけ")
        void AC32_添付10件でも容量APIは1回() {
            givenSavable();
            List<CreateAttachmentRequest> ten = new java.util.ArrayList<>();
            for (int i = 1; i <= 10; i++) {
                ten.add(image(i, 10L * i));
            }

            timelinePostService.createPost(teamPost(ten, null), USER_ID);

            then(storageQuotaService).should(org.mockito.Mockito.times(1)).recordUploadsWithinQuota(
                    eq(StorageScopeType.TEAM), eq(TEAM_ID), org.mockito.ArgumentMatchers.argThat(list -> list.size() == 10),
                    eq(StorageFeatureType.TIMELINE), eq("timeline_post_attachments"), eq(USER_ID));
            then(storageQuotaService).shouldHaveNoMoreInteractions();
        }

        @Test
        @DisplayName("AC-22u 添付の合計が long をあふれる（Long.MAX_VALUE と 1）なら、容量 API を呼ばずに容量超過と同じ 409（500 にしない）")
        void AC22u_合計の桁あふれは容量APIを呼ばずに409() {
            givenSavable();

            assertThatThrownBy(() -> timelinePostService.createPost(
                    teamPost(List.of(image(1, Long.MAX_VALUE), image(2, 1L)), null), USER_ID))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((org.springframework.web.server.ResponseStatusException) ex)
                            .getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT));
            then(storageQuotaService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("AC-22u 境界: 合計がちょうど Long.MAX_VALUE なら桁あふれではないので、一括の within-quota に渡して上限を判定させる")
        void AC22u_合計がちょうどlongの上限なら一括withinQuotaに渡す() {
            givenSavable();

            timelinePostService.createPost(teamPost(List.of(image(1, Long.MAX_VALUE - 1), image(2, 1L)), null), USER_ID);

            then(storageQuotaService).should().recordUploadsWithinQuota(StorageScopeType.TEAM, TEAM_ID,
                    List.of(usage(901L, Long.MAX_VALUE - 1), usage(902L, 1L)), StorageFeatureType.TIMELINE,
                    "timeline_post_attachments", USER_ID);
            then(storageQuotaService).shouldHaveNoMoreInteractions();
        }
    }
}
