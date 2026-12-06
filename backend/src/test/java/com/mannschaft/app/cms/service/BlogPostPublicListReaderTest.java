package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("BlogPostPublicListReader（CMP-261125-2120 ALIC-1 公開ページ記事一覧の有料ゲート）")
class BlogPostPublicListReaderTest {

    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;
    private static final Long VIEWER_ID = 7L;

    private static final GateCheckResponse OPEN = new GateCheckResponse(true, false, List.of());
    private static final GateCheckResponse LOCKED = new GateCheckResponse(false, false, List.of());
    private static final GateCheckResponse HIDDEN = new GateCheckResponse(false, true, List.of());

    @Mock
    private BlogPostRepository postRepository;
    @Mock
    private PaymentGateService paymentGateService;

    @InjectMocks
    private BlogPostPublicListReader reader;

    @Test
    @DisplayName("titleHidden で未課金の記事は一覧から除き、件数にも数えない。titleHidden=false のロック中・ゲートなしは残す")
    void 未課金のタイトル秘匿記事は除外し件数も除外後() {
        BlogPostEntity open = post(1L, TEAM_ID, null);
        BlogPostEntity hidden = post(2L, TEAM_ID, null);
        BlogPostEntity locked = post(3L, TEAM_ID, null);
        givenTeamHasHidingGate();
        given(postRepository.scanPublicPostsByTeamId(eq(TEAM_ID), any(Pageable.class)))
                .willReturn(lastSlice(open, hidden, locked));
        given(paymentGateService.checkAccessBatch(eq(ContentGateType.POST), anyCollection(), eq(VIEWER_ID), anyMap()))
                .willReturn(Map.of(1L, OPEN, 2L, HIDDEN, 3L, LOCKED));

        Page<BlogPostEntity> result = reader.findPublicPostsByTeam(TEAM_ID, VIEWER_ID, false, PageRequest.of(0, 20));

        assertThat(result.getContent()).extracting(BlogPostEntity::getId).containsExactly(1L, 3L);
        assertThat(result.getTotalElements()).isEqualTo(2);
    }

    @Test
    @DisplayName("課金判定に実スコープ（チーム/組織）を渡す。未ログインは閲覧者 null で判定する")
    void 実スコープを渡して判定する() {
        BlogPostEntity orgPost = post(5L, null, ORG_ID);
        given(paymentGateService.hasHidingGateInScope(ContentGateType.POST, null, ORG_ID)).willReturn(true);
        given(postRepository.scanPublicPostsByOrganizationId(eq(ORG_ID), any(Pageable.class)))
                .willReturn(lastSlice(orgPost));
        Map<Long, ContentGateTarget> expectedTargets = Map.of(5L, new ContentGateTarget(5L, null, ORG_ID));
        given(paymentGateService.checkAccessBatch(eq(ContentGateType.POST), anyCollection(), eq(null),
                eq(expectedTargets))).willReturn(Map.of(5L, HIDDEN));

        Page<BlogPostEntity> result = reader.findPublicPostsByOrganization(ORG_ID, null, false, PageRequest.of(0, 20));

        assertThat(result.getContent()).isEmpty();
        assertThat(result.getTotalElements()).isZero();
    }

    @Test
    @DisplayName("判定結果に記事が無い（null）ときは除外する（fail-closed）")
    void 判定結果欠落は除外() {
        BlogPostEntity a = post(1L, TEAM_ID, null);
        givenTeamHasHidingGate();
        given(postRepository.scanPublicPostsByTeamId(eq(TEAM_ID), any(Pageable.class)))
                .willReturn(lastSlice(a));
        given(paymentGateService.checkAccessBatch(eq(ContentGateType.POST), anyCollection(), eq(VIEWER_ID), anyMap()))
                .willReturn(new HashMap<>());

        Page<BlogPostEntity> result = reader.findPublicPostsByTeam(TEAM_ID, VIEWER_ID, false, PageRequest.of(0, 20));

        assertThat(result.getContent()).isEmpty();
        assertThat(result.getTotalElements()).isZero();
    }

    @Test
    @DisplayName("課金判定が例外なら、その範囲の記事はすべて除外する（fail-closed）")
    void 判定例外は除外() {
        BlogPostEntity a = post(1L, TEAM_ID, null);
        givenTeamHasHidingGate();
        given(postRepository.scanPublicPostsByTeamId(eq(TEAM_ID), any(Pageable.class)))
                .willReturn(lastSlice(a));
        given(paymentGateService.checkAccessBatch(eq(ContentGateType.POST), anyCollection(), eq(VIEWER_ID), anyMap()))
                .willThrow(new IllegalStateException("判定不能"));

        Page<BlogPostEntity> result = reader.findPublicPostsByTeam(TEAM_ID, VIEWER_ID, false, PageRequest.of(0, 20));

        assertThat(result.getContent()).isEmpty();
        assertThat(result.getTotalElements()).isZero();
    }

    @Test
    @DisplayName("SYSTEM_ADMIN（迂回あり）は課金判定をせず、リポジトリのページをそのまま返す")
    void システム管理者は迂回() {
        Pageable pageable = PageRequest.of(0, 20);
        Page<BlogPostEntity> page = new PageImpl<>(List.of(post(1L, TEAM_ID, null)), pageable, 1);
        given(postRepository.findPublicPostsByTeamId(TEAM_ID, pageable)).willReturn(page);

        Page<BlogPostEntity> result = reader.findPublicPostsByTeam(TEAM_ID, VIEWER_ID, true, pageable);

        assertThat(result).isSameAs(page);
        verifyNoInteractions(paymentGateService);
    }

    @Test
    @DisplayName("除外後の並びでページ送りする（2ページ目は除外後の 21 件目から）。複数の走査ページをまたいで件数を数える")
    void 除外後の並びでページ送り() {
        // 走査ページ 1（100件）: 偶数 ID を titleHidden 未課金にする → 見えるのは 50 件
        List<BlogPostEntity> first = new ArrayList<>();
        Map<Long, GateCheckResponse> firstGates = new HashMap<>();
        for (long id = 1; id <= 100; id++) {
            first.add(post(id, TEAM_ID, null));
            firstGates.put(id, id % 2 == 0 ? HIDDEN : OPEN);
        }
        // 走査ページ 2（10件）: すべて見える
        List<BlogPostEntity> second = new ArrayList<>();
        Map<Long, GateCheckResponse> secondGates = new HashMap<>();
        for (long id = 101; id <= 110; id++) {
            second.add(post(id, TEAM_ID, null));
            secondGates.put(id, OPEN);
        }
        givenTeamHasHidingGate();
        given(postRepository.scanPublicPostsByTeamId(TEAM_ID, PageRequest.of(0, 100)))
                .willReturn(new SliceImpl<>(first, PageRequest.of(0, 100), true));
        given(postRepository.scanPublicPostsByTeamId(TEAM_ID, PageRequest.of(1, 100)))
                .willReturn(new SliceImpl<>(second, PageRequest.of(1, 100), false));
        given(paymentGateService.checkAccessBatch(eq(ContentGateType.POST), eq(ids(first)), eq(VIEWER_ID), anyMap()))
                .willReturn(firstGates);
        given(paymentGateService.checkAccessBatch(eq(ContentGateType.POST), eq(ids(second)), eq(VIEWER_ID), anyMap()))
                .willReturn(secondGates);

        Page<BlogPostEntity> result = reader.findPublicPostsByTeam(TEAM_ID, VIEWER_ID, false, PageRequest.of(1, 20));

        // 見える並び: 1,3,5,...,99（50件）, 101..110（10件）= 60件。2ページ目は 21件目(41)〜40件目(79)
        assertThat(result.getTotalElements()).isEqualTo(60);
        assertThat(result.getContent()).hasSize(20);
        assertThat(result.getContent().get(0).getId()).isEqualTo(41L);
        assertThat(result.getContent().get(19).getId()).isEqualTo(79L);
        verify(postRepository).scanPublicPostsByTeamId(TEAM_ID, PageRequest.of(1, 100));
        // 走査は件数付きのページ取得（count を伴う問い合わせ）を使わない
        verify(postRepository, never()).findPublicPostsByTeamId(any(), any());
    }

    @Test
    @DisplayName("早期判定: スコープに隠しうるゲートが無ければ、走査も課金判定もせずリポジトリのページをそのまま返す（チーム）")
    void 隠しうるゲートが無いチームはページを素通し() {
        Pageable pageable = PageRequest.of(1, 20);
        Page<BlogPostEntity> page = new PageImpl<>(List.of(post(21L, TEAM_ID, null)), pageable, 21);
        given(paymentGateService.hasHidingGateInScope(ContentGateType.POST, TEAM_ID, null)).willReturn(false);
        given(postRepository.findPublicPostsByTeamId(TEAM_ID, pageable)).willReturn(page);

        Page<BlogPostEntity> result = reader.findPublicPostsByTeam(TEAM_ID, null, false, pageable);

        assertThat(result).isSameAs(page);
        verify(postRepository, never()).scanPublicPostsByTeamId(any(), any());
        verify(paymentGateService, never()).checkAccessBatch(any(), any(), any(), any());
    }

    @Test
    @DisplayName("早期判定: スコープに隠しうるゲートが無ければ、走査も課金判定もせずリポジトリのページをそのまま返す（組織）")
    void 隠しうるゲートが無い組織はページを素通し() {
        Pageable pageable = PageRequest.of(0, 20);
        Page<BlogPostEntity> page = new PageImpl<>(List.of(post(5L, null, ORG_ID)), pageable, 1);
        given(paymentGateService.hasHidingGateInScope(ContentGateType.POST, null, ORG_ID)).willReturn(false);
        given(postRepository.findPublicPostsByOrganizationId(ORG_ID, pageable)).willReturn(page);

        Page<BlogPostEntity> result = reader.findPublicPostsByOrganization(ORG_ID, VIEWER_ID, false, pageable);

        assertThat(result).isSameAs(page);
        verify(postRepository, never()).scanPublicPostsByOrganizationId(any(), any());
        verify(paymentGateService, never()).checkAccessBatch(any(), any(), any(), any());
    }

    @Test
    @DisplayName("早期判定: スコープに隠しうるゲートが有れば、件数を発行しない走査で記事ごとに判定する（ページ取得は使わない）")
    void 隠しうるゲートが有るスコープは走査する() {
        BlogPostEntity open = post(1L, TEAM_ID, null);
        BlogPostEntity hidden = post(2L, TEAM_ID, null);
        givenTeamHasHidingGate();
        given(postRepository.scanPublicPostsByTeamId(TEAM_ID, PageRequest.of(0, 100))).willReturn(lastSlice(open, hidden));
        given(paymentGateService.checkAccessBatch(eq(ContentGateType.POST), anyCollection(), eq(null), anyMap()))
                .willReturn(Map.of(1L, OPEN, 2L, HIDDEN));

        Page<BlogPostEntity> result = reader.findPublicPostsByTeam(TEAM_ID, null, false, PageRequest.of(0, 20));

        assertThat(result.getContent()).extracting(BlogPostEntity::getId).containsExactly(1L);
        assertThat(result.getTotalElements()).isEqualTo(1);
        verify(postRepository, never()).findPublicPostsByTeamId(any(), any());
    }

    @Test
    @DisplayName("早期判定が例外なら、隠しうるゲートが有るものとして走査し記事ごとに判定する（fail-closed）")
    void 早期判定の例外は走査に回す() {
        BlogPostEntity hidden = post(2L, TEAM_ID, null);
        given(paymentGateService.hasHidingGateInScope(ContentGateType.POST, TEAM_ID, null))
                .willThrow(new IllegalStateException("判定不能"));
        given(postRepository.scanPublicPostsByTeamId(TEAM_ID, PageRequest.of(0, 100))).willReturn(lastSlice(hidden));
        given(paymentGateService.checkAccessBatch(eq(ContentGateType.POST), anyCollection(), eq(VIEWER_ID), anyMap()))
                .willReturn(Map.of(2L, HIDDEN));

        Page<BlogPostEntity> result = reader.findPublicPostsByTeam(TEAM_ID, VIEWER_ID, false, PageRequest.of(0, 20));

        assertThat(result.getContent()).isEmpty();
        assertThat(result.getTotalElements()).isZero();
        verify(postRepository, never()).findPublicPostsByTeamId(any(), any());
    }

    private void givenTeamHasHidingGate() {
        given(paymentGateService.hasHidingGateInScope(ContentGateType.POST, TEAM_ID, null)).willReturn(true);
    }

    /** 走査の最後の断片（次なし）。 */
    private static Slice<BlogPostEntity> lastSlice(BlogPostEntity... posts) {
        return new SliceImpl<>(List.of(posts), PageRequest.of(0, 100), false);
    }

    private static List<Long> ids(List<BlogPostEntity> posts) {
        return posts.stream().map(BlogPostEntity::getId).toList();
    }

    private static BlogPostEntity post(Long id, Long teamId, Long orgId) {
        return BlogPostEntity.builder()
                .id(id)
                .teamId(teamId).organizationId(orgId).authorId(1L)
                .title("記事 " + id).slug("slug-" + id).body("本文")
                .visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED).publicVisible(true)
                .build();
    }
}
