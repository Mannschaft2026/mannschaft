package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 未ログイン公開ページの記事一覧（{@code GET /api/v1/public/(teams|organizations)/{id}/posts}）を、
 * titleHidden の有料ゲートを通したうえで返す部品（CMP-261125-2120 ALIC-1）。
 *
 * <p>公開一覧はこれまで記事の公開条件（PUBLIC・PUBLISHED・public_visible）だけで記事を返していたため、
 * 公開詳細（{@code PublicPostQueryService#applyPaywallToPublicDetail}）が 404 で隠す titleHidden の有料記事の
 * ID とタイトルを、未ログイン・未課金の閲覧者にも返していた（存在オラクル）。本クラスは公開詳細と同じ範囲に揃える。</p>
 *
 * <ul>
 *   <li>titleHidden の有料ゲートを満たさない記事（未課金）は一覧から除き、件数（totalElements）にも数えない。
 *       ページ送りは除外後の並びで行う（件数・ページ数から存在が分からないようにする）。</li>
 *   <li>課金判定ができない（判定結果に記事が無い・例外）記事も除く（fail-closed）。</li>
 *   <li>{@code titleHidden=false} で未課金（ロック中）の記事は従来どおり一覧に出す（公開詳細もタイトルは返す）。</li>
 *   <li>SYSTEM_ADMIN は公開詳細と同じく有料ゲートを迂回する（呼び出し側が {@code bypassPaywall} で渡す）。</li>
 * </ul>
 *
 * <p><b>走査の費用を抑える早期判定</b>: 未ログインでも叩ける API なので、まずスコープ（チーム／組織）に
 * 未課金者から記事を隠しうるゲート（titleHidden、または判定で不整合になる課金項目）があるかを
 * {@link PaymentGateService#hasHidingGateInScope} の 1 本の問い合わせで調べる。無ければ一括判定はどの記事も隠さないので、
 * 走査せずリポジトリのページ（{@code findPublicPostsBy*}）をそのまま返す。有る（または早期判定が例外で分からない）ときだけ
 * 全件を走査する。走査は件数（count）を発行しない {@code scanPublicPostsBy*}（{@link Slice}）で {@value #SCAN_SIZE} 件ずつ読み、
 * 1 回ごとに課金の一括判定（問い合わせ 3 本）を行う。</p>
 *
 * <p><b>なぜ {@code @Transactional} を付けないのか</b>: 判定は payment ドメインの {@link PaymentGateService} を
 * その取引で呼ぶ。publicview の取引の中から呼ぶと取引がドメインの外へ越境する（D-3T 番人、CLAUDE.md DB 設計の原則 #5）。
 * 呼び出し側（{@code PublicPostQueryService} の一覧）は取引を張らずに本クラスを呼ぶ。{@link BlogPostIdReadGate} と同じ方式である。</p>
 *
 * <p><b>なぜ Spring の部品にせず呼び出し側が生成するのか</b>: 呼び出し側の {@code PublicPostQueryService} は
 * コンストラクタの引数型の並びが凍結番人（D-3・D-5）の照合キーに入っており、依存を1つ足すだけで既存の凍結行が
 * 新規違反に化ける。番人を緩めず・凍結行を付け替えずに済むよう、呼び出し側が既に持つ {@link BlogPostRepository} と
 * {@link PaymentGateService} を受け取って都度生成する（状態を持たないので生成の費用は無視できる）。
 * 呼び出し側の凍結行を chip-away（違反の解消で凍結行を外す）する際に Spring の部品（Bean）へ改め、注入に切り替える。</p>
 */
@Slf4j
public final class BlogPostPublicListReader {

    /** 除外のために記事を走査する 1 回あたりの件数（ログイン後の一覧 {@code BlogPostService#scanVisiblePage} と同じ）。 */
    static final int SCAN_SIZE = 100;

    private final BlogPostRepository postRepository;
    private final PaymentGateService paymentGateService;

    /**
     * @param postRepository     記事リポジトリ
     * @param paymentGateService 課金判定（payment ドメイン。自分の取引で判定する）
     */
    public BlogPostPublicListReader(BlogPostRepository postRepository, PaymentGateService paymentGateService) {
        this.postRepository = Objects.requireNonNull(postRepository);
        this.paymentGateService = Objects.requireNonNull(paymentGateService);
    }

    /**
     * チームの公開記事一覧を、titleHidden の有料ゲートを通して返す。
     *
     * @param teamId        チーム ID（公開状態の確認は呼び出し側で済んでいること）
     * @param viewerUserId  閲覧者 ID（未ログインは null）
     * @param bypassPaywall 有料ゲートを迂回するか（SYSTEM_ADMIN のみ true）
     * @param pageable      ページ指定
     * @return 除外後のページ（件数も除外後）
     */
    public Page<BlogPostEntity> findPublicPostsByTeam(Long teamId, Long viewerUserId, boolean bypassPaywall,
                                                      Pageable pageable) {
        return read(request -> postRepository.findPublicPostsByTeamId(teamId, request),
                request -> postRepository.scanPublicPostsByTeamId(teamId, request),
                () -> paymentGateService.hasHidingGateInScope(ContentGateType.POST, teamId, null),
                viewerUserId, bypassPaywall, pageable);
    }

    /**
     * 組織の公開記事一覧を、titleHidden の有料ゲートを通して返す。
     *
     * @see #findPublicPostsByTeam(Long, Long, boolean, Pageable)
     */
    public Page<BlogPostEntity> findPublicPostsByOrganization(Long organizationId, Long viewerUserId,
                                                              boolean bypassPaywall, Pageable pageable) {
        return read(request -> postRepository.findPublicPostsByOrganizationId(organizationId, request),
                request -> postRepository.scanPublicPostsByOrganizationId(organizationId, request),
                () -> paymentGateService.hasHidingGateInScope(ContentGateType.POST, null, organizationId),
                viewerUserId, bypassPaywall, pageable);
    }

    /**
     * @param pageSource  隠す記事が無いときにそのまま返すページの取得（件数付き）
     * @param scanSource  除外のための走査（件数を発行しない）
     * @param hidingProbe スコープに隠しうるゲートがあるかの早期判定
     */
    private Page<BlogPostEntity> read(Function<Pageable, Page<BlogPostEntity>> pageSource,
                                      Function<Pageable, Slice<BlogPostEntity>> scanSource,
                                      BooleanSupplier hidingProbe, Long viewerUserId,
                                      boolean bypassPaywall, Pageable pageable) {
        if (bypassPaywall || !mayHide(hidingProbe)) {
            return pageSource.apply(pageable);
        }
        int scanSize = Math.max(SCAN_SIZE, pageable.getPageSize());
        long offset = pageable.getOffset();
        long visibleTotal = 0;
        List<BlogPostEntity> result = new ArrayList<>();
        // 走査の位置は断片の nextPageable で進める（ページ要求の生の構築をしない。PageRequestConstructionGuardTest）
        Pageable request = PageRequests.of(0, scanSize);
        while (true) {
            Slice<BlogPostEntity> slice = scanSource.apply(request);
            List<BlogPostEntity> content = slice.getContent();
            if (content.isEmpty()) {
                break;
            }
            Map<Long, GateCheckResponse> gates = checkGates(content, viewerUserId);
            for (BlogPostEntity post : content) {
                if (isHiddenByPaywall(gates.get(post.getId()))) {
                    continue;
                }
                long index = visibleTotal++;
                if (index >= offset && result.size() < pageable.getPageSize()) {
                    result.add(post);
                }
            }
            if (!slice.hasNext()) {
                break;
            }
            request = slice.nextPageable();
        }
        return new PageImpl<>(result, pageable, visibleTotal);
    }

    /**
     * スコープに隠しうるゲートがあるか。早期判定が例外で分からないときは「有る」として走査に回し、
     * 記事ごとの一括判定で除外させる（fail-closed。早期判定の失敗で秘匿記事を素通しさせない）。
     */
    private static boolean mayHide(BooleanSupplier hidingProbe) {
        try {
            return hidingProbe.getAsBoolean();
        } catch (RuntimeException e) {
            log.warn("ペイウォールの早期判定失敗（公開一覧）→ fail-closed で全件を走査して記事ごとに判定する", e);
            return true;
        }
    }

    /**
     * 記事の実スコープを束縛して課金を一括判定する。判定できないときは空の結果を返し、
     * 呼び出し側で全件を除外させる（fail-closed。公開詳細が判定失敗を 404 にするのと同じ向き）。
     */
    private Map<Long, GateCheckResponse> checkGates(List<BlogPostEntity> content, Long viewerUserId) {
        List<Long> ids = content.stream().map(BlogPostEntity::getId).toList();
        Map<Long, ContentGateTarget> targets = content.stream()
                .collect(Collectors.toMap(BlogPostEntity::getId,
                        post -> new ContentGateTarget(post.getId(), post.getTeamId(), post.getOrganizationId())));
        try {
            Map<Long, GateCheckResponse> gates =
                    paymentGateService.checkAccessBatch(ContentGateType.POST, ids, viewerUserId, targets);
            return gates == null ? Map.of() : gates;
        } catch (RuntimeException e) {
            log.warn("ペイウォール判定失敗（公開一覧）: postIds={} → fail-closed で一覧から除外", ids, e);
            return Map.of();
        }
    }

    /** 公開詳細と同じ基準: 判定不能（null）と titleHidden の未課金は隠す。ロック中（titleHidden=false）は隠さない。 */
    private static boolean isHiddenByPaywall(GateCheckResponse gate) {
        return gate == null || (!gate.isAccessible() && gate.isTitleHidden());
    }
}
