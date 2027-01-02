package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.dashboard.ViewerRole;
import com.mannschaft.app.dashboard.service.RoleResolver;
import com.mannschaft.app.inbox.InboxPriority;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.InboxState;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.inbox.service.InboxRowFixtures;
import com.mannschaft.app.inbox.service.InboxSourceRows;
import com.mannschaft.app.social.announcement.AnnouncementFeedEntity;
import com.mannschaft.app.social.announcement.AnnouncementFeedRepository;
import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService;
import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService.AnnouncementContent;
import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService.AnnouncementRow;
import com.mannschaft.app.social.announcement.AnnouncementInboxQueryService.ScopeAccess;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * F04.11 {@link AnnouncementInboxAdapter} 単体テスト（Mockito）。
 *
 * <p>設計書 03_business_logic.md §2・01_data_model.md §3.2・04_security_operations.md §1.2 から、
 * DashboardService と同じスコープ解決（所属チーム/組織 + RoleResolver の visibility 解決）に基づく fetch の
 * マッピング（title_cache/excerpt_cache・created_at・ANNOUNCEMENT 優先度写像・announcement_read_status の既読反映）
 * と、{@code isVisibleTo} のスコープ所属＋role visibility 判定（他人/未所属スコープは false＝IDOR）を受け入れ条件化する。</p>
 *
 * <p><b>注</b>: エンティティ mock の構築（{@code given} を含む）を別の {@code given} の引数内でネストすると
 * Mockito の UnfinishedStubbingException になるため、先にローカル変数へ組み立ててからリポジトリ stub に渡す。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("AnnouncementInboxAdapter 単体テスト")
class AnnouncementInboxAdapterTest {

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;

    private final MembershipScopeQueryService membershipScopeQueryService =
            mock(MembershipScopeQueryService.class);
    private final RoleResolver roleResolver = mock(RoleResolver.class);
    private final AnnouncementInboxQueryService inboxQueryService = mock(AnnouncementInboxQueryService.class);
    private final AnnouncementFeedRepository feedRepository = mock(AnnouncementFeedRepository.class);
    private final InboxPriorityNormalizer normalizer = new InboxPriorityNormalizer();
    private final PaymentGateService paymentGateService = mock(PaymentGateService.class);
    /** 元コンテンツの公開状態（N9）。本テストの関心外なので「公開済み」とする（判定は IT で検証する）。 */
    private final com.mannschaft.app.social.announcement.AnnouncementSourcePublicationGuard sourcePublication =
            mock(com.mannschaft.app.social.announcement.AnnouncementSourcePublicationGuard.class);
    private final AnnouncementInboxAdapter adapter = new AnnouncementInboxAdapter(
            membershipScopeQueryService, roleResolver, inboxQueryService, feedRepository, normalizer,
            new com.mannschaft.app.inbox.service.InboxDedupeKeyResolver(), paymentGateService, sourcePublication);

    @BeforeEach
    void 元コンテンツは公開済みとする() {
        given(sourcePublication.isPublished(any(), any())).willReturn(true);
    }

    /** 所属スコープで可視なお知らせを、1 段目（判定用の行）・2 段目（中身）の両方で返すようにする。 */
    private void givenFeeds(AnnouncementFeedEntity... feeds) {
        List<AnnouncementRow> rows = java.util.Arrays.stream(feeds).map(f -> new AnnouncementRow(f.getId(),
                f.getScopeType(), f.getScopeId(), "BLOG_POST", f.getId() + 1_000, f.getPriority(),
                f.getCreatedAt().toInstant(java.time.ZoneOffset.UTC))).toList();
        List<AnnouncementContent> contents = java.util.Arrays.stream(feeds).map(f -> new AnnouncementContent(f.getId(),
                f.getScopeType(), f.getScopeId(), f.getTitleCache(), f.getExcerptCache())).toList();
        given(inboxQueryService.findRows(any(), anyInt())).willReturn(rows);
        given(inboxQueryService.findContents(any(), any())).willReturn(contents);
    }

    private final Map<com.mannschaft.app.common.visibility.ScopeKey, ViewerRole> freshRoles =
            new java.util.LinkedHashMap<>();

    private void givenFreshRole(String type, Long scopeId, ViewerRole role) {
        freshRoles.put(new com.mannschaft.app.common.visibility.ScopeKey(type, scopeId), role);
        given(roleResolver.resolveViewerRolesFresh(eq(USER_ID), any()))
                .willAnswer(invocation -> new java.util.LinkedHashMap<>(freshRoles));
    }

    private AnnouncementFeedEntity feed(Long id, AnnouncementScopeType scopeType, Long scopeId,
                                        String priority, String visibility, String titleCache,
                                        String excerptCache, LocalDateTime createdAt,
                                        LocalDateTime expiresAt, LocalDateTime sourceDeletedAt) {
        AnnouncementFeedEntity feed = mock(AnnouncementFeedEntity.class);
        given(feed.getId()).willReturn(id);
        given(feed.getScopeType()).willReturn(scopeType);
        given(feed.getScopeId()).willReturn(scopeId);
        given(feed.getPriority()).willReturn(priority);
        given(feed.getVisibility()).willReturn(visibility);
        given(feed.getTitleCache()).willReturn(titleCache);
        given(feed.getExcerptCache()).willReturn(excerptCache);
        given(feed.getCreatedAt()).willReturn(createdAt);
        given(feed.getExpiresAt()).willReturn(expiresAt);
        given(feed.getSourceDeletedAt()).willReturn(sourceDeletedAt);
        return feed;
    }

    private void givenFullGateBatch(Long... feedIds) {
        Map<Long, GateCheckResponse> gates = java.util.Arrays.stream(feedIds)
                .collect(java.util.stream.Collectors.toMap(
                        id -> id, id -> new GateCheckResponse(true, false, List.of())));
        given(paymentGateService.checkAccessBatch(
                eq(ContentGateType.ANNOUNCEMENT), any(), eq(USER_ID), any(Map.class)))
                .willReturn(gates);
    }

    private void givenFullGate(Long... feedIds) {
        for (Long feedId : feedIds) {
            given(paymentGateService.checkAccess(
                    eq(ContentGateType.ANNOUNCEMENT), eq(feedId), eq(USER_ID),
                    any(ContentGateTarget.class)))
                    .willReturn(new GateCheckResponse(true, false, List.of()));
        }
    }

    /** 所属なし・既読なしの既定スタブ。 */
    private void noScopes() {
        given(membershipScopeQueryService.findActiveTeamIds(USER_ID)).willReturn(List.of());
        given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
    }

    @Test
    @DisplayName("課金の判定は 1000 件ずつに分ける（件数が多いだけで SQL が失敗し、全件が黙って消えるのを防ぐ）")
    void gateIsCheckedInChunks() {
        given(membershipScopeQueryService.findActiveTeamIds(USER_ID)).willReturn(List.of(TEAM_ID));
        givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);
        given(inboxQueryService.findRows(any(), anyInt())).willReturn(java.util.stream.LongStream.rangeClosed(1, 2001)
                .mapToObj(id -> new AnnouncementRow(id, AnnouncementScopeType.TEAM, TEAM_ID, null, null, "NORMAL", null))
                .toList());
        List<Integer> chunkSizes = new java.util.ArrayList<>();
        given(paymentGateService.checkAccessBatch(eq(ContentGateType.ANNOUNCEMENT), any(), eq(USER_ID), any(Map.class)))
                .willAnswer(call -> {
                    java.util.Collection<Long> ids = call.getArgument(1);
                    chunkSizes.add(ids.size());
                    return ids.stream().collect(java.util.stream.Collectors.toMap(
                            id -> id, id -> new GateCheckResponse(true, false, List.of())));
                });

        InboxSourceRows all = adapter.fetchRows(USER_ID, 2001);

        assertThat(all.rows()).hasSize(2001);
        assertThat(all.truncated()).isFalse();
        assertThat(chunkSizes).containsExactly(1000, 1000, 1);
        assertThat(adapter.fetchRows(USER_ID, 2000)).satisfies(over -> {
            assertThat(over.rows()).hasSize(2000);
            assertThat(over.truncated()).isTrue();
        });
    }

    @Test
    @DisplayName("sourceType は ANNOUNCEMENT を返す")
    void sourceTypeIsAnnouncement() {
        assertThat(adapter.sourceType()).isEqualTo(InboxSourceType.ANNOUNCEMENT);
    }

    @Nested
    @DisplayName("fetch のマッピング")
    class Fetch {

        @Test
        @DisplayName("fetchはHIDDENを除外し、LOCKEDのexcerptとsource参照を隠す")
        void gatesAreAppliedInBatch() {
            AnnouncementFeedEntity hidden = feed(80L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "hidden", "secret", LocalDateTime.now(), null, null);
            AnnouncementFeedEntity locked = feed(81L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "locked", "secret", LocalDateTime.now(), null, null);
            AnnouncementFeedEntity full = feed(82L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "full", "excerpt", LocalDateTime.now(), null, null);
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID)).willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);
            givenFeeds(hidden, locked, full);
            given(paymentGateService.checkAccessBatch(
                    eq(ContentGateType.ANNOUNCEMENT), any(), eq(USER_ID), any(Map.class)))
                    .willReturn(java.util.Map.of(
                            80L, new GateCheckResponse(false, true, List.of()),
                            81L, new GateCheckResponse(false, false, List.of()),
                            82L, new GateCheckResponse(true, false, List.of())));

            List<InboxItemDto> items = InboxRowFixtures.read(adapter, USER_ID, 50);

            assertThat(items).extracting(InboxItemDto::sourceId).containsExactlyInAnyOrder(81L, 82L);
            InboxItemDto lockedItem = items.stream().filter(item -> item.sourceId().equals(81L)).findFirst().orElseThrow();
            assertThat(lockedItem.excerpt()).isNull();
            assertThat(lockedItem.canonicalRef()).as("読めない元の投稿と結び付けない").isEqualTo("ANNOUNCEMENT_FEED:81");
            assertThat(items).filteredOn(item -> item.sourceId().equals(82L)).as("読めるものは元の投稿で名寄せする")
                    .extracting(InboxItemDto::canonicalRef).containsExactly("BLOG_POST:1082");
            // 題名も秘匿のお知らせは、2 段目（中身）にも含めない
            assertThat(adapter.fetchContents(USER_ID, List.of(80L))).doesNotContainKey(80L);
        }

        @Test
        @DisplayName("所属がなければ空を返す（お知らせを読まない）")
        void emptyWhenNoScopes() {
            noScopes();

            assertThat(InboxRowFixtures.read(adapter, USER_ID, 50)).isEmpty();
            org.mockito.Mockito.verifyNoInteractions(inboxQueryService);
        }

        @Test
        @DisplayName("title_cache/excerpt_cache/created_at を写像し actionUrl と sourceId を導出する")
        void mapsFields() {
            LocalDateTime now = LocalDateTime.now();
            AnnouncementFeedEntity f = feed(
                    30L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL", "MEMBERS_AND_ABOVE",
                    "お知らせタイトル", "抜粋", now, null, null);
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID))
                    .willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);
            givenFeeds(f);
            givenFullGateBatch(30L);

            List<InboxItemDto> items = InboxRowFixtures.read(adapter, USER_ID, 50);

            assertThat(items).hasSize(1);
            InboxItemDto dto = items.get(0);
            assertThat(dto.id()).isEqualTo("ANNOUNCEMENT:30");
            assertThat(dto.sourceId()).isEqualTo(30L);
            assertThat(dto.title()).isEqualTo("お知らせタイトル");
            assertThat(dto.excerpt()).isEqualTo("抜粋");
            assertThat(dto.occurredAt()).isEqualTo(now);
            assertThat(dto.actionUrl()).isEqualTo("/announcements/30");
            assertThat(dto.scope().type()).isEqualTo("TEAM");
            assertThat(dto.scope().id()).isEqualTo(TEAM_ID);
            assertThat(dto.state()).isEqualTo(InboxState.UNREAD);
        }

        @Test
        @DisplayName("ANNOUNCEMENT の priority 写像: URGENT→URGENT / IMPORTANT→HIGH / NORMAL→NORMAL")
        void mapsPriority() {
            LocalDateTime now = LocalDateTime.now();
            AnnouncementFeedEntity u = feed(31L, AnnouncementScopeType.TEAM, TEAM_ID, "URGENT",
                    "MEMBERS_AND_ABOVE", "u", "e", now, null, null);
            AnnouncementFeedEntity i = feed(32L, AnnouncementScopeType.TEAM, TEAM_ID, "IMPORTANT",
                    "MEMBERS_AND_ABOVE", "i", "e", now, null, null);
            AnnouncementFeedEntity n = feed(33L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "n", "e", now, null, null);
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID))
                    .willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);
            givenFeeds(u, i, n);
            givenFullGateBatch(31L, 32L, 33L);

            List<InboxItemDto> items = InboxRowFixtures.read(adapter, USER_ID, 50);

            assertThat(items).extracting(InboxItemDto::sourceId, InboxItemDto::priority)
                    .containsExactlyInAnyOrder(
                            org.assertj.core.groups.Tuple.tuple(31L, InboxPriority.URGENT),
                            org.assertj.core.groups.Tuple.tuple(32L, InboxPriority.HIGH),
                            org.assertj.core.groups.Tuple.tuple(33L, InboxPriority.NORMAL));
        }

        @Test
        @DisplayName("announcement_read_status に既読があれば READ、なければ UNREAD")
        void mapsReadState() {
            LocalDateTime now = LocalDateTime.now();
            AnnouncementFeedEntity read = feed(40L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "read", "e", now, null, null);
            AnnouncementFeedEntity unread = feed(41L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "unread", "e", now, null, null);
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID))
                    .willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);
            givenFeeds(read, unread);
            given(inboxQueryService.findReadIds(eq(USER_ID), any())).willReturn(Set.of(40L));
            givenFullGateBatch(40L, 41L);

            List<InboxItemDto> items = InboxRowFixtures.read(adapter, USER_ID, 50);

            assertThat(items).extracting(InboxItemDto::sourceId, InboxItemDto::state)
                    .containsExactlyInAnyOrder(
                            org.assertj.core.groups.Tuple.tuple(40L, InboxState.READ),
                            org.assertj.core.groups.Tuple.tuple(41L, InboxState.UNREAD));
        }

        @Test
        @DisplayName("チームと組織の両スコープを、それぞれのロールを付けて読み、集約する")
        void aggregatesTeamAndOrg() {
            LocalDateTime now = LocalDateTime.now();
            AnnouncementFeedEntity teamFeed = feed(50L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "t", "e", now, null, null);
            AnnouncementFeedEntity orgFeed = feed(51L, AnnouncementScopeType.ORGANIZATION, ORG_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "o", "e", now, null, null);
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID))
                    .willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID))
                    .willReturn(List.of(ORG_ID));
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);
            givenFreshRole("ORGANIZATION", ORG_ID, ViewerRole.MEMBER);
            givenFeeds(teamFeed, orgFeed);
            givenFullGateBatch(50L, 51L);

            List<InboxItemDto> items = InboxRowFixtures.read(adapter, USER_ID, 50);

            assertThat(items).extracting(InboxItemDto::sourceId)
                    .containsExactlyInAnyOrder(50L, 51L);
            verify(inboxQueryService).findRows(List.of(
                    new ScopeAccess(AnnouncementScopeType.TEAM, TEAM_ID, "MEMBER"),
                    new ScopeAccess(AnnouncementScopeType.ORGANIZATION, ORG_ID, "MEMBER")), 51);
        }
    }

    @Nested
    @DisplayName("isVisibleTo（IDOR）")
    class Visibility {

        @Test
        @DisplayName("HIDDENはfalse、LOCKEDはtrue")
        void paymentGateVisibility() {
            AnnouncementFeedEntity hidden = feed(90L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "h", "e", LocalDateTime.now(), null, null);
            AnnouncementFeedEntity locked = feed(91L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "l", "e", LocalDateTime.now(), null, null);
            given(feedRepository.findById(90L)).willReturn(Optional.of(hidden));
            given(feedRepository.findById(91L)).willReturn(Optional.of(locked));
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID)).willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);
            given(paymentGateService.checkAccess(
                    eq(ContentGateType.ANNOUNCEMENT), eq(90L), eq(USER_ID), any(ContentGateTarget.class)))
                    .willReturn(new GateCheckResponse(false, true, List.of()));
            given(paymentGateService.checkAccess(
                    eq(ContentGateType.ANNOUNCEMENT), eq(91L), eq(USER_ID), any(ContentGateTarget.class)))
                    .willReturn(new GateCheckResponse(false, false, List.of()));

            assertThat(adapter.isVisibleTo(USER_ID, 90L)).isFalse();
            assertThat(adapter.isVisibleTo(USER_ID, 91L)).isTrue();
        }

        @Test
        @DisplayName("本人の所属スコープかつ role visibility に収まる feed は true")
        void ownScopeVisible() {
            AnnouncementFeedEntity f = feed(60L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "t", "e", LocalDateTime.now(), null, null);
            given(feedRepository.findById(60L)).willReturn(Optional.of(f));
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID))
                    .willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);
            givenFullGate(60L);

            assertThat(adapter.isVisibleTo(USER_ID, 60L)).isTrue();
        }

        @Test
        @DisplayName("未所属スコープの feed は false")
        void otherScopeInvisible() {
            AnnouncementFeedEntity f = feed(61L, AnnouncementScopeType.TEAM, 999L, "NORMAL",
                    "MEMBERS_AND_ABOVE", "t", "e", LocalDateTime.now(), null, null);
            given(feedRepository.findById(61L)).willReturn(Optional.of(f));
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID))
                    .willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);

            assertThat(adapter.isVisibleTo(USER_ID, 61L)).isFalse();
        }

        @Test
        @DisplayName("SUPPORTER に MEMBERS_AND_ABOVE の feed は false（漏洩根治・正準: SUPPORTER は内輪お知らせ不可）")
        void supporterCannotSeeMembersOnly() {
            // 正準: SUPPORTER が見られる集合は {PUBLIC, SUPPORTERS_AND_ABOVE}。MEMBERS_AND_ABOVE は含めない。
            // 従来はここを true としていた（漏洩を仕様固定していた）が、設計書 F02.6 §6.2 に反するため反転。
            AnnouncementFeedEntity f = feed(62L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "t", "e", LocalDateTime.now(), null, null);
            given(feedRepository.findById(62L)).willReturn(Optional.of(f));
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID))
                    .willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.SUPPORTER);

            assertThat(adapter.isVisibleTo(USER_ID, 62L)).isFalse();
        }

        @Test
        @DisplayName("SUPPORTER は SUPPORTERS_AND_ABOVE / PUBLIC の feed を閲覧できる")
        void supporterCanSeeSupportersAndPublic() {
            AnnouncementFeedEntity sup = feed(66L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "SUPPORTERS_AND_ABOVE", "t", "e", LocalDateTime.now(), null, null);
            AnnouncementFeedEntity pub = feed(67L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "PUBLIC", "t", "e", LocalDateTime.now(), null, null);
            given(feedRepository.findById(66L)).willReturn(Optional.of(sup));
            given(feedRepository.findById(67L)).willReturn(Optional.of(pub));
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID))
                    .willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.SUPPORTER);
            givenFullGate(66L, 67L);

            assertThat(adapter.isVisibleTo(USER_ID, 66L)).isTrue();
            assertThat(adapter.isVisibleTo(USER_ID, 67L)).isTrue();
        }

        @Test
        @DisplayName("MEMBER は MEMBERS_AND_ABOVE / SUPPORTERS_AND_ABOVE / PUBLIC の feed を全て閲覧できる（取りこぼし解消）")
        void memberCanSeeAllVisibilities() {
            AnnouncementFeedEntity members = feed(70L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "t", "e", LocalDateTime.now(), null, null);
            AnnouncementFeedEntity sup = feed(71L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "SUPPORTERS_AND_ABOVE", "t", "e", LocalDateTime.now(), null, null);
            AnnouncementFeedEntity pub = feed(72L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "PUBLIC", "t", "e", LocalDateTime.now(), null, null);
            given(feedRepository.findById(70L)).willReturn(Optional.of(members));
            given(feedRepository.findById(71L)).willReturn(Optional.of(sup));
            given(feedRepository.findById(72L)).willReturn(Optional.of(pub));
            given(membershipScopeQueryService.findActiveTeamIds(USER_ID))
                    .willReturn(List.of(TEAM_ID));
            given(membershipScopeQueryService.findActiveOrganizationIds(USER_ID)).willReturn(List.of());
            givenFreshRole("TEAM", TEAM_ID, ViewerRole.MEMBER);
            givenFullGate(70L, 71L, 72L);

            assertThat(adapter.isVisibleTo(USER_ID, 70L)).isTrue();
            assertThat(adapter.isVisibleTo(USER_ID, 71L)).isTrue();
            assertThat(adapter.isVisibleTo(USER_ID, 72L)).isTrue();
        }

        @Test
        @DisplayName("元コンテンツ削除済み（source_deleted_at != null）は false")
        void sourceDeletedInvisible() {
            AnnouncementFeedEntity f = feed(63L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "t", "e", LocalDateTime.now(), null, LocalDateTime.now());
            given(feedRepository.findById(63L)).willReturn(Optional.of(f));

            assertThat(adapter.isVisibleTo(USER_ID, 63L)).isFalse();
        }

        @Test
        @DisplayName("失効済み（expires_at <= now）は false")
        void expiredInvisible() {
            AnnouncementFeedEntity f = feed(64L, AnnouncementScopeType.TEAM, TEAM_ID, "NORMAL",
                    "MEMBERS_AND_ABOVE", "t", "e", LocalDateTime.now(), LocalDateTime.now().minusHours(1), null);
            given(feedRepository.findById(64L)).willReturn(Optional.of(f));

            assertThat(adapter.isVisibleTo(USER_ID, 64L)).isFalse();
        }

        @Test
        @DisplayName("存在しない feed は false")
        void missingInvisible() {
            given(feedRepository.findById(65L)).willReturn(Optional.empty());

            assertThat(adapter.isVisibleTo(USER_ID, 65L)).isFalse();
        }
    }
}
