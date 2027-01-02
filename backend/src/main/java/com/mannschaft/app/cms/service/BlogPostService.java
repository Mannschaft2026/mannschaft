package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.CmsMapper;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.publicview.error.PublicViewErrorCode;
import com.mannschaft.app.cms.PostPriority;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.dto.AutoSaveRequest;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.BlogPreviewTokenResponse;
import com.mannschaft.app.cms.dto.BlogPreviewTokenRevokeResponse;
import com.mannschaft.app.cms.dto.BulkActionRequest;
import com.mannschaft.app.cms.dto.BulkActionResponse;
import com.mannschaft.app.cms.dto.CreateBlogPostRequest;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.dto.RevisionResponse;
import com.mannschaft.app.cms.dto.SelfReviewRequest;
import com.mannschaft.app.cms.dto.UpdateBlogPostRequest;
import com.mannschaft.app.cms.dto.UpdatePublicVisibleResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostTagEntity;
import com.mannschaft.app.cms.media.BlogBodyMediaResolver;
import com.mannschaft.app.cms.media.BlogMediaScope;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.BlogPostTagRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.payment.service.ContentAccessState;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.publicview.service.PostAuthorSnapshotService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * ブログ記事サービス（ファサード）。
 *
 * <p>記事 CRUD・公開制御を担当する。リファクタリング第10弾で次のサブサービスへ責務分離した:
 * <ul>
 *   <li>{@link BlogPostRevisionService} — リビジョン履歴の取得/復元/保存</li>
 *   <li>{@link BlogPostShareService} — プレビュートークン（旧共有は CMP-261216-1649 で撤去）</li>
 * </ul>
 *
 * <p>本クラスは Controller から呼ばれる public シグネチャを完全維持し、
 * リビジョン・プレビュートークン系のメソッドは委譲先サブサービスへそのまま転送する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BlogPostService {

    /**
     * 自動保存を拒否する状態（公開側に出る状態。CMP-261206-0729）。PUBLISHED は公開一覧・詳細に出て、ARCHIVED は URL を
     * 直接開けば出る（F06.1）。FE の {@code frontend/app/utils/blogAutoSave.ts} の集合と同じに保つ（仕様 F06.1 に明記）。
     */
    static final Set<PostStatus> AUTO_SAVE_REJECTED_STATUSES = Set.of(PostStatus.PUBLISHED, PostStatus.ARCHIVED);

    private final BlogMediaAclService mediaAclService;
    private final BlogMediaCopyService mediaCopyService;
    /** 掲載元の個人記事の削除で写し・申請を連動させる（CMP-261207-0834。削除と同じ取引）。 */
    private final BlogPublicationCascadeService publicationCascadeService;
    private final BlogRanchPublicationCapture ranchPublicationCapture;

    private final BlogPostRepository postRepository;
    private final BlogPostTagRepository postTagRepository;
    private final CmsMapper cmsMapper;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final BlogPostRevisionService revisionService;
    private final BlogPostShareService shareService;
    // TODO: publicview ドメインが cms ドメインを参照（CLAUDE.md 原則5）。将来はイベント駆動化を検討。
    private final PostAuthorSnapshotService postAuthorSnapshotService;
    // TODO: cms ドメインが team/organization ドメインを参照（CLAUDE.md 原則5）。将来はイベント駆動化を検討。
    // 検分第2巡 残存経路チェック用（assertScopeNotProvisioned）。CrossDomainEntityImportArchTest(D-1)
    // 根治のため Entity 直参照ではなく boolean のみを返す Service API 経由にする。
    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final AccessControlService accessControlService;
    /** チーム公開範囲の閲覧上限（CMP-261124-0159・F00 §20.3）。読み取りは門、書き込みは書き込み用の別名で書き分ける。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    // TODO: cms ドメインが payment ドメインを参照（CLAUDE.md 原則5）。クロスドメイン FK は張らず
    //       PaymentGateService のメソッド呼び（ID 渡し）に限定する。将来はイベント駆動化を検討。
    private final PaymentGateService paymentGateService;

    /** 表示経路でのみ使用する本文メディア解決部品（編集経路では絶対に呼ばない。{@link #getMyPostById} 参照）。 */
    private final BlogBodyMediaResolver blogBodyMediaResolver;

    /** 複製タイトルの接尾辞を利用者の言語で解決する（messages_*.properties の {@value #DUPLICATE_TITLE_KEY}）。 */
    private final MessageSource messageSource;

    /** 複製タイトルの訳キー。値は「{0}（コピー）」の形で、{0} に元のタイトルを差し込む。 */
    static final String DUPLICATE_TITLE_KEY = "blog.post.duplicate.title";

    /** 記事タイトルの上限（{@code blog_posts.title VARCHAR(200)}・作成/更新リクエストの {@code @Size(max = 200)}）。 */
    static final int MAX_TITLE_LENGTH = 200;

    /**
     * チーム別記事一覧をページング取得する。
     *
     * <p>CMP-261007-2052: チーム非所属のログイン済みユーザーにも一覧を開く。メンバー限定
     * （{@link AccessControlService#checkMembership}）は外した。判定は次の順で行う。</p>
     * <ol>
     *   <li>スコープ判定: チームが実在・ACTIVE で、閲覧者がチームを見られること。<b>取引の外</b>で
     *       {@link BlogScopeAccessGuard#resolveVisibleTeam} が行い（Controller が先に呼ぶ）、満たさなければ
     *       「不存在」と同一の {@link CmsErrorCode#TEAM_NOT_FOUND}（404）。本メソッドは呼ばない
     *       （他ドメインへの取引の越境＝D-3T を避けるため）。</li>
     *   <li>記事判定: 記事ごとの F00 可視性・課金軸（{@link #scanVisiblePage}）。見えない記事は
     *       一覧にも件数にも入れない（下書きの列挙は作者・管理者のみ Resolver が許す）。</li>
     * </ol>
     * <p>未ログイン開放は別戦役（Controller 側で 401 のまま）。</p>
     *
     * <p>CMP-261202-1047: 閲覧者がこのチームの ADMIN/DEPUTY_ADMIN（{@code viewerManagesScope}）なら、F00 では
     * 見えない非公開（{@link #ADMIN_LISTABLE_STATUSES}）のチーム記事も一覧と件数に含める（書込の門と同じ判定。
     * 判定は取引の外で {@link BlogScopeAccessGuard#isScopeManager} が行う）。</p>
     *
     * @param teamIdStr          チームの内部Long ID文字列（門で解決済みのもの。slug も後方互換で受ける）
     * @param viewerManagesScope 閲覧者がこのチームの ADMIN/DEPUTY_ADMIN か（SYSTEM_ADMIN 単独は false）
     */
    public Page<BlogPostResponse> listByTeam(String teamIdStr, Pageable pageable, boolean viewerManagesScope) {
        if (teamIdStr == null) {
            return Page.empty(pageable);
        }
        Long teamId = resolveTeamId(teamIdStr);
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        return scanVisiblePage(pageable, viewerUserId, new ListingSource(
                request -> postRepository.findByTeamIdOrderByPinnedDescCreatedAtDesc(teamId, request),
                viewerManagesScope ? post -> teamId.equals(post.getTeamId()) : null));
    }

    /**
     * 組織別記事一覧をページング取得する。
     *
     * <p>{@link #listByTeam} と同じ契約。スコープ判定は取引の外で
     * {@link BlogScopeAccessGuard#resolveVisibleOrganization} が行う（不可視は {@link CmsErrorCode#ORG_NOT_FOUND}）。</p>
     *
     * <p>CMP-261202-1047: 閲覧者がこの組織の ADMIN/DEPUTY_ADMIN なら、非公開の組織記事（チームに属さないもの。
     * チームに属する記事の書込判定はチームのロールで行うため含めない）も一覧と件数に含める。</p>
     *
     * @param organizationIdStr  組織の内部Long ID文字列（門で解決済みのもの）。null の場合は空ページを返す。
     * @param viewerManagesScope 閲覧者がこの組織の ADMIN/DEPUTY_ADMIN か（SYSTEM_ADMIN 単独は false）
     */
    public Page<BlogPostResponse> listByOrganization(String organizationIdStr, Pageable pageable,
                                                     boolean viewerManagesScope) {
        if (organizationIdStr == null) {
            return Page.empty(pageable);
        }
        Long organizationId = resolveOrganizationId(organizationIdStr);
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        return scanVisiblePage(pageable, viewerUserId, new ListingSource(
                request -> postRepository.findByOrganizationIdOrderByPinnedDescCreatedAtDesc(organizationId, request),
                viewerManagesScope
                        ? post -> post.getTeamId() == null && organizationId.equals(post.getOrganizationId())
                        : null));
    }

    /**
     * 個人ブログ記事一覧をページング取得する。
     *
     * <p>認可根治戦役 Wave7: {@link #getBySlug} と同一の F00 可視性判定
     * （{@link ContentVisibilityChecker#filterAccessible}）で閲覧可能な記事のみへ絞り込む。
     * 本人が自分の一覧（{@code listMyPosts}）を見る場合は、Resolver が DRAFT を
     * 作成者本人に可視と判定するため、自分の下書きも見える。</p>
     */
    public Page<BlogPostResponse> listByUser(Long userId, Pageable pageable) {
        return scanVisiblePage(pageable, SecurityUtils.getCurrentUserIdOrNull(),
                request -> postRepository.findByUserIdOrderByCreatedAtDesc(userId, request));
    }

    /** スコープ管理者の一覧に、F00 で見えなくても含める状態（CMP-261202-1047。0531 はこの集合を広げる後続）。 */
    static final Set<PostStatus> ADMIN_LISTABLE_STATUSES = Set.of(PostStatus.UNPUBLISHED);

    /**
     * 一覧の取得元と、スコープ管理者の一覧に含める記事の条件（CMP-261202-1047）。
     *
     * <p>{@link #scanVisiblePage} の引数の型（{@link Function}）を変えずに条件を渡すための入れ物。引数の型を変えると
     * 番人 D-3T の凍結ストアのキー（メソッドの署名）が変わるため、署名は据え置き、本型かどうかで条件を取り出す。</p>
     *
     * @param query          ページ単位の取得
     * @param managedByViewer 閲覧者が書込スコープの管理者である記事か（閲覧者が管理者でなければ null）
     */
    private record ListingSource(Function<Pageable, Page<BlogPostEntity>> query,
                                 java.util.function.Predicate<BlogPostEntity> managedByViewer)
            implements Function<Pageable, Page<BlogPostEntity>> {

        @Override
        public Page<BlogPostEntity> apply(Pageable pageable) {
            return query.apply(pageable);
        }

        /** スコープ管理者として一覧に含める記事か（F00 の可視性とペイウォールを当てない）。 */
        boolean adminListed(BlogPostEntity post) {
            return managedByViewer != null && ADMIN_LISTABLE_STATUSES.contains(post.getStatus())
                    && managedByViewer.test(post);
        }
    }

    private Page<BlogPostResponse> scanVisiblePage(Pageable pageable, Long viewerUserId,
                                                   Function<Pageable, Page<BlogPostEntity>> source) {
        ListingSource listing = source instanceof ListingSource l ? l : null;
        int scanSize = Math.max(100, pageable.getPageSize());
        long offset = pageable.getOffset();
        long visibleTotal = 0;
        List<BlogPostResponse> result = new ArrayList<>();
        for (int scanPage = 0; ; scanPage++) {
            Page<BlogPostEntity> page = source.apply(PageRequest.of(scanPage, scanSize));
            List<BlogPostEntity> content = page.getContent();
            if (content.isEmpty()) break;
            Set<Long> ids = content.stream().map(BlogPostEntity::getId).collect(Collectors.toSet());
            // CMP-261007-2052 AC-11（Codex 検分後の改訂）: ここで例外を捕捉して握りつぶしてはならない。
            // 呼び先（ContentVisibilityChecker / PaymentGateService）は @Transactional(readOnly=true) で
            // 本メソッドの取引に参加しており、RuntimeException が抜けた時点で取引は rollback-only になる。
            // 捕捉して空ページを返しても、外側の終了時に UnexpectedRollbackException の 500 になる。
            // 課金の照会失敗は PaymentGateService#checkAccessBatch 内で HIDDEN に変換され（記事ごとの欠損も
            // 同様）、下の applyListPaywall で一覧と件数から除外される。想定外の例外はそのまま伝播させ、
            // 本文・件数を返さない（500・fail-closed）。
            Set<Long> accessibleIds = contentVisibilityChecker.filterAccessible(
                    ReferenceType.BLOG_POST, ids, viewerUserId);
            Map<Long, ContentGateTarget> targets = content.stream()
                    .map(BlogPostService::targetEntry)
                    .flatMap(Optional::stream)
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
            Map<Long, GateCheckResponse> gates = paymentGateService.checkAccessBatch(
                    ContentGateType.POST, content.stream().map(BlogPostEntity::getId).toList(), viewerUserId, targets);
            for (BlogPostEntity entity : content) {
                // CMP-261202-1047: スコープ管理者には非公開の記事を F00 の可視性とペイウォールに関わらず含める
                // （書込の門で編集・再公開できる記事を一覧から落とさない）。
                boolean adminListed = listing != null && listing.adminListed(entity);
                if (!adminListed && !accessibleIds.contains(entity.getId())) continue;
                BlogPostResponse response = adminListed
                        ? stripBody(cmsMapper.toBlogPostResponse(entity)).withAccessState(ContentAccessState.FULL.name())
                        : applyListPaywall(entity, gates == null ? null : gates.get(entity.getId()));
                if (response == null) continue;
                long index = visibleTotal++;
                if (index >= offset && result.size() < pageable.getPageSize()) result.add(response);
            }
            if (!page.hasNext()) break;
        }
        return new PageImpl<>(result, pageable, visibleTotal);
    }

    /**
     * 認証ユーザー自身のブログ記事をID指定で取得する（ステータス不問・削除済み除外）。
     *
     * <p>投稿者本人以外がアクセスした場合は POST_NOT_FOUND を返す（IDOR 対策）。</p>
     *
     * <p><b>【重要】本文メディアの署名 URL 解決を結線してはならない</b>: 本メソッドは
     * 編集画面（{@code pages/blog/posts/[id]/edit.vue}）専用の入口であり、<b>生の r2Key を
     * そのまま返すのが正しい</b>。ここで署名 URL へ解決すると、利用者が編集して保存した瞬間に
     * 期限付きの署名 URL が {@code blog_posts.body} へ永続保存され、数十分後に記事の画像が
     * 恒久的に壊れる（保存直後は正常に見えるため発見が遅れる）。解決漏れではない。</p>
     *
     * @param postId 記事 ID
     * @param userId 認証ユーザー ID
     * @return 該当する BlogPostResponse
     * @throws BusinessException 記事が存在しない、または著者が一致しない場合（CMS_001、404）
     */
    public BlogPostResponse getMyPostById(Long postId, Long userId) {
        BlogPostEntity entity = postRepository.findByIdAndAuthorIdAndDeletedAtIsNull(postId, userId)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        return cmsMapper.toBlogPostResponse(entity).toBuilder()
                .identity(entity.getSocialProfileId() != null ? "SOCIAL_PROFILE" : "REAL_NAME")
                .build();
    }

    /**
     * FOLLOWERS_ONLY を選べるのは実名の個人ブログ記事だけ（CMP-261008-1704 §2.1・AC-11）。
     * チーム・組織の記事と、匿名名義（social_profile_id あり）の記事は 400。
     */
    static void assertFollowersOnlyAllowed(Visibility visibility, Long teamId, Long organizationId,
                                                   Long socialProfileId) {
        if (visibility == Visibility.FOLLOWERS_ONLY
                && (teamId != null || organizationId != null || socialProfileId != null)) {
            throw new BusinessException(CmsErrorCode.FOLLOWERS_ONLY_NOT_ALLOWED);
        }
    }

    /**
     * slug で記事を取得する。
     *
     * <p>F00 可視性認可（{@link #getById} と同一挙動）: slug→entity 解決直後に
     * {@link ContentVisibilityChecker#assertCanView} を呼び、閲覧不可なら
     * {@link com.mannschaft.app.common.BusinessException}（{@link CmsErrorCode#POST_NOT_FOUND}=404 CMS_001。
     * 存在オラクル対策で VISIBILITY_001/004 は不存在 slug と同一応答に畳む）を投げる。これを欠くと slug 経由で他人の
     * MEMBERS_ONLY/DRAFT 記事が漏洩する（実機E2Eで捕捉した認可漏洩バグ）。
     * viewerUserId は認証コンテキストから取得する（リクエスト引数 {@code userId} は
     * スコープ解決用であり閲覧者IDではないため使用しない）。</p>
     *
     * <p>CMP-261007-2052: {@code teamId} / {@code organizationId} は、取引の外で
     * {@link BlogScopeAccessGuard#resolveVisibleScopeForDetail} が slug・数値文字列からチームはチーム・
     * 組織は組織として解決し、実在・ACTIVE・閲覧可を確認した後の内部 ID である（Controller が先に呼ぶ）。
     * 不存在・論理削除済み・PROVISIONED・閲覧不可は門が {@link CmsErrorCode#POST_NOT_FOUND}（404）に畳む。</p>
     */
    public BlogPostResponse getBySlug(Long teamId, Long organizationId, Long userId, String slug) {
        // 検分第2巡 残存経路チェック: 門を経由しない呼び出し（将来の経路変化）に備えた防御多層として、
        // PROVISIONED（承諾前の事前作成状態）スコープを POST_NOT_FOUND に畳む。
        assertScopeNotProvisioned(teamId, organizationId);

        BlogPostEntity entity;
        if (teamId != null) {
            entity = postRepository.findByTeamIdAndSlug(teamId, slug)
                    .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        } else if (organizationId != null) {
            entity = postRepository.findByOrganizationIdAndSlug(organizationId, slug)
                    .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        } else if (userId != null) {
            entity = postRepository.findByUserIdAndSlug(userId, slug)
                    .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
            // CMP-261007-2052 AC-21: 個人記事経路は、個人スコープ（team_id・organization_id とも null）で
            // user_id が一致する記事だけを返す。チーム・組織の記事を個人経路で読ませない（親スコープの門の迂回防止）。
            if (entity.getTeamId() != null || entity.getOrganizationId() != null
                    || !userId.equals(entity.getUserId())) {
                throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
            }
        } else {
            // CMP-261007-2052 AC-20: スコープ指定（teamId・organizationId・userId）がすべて未指定・空白なら 404。
            // findByUserIdAndSlug(null, slug) は user_id IS NULL ＝チーム・組織の記事に一致し、
            // 親スコープの門を通さずに不可視チームの記事を読ませてしまうため、検索に進ませない。
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
        // 可視性判定を ContentVisibilityChecker に一元化（getById と完全に同じ認可挙動）。
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        // 存在オラクル対策: 閲覧不可（他人の下書き等）は VISIBILITY_001（403）ではなく、不存在 slug と同一の
        // POST_NOT_FOUND（404 CMS_001）に畳む。403 のままだと「その slug の記事が存在する」ことが判ってしまう。
        BlogPostViewAccessGuard.assertCanViewOrNotFound(contentVisibilityChecker, entity.getId(), viewerUserId);
        // 可視性(F00)通過の「後段」でペイウォール本文ゲートを適用する（可視性 deny が優先）。
        // 表示経路なので、マスクを免れた本文のみ r2Key を署名 URL へ解決する。
        return resolveBodyMedia(
                applyPaywallMask(cmsMapper.toBlogPostResponse(entity), entity, viewerUserId), entity);
    }

    /**
     * 記事詳細を取得する。
     *
     * <p>F00 Phase B (設計書 §12.3): 可視性判定を
     * {@link ContentVisibilityChecker#assertCanView} に委譲する。
     * 閲覧不可・不在の場合は {@link com.mannschaft.app.common.BusinessException}
     * ({@link CmsErrorCode#POST_NOT_FOUND} = 404 CMS_001。存在オラクル対策で VISIBILITY_001/004 を畳む) を投げる。
     *
     * <p><b>注意（本文メディアの解決）</b>: 本メソッドは現状どの Controller からも呼ばれていない
     * （呼び出し元はテストのみ）ため、本文メディアの署名 URL 解決を結線していない。
     * <b>表示経路として Controller に繋ぐ場合は、{@link #getBySlug} と同様に
     * {@code resolveBodyMedia} を適用すること</b>。適用を忘れると本文に生の r2Key
     * （{@code blog/TEAM/12/x.png}）がそのまま返り、画像が表示されない。</p>
     */
    public BlogPostResponse getById(Long id) {
        // 実存確認 + 可視性判定を ContentVisibilityChecker に一元化する。
        // viewerUserId が null（未認証）の場合は PUBLIC かつ PUBLISHED の記事のみ可。
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        // 存在オラクル対策: 閲覧不可・不在とも POST_NOT_FOUND（404 CMS_001）に畳む（getBySlug と同一）。
        BlogPostViewAccessGuard.assertCanViewOrNotFound(contentVisibilityChecker, id, viewerUserId);
        BlogPostEntity entity = findPostOrThrow(id);
        // 可視性(F00)通過の「後段」でペイウォール本文ゲートを適用する（可視性 deny が優先）。
        return applyPaywallMask(cmsMapper.toBlogPostResponse(entity), entity, viewerUserId);
    }

    /**
     * 記事を作成する。
     *
     * <p>slug の同時作成競合（事前確認後に別リクエストが同じ slug を確定させた一意制約違反）は、
     * 自動採番なら {@link BlogSlugConflictRetryAspect} がトランザクションの外側から採番し直し、
     * 明示指定なら 409（CMS_005）にする。</p>
     *
     * <p>個人スコープの新規投稿だけは、visibility 未指定時に {@link Visibility#PRIVATE} を既定にする。
     * チーム・組織スコープ、および明示された visibility は従来どおりである。これは作成サービスの既定であり、
     * 既存行と DB スキーマの既定値は変更しない。</p>
     */
    @Transactional
    @RetryOnAutoSlugConflict
    public BlogPostResponse createPost(Long userId, CreateBlogPostRequest request) {
        PostType postType = createPostType(request);
        PostPriority priority = createPriority(request);
        Long resolvedTeamId = request.getTeamId() != null ? resolveTeamId(request.getTeamId()) : null;
        Long resolvedOrgId = request.getOrganizationId() != null ? resolveOrganizationId(request.getOrganizationId()) : null;
        Visibility visibility = createVisibility(request, resolvedTeamId, resolvedOrgId, userId);

        // チーム・組織のブログへ直接書けるのはスコープ管理者（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN）だけ
        // （掲載申請モデル。CMP-261207-0832。MEMBER・MANAGE_CONTENT の無い DEPUTY_ADMIN・SUPPORTER・非所属・
        // SYSTEM_ADMIN 単独は 403。部員は個人ブログに書いて掲載申請する）。判定は書込の門と同じ。
        // 照会は越境読み取り専用の認可境界 ScopeContentAccessGate を経由する（番人 D-3T）。
        if (resolvedTeamId != null) {
            requireScopeManager(userId, resolvedTeamId, "TEAM");
        } else if (resolvedOrgId != null) {
            requireScopeManager(userId, resolvedOrgId, "ORGANIZATION");
        }

        String slug = createSlug(userId, request, resolvedTeamId, resolvedOrgId);

        // F19.1 Phase 2: チーム/組織が REAL_NAME モードの場合に投稿者本名スナップショットを取得する（§4.7 非対称切替ルール対応）
        String authorRealNameSnapshot;
        if (resolvedTeamId != null) {
            authorRealNameSnapshot = postAuthorSnapshotService.resolveForTeamPost(resolvedTeamId, userId);
        } else if (resolvedOrgId != null) {
            authorRealNameSnapshot = postAuthorSnapshotService.resolveForOrganizationPost(resolvedOrgId, userId);
        } else {
            authorRealNameSnapshot = null;
        }

        var prepared = new CreateState(resolvedTeamId, resolvedOrgId, postType, priority, visibility,
                authorRealNameSnapshot);
        return persistCreatedPost(userId, request, prepared, slug);
    }

    record CreateState(Long teamId, Long organizationId, PostType postType, PostPriority priority,
                       Visibility visibility, String authorRealNameSnapshot) {
    }

    /** 記事のスコープを認可し、親の共通行をロックした書き込み取引で保存する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    BlogPostResponse createResolvedPost(Long userId, CreateBlogPostRequest request, CreateState state) {
        String slug = createSlug(userId, request, state.teamId(), state.organizationId());
        return persistCreatedPost(userId, request, state, slug);
    }

    private String createSlug(Long userId, CreateBlogPostRequest request, Long teamId, Long organizationId) {
        Long slugUserId = teamId == null && organizationId == null ? userId : null;
        return request.getSlug() != null
                ? requireUniqueSlug(teamId, organizationId, slugUserId, request.getSlug(), null)
                : uniqueSlug(teamId, organizationId, slugUserId, generateSlug(request.getTitle()));
    }

    private BlogPostResponse persistCreatedPost(Long userId, CreateBlogPostRequest request, CreateState state,
            String slug) {
        Long resolvedTeamId = state.teamId();
        Long resolvedOrgId = state.organizationId();
        BlogPostEntity entity = BlogPostEntity.builder()
                .teamId(resolvedTeamId)
                .organizationId(resolvedOrgId)
                .userId(resolvedTeamId == null && resolvedOrgId == null ? userId : null)
                .socialProfileId(request.getSocialProfileId())
                .authorId(userId)
                .title(request.getTitle())
                .slug(slug)
                .body(request.getBody())
                .excerpt(request.getExcerpt())
                .coverImageUrl(request.getCoverImageUrl())
                .postType(state.postType())
                .visibility(state.visibility())
                .priority(state.priority())
                .publishedAt(request.getPublishedAt())
                .archiveAt(request.getArchiveAt())
                .crossPostToTimeline(request.getCrossPostToTimeline() != null && request.getCrossPostToTimeline())
                .readingTimeMinutes(calculateReadingTime(request.getBody()))
                .seriesId(request.getSeriesId())
                .seriesOrder(request.getSeriesOrder())
                .authorRealNameSnapshot(state.authorRealNameSnapshot())
                .build();

        BlogPostEntity saved = saveAndFlushSlug(entity, request.getSlug() == null);

        mediaAclService.bindBodyMedia(saved, userId);

        // タグ紐付け
        if (request.getTagIds() != null) {
            for (Long tagId : request.getTagIds()) {
                postTagRepository.save(new BlogPostTagEntity(saved.getId(), tagId));
            }
        }

        log.info("記事作成: postId={}, slug={}", saved.getId(), saved.getSlug());
        return cmsMapper.toBlogPostResponse(saved);
    }

    static PostType createPostType(CreateBlogPostRequest request) {
        return request.getPostType() != null
                ? EnumInputParser.parse(PostType.class, request.getPostType(), "postType") : PostType.BLOG;
    }

    static PostPriority createPriority(CreateBlogPostRequest request) {
        return request.getPriority() != null
                ? EnumInputParser.parse(PostPriority.class, request.getPriority(), "priority") : PostPriority.NORMAL;
    }

    static Visibility createVisibility(CreateBlogPostRequest request, Long teamId, Long organizationId, Long userId) {
        Visibility visibility = request.getVisibility() != null
                ? EnumInputParser.parse(Visibility.class, request.getVisibility(), "visibility")
                : teamId == null && organizationId == null && userId != null ? Visibility.PRIVATE : Visibility.MEMBERS_ONLY;
        assertFollowersOnlyAllowed(visibility, teamId, organizationId, request.getSocialProfileId());
        return visibility;
    }

    /**
     * 書込の門（{@link BlogPostViewAccessGuard#canWrite}）と同じ判定を、取引の中から role ドメインへ越境せずに行う
     * （{@link ScopeContentAccessGate} 経由。D-3T）。チーム・組織の記事はスコープ ADMIN・{@code MANAGE_CONTENT} を持つ
     * DEPUTY_ADMIN、個人ブログの記事は作者本人。
     */
    private boolean canWriteViaGate(BlogPostEntity post, Long userId) {
        if (userId == null) {
            return false;
        }
        if (post.getTeamId() != null) {
            return scopeContentAccessGate.hasScopeAdminOrDelegatedPermission(
                    userId, post.getTeamId(), "TEAM", BlogPostViewAccessGuard.MANAGE_CONTENT);
        }
        if (post.getOrganizationId() != null) {
            return scopeContentAccessGate.hasScopeAdminOrDelegatedPermission(
                    userId, post.getOrganizationId(), "ORGANIZATION", BlogPostViewAccessGuard.MANAGE_CONTENT);
        }
        return userId.equals(post.getAuthorId());
    }

    /** チーム・組織のスコープ管理者でなければ 403（COMMON_002）。判定は書込の門（{@link BlogPostViewAccessGuard}）と同じ。 */
    private void requireScopeManager(Long userId, Long scopeId, String scopeType) {
        if (!scopeContentAccessGate.hasScopeAdminOrDelegatedPermission(
                userId, scopeId, scopeType, BlogPostViewAccessGuard.MANAGE_CONTENT)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 記事を更新する。slug は明示指定のみなので、同時更新の一意制約違反は 409（CMS_005）。
     */
    @Transactional
    public BlogPostResponse updatePost(Long id, Long userId, UpdateBlogPostRequest request) {
        // 最初の読みを FOR UPDATE にする（CMP-261205-0530）。同一記事の並行 PUT を直列化し、待機後は最新のコミット済みの
        // 行（version・リビジョン）を読むので、敗者は version 照合で 409 CMS_009 になり、リビジョン採番も衝突しない。
        // 非ロック読みだと REPEATABLE READ のスナップショットが勝者の更新・版を見せず、同じ番号を採って一意制約違反になる。
        BlogPostEntity entity = postRepository.findForPublicationUpdate(id)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);
        return updateAuthorizedPost(entity, id, userId, request);
    }

    /** 親の共通行の後で従来どおり記事行を排他取得し、version の比較とリビジョン保存を直列化する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    BlogPostResponse updateScopedPost(Long id, Long userId, UpdateBlogPostRequest request,
            ScopeLifecycleKind kind, Long scopeId) {
        BlogPostEntity entity = postRepository.findForPublicationUpdate(id)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        requireSameWriteScope(entity, kind, scopeId);
        BlogPostViewAccessGuard.assertNotPublicationCopy(entity);
        return updateAuthorizedPost(entity, id, userId, request);
    }

    private BlogPostResponse updateAuthorizedPost(BlogPostEntity entity, Long id, Long userId,
            UpdateBlogPostRequest request) {
        // 認可の門の後・書込（リビジョン保存・更新・タグ再紐付け）の前に、読み込んだ entity との比較だけで照合する
        assertVersionMatches(entity, request.getVersion());

        Visibility visibility = request.getVisibility() != null
                ? EnumInputParser.parse(Visibility.class, request.getVisibility(), "visibility") : entity.getVisibility();
        if (request.getVisibility() != null) {
            // 明示された visibility を検証する（未送信なら現在値を維持するので対象外）
            assertFollowersOnlyAllowed(visibility, entity.getTeamId(), entity.getOrganizationId(),
                    entity.getSocialProfileId());
        }
        PostPriority priority = request.getPriority() != null
                ? EnumInputParser.parse(PostPriority.class, request.getPriority(), "priority") : entity.getPriority();
        // 自分自身は除外して判定する。DB 照合順序は大文字小文字を区別しないため、文字列比較で自分を除くと
        // "abc" → "ABC" の変更が自分自身に一致して 409 になる。
        String slug = request.getSlug() != null
                ? requireUniqueSlug(entity.getTeamId(), entity.getOrganizationId(), entity.getUserId(),
                        request.getSlug(), entity.getId())
                : entity.getSlug();
        short readingTime = calculateReadingTime(request.getBody());

        // PUBLISHED 記事を再編集する場合、リビジョンを自動保存
        if (entity.getStatus() == PostStatus.PUBLISHED) {
            revisionService.saveRevision(entity, userId);
        }

        // 部分更新（CMP-261204-1335）: excerpt / coverImageUrl は未送信（null）なら変更なし、空文字なら明示的に消去
        entity.update(request.getTitle(), slug, request.getBody(),
                resolveOptionalText(request.getExcerpt(), entity.getExcerpt()),
                resolveOptionalText(request.getCoverImageUrl(), entity.getCoverImageUrl()),
                visibility, priority, readingTime);
        // タグだけの変更や同一内容の PUT でも version を必ず進める（entity が dirty にならないと @Version が加算されない）
        entity.forceVersionIncrement();

        // タグの再紐付け
        if (request.getTagIds() != null) {
            postTagRepository.deleteByBlogPostId(id);
            for (Long tagId : request.getTagIds()) {
                postTagRepository.save(new BlogPostTagEntity(id, tagId));
            }
        }

        BlogPostEntity saved = saveAndFlushSlug(entity, false, true);
        log.info("記事更新: postId={}", id);
        mediaAclService.bindBodyMedia(saved, userId);
        return cmsMapper.toBlogPostResponse(saved);
    }

    /**
     * 任意テキスト項目（要約・カバー画像 URL）の部分更新の解決（CMP-261204-1335）。
     * 未送信（null）は「変更なし」で現在値を保持し、空文字（空白のみを含む）は「明示的に消す」として null にする。
     */
    private static String resolveOptionalText(String requested, String current) {
        if (requested == null) {
            return current;
        }
        return requested.isBlank() ? null : requested;
    }

    /**
     * 公開ステータスを変更する。
     */
    @Transactional
    public BlogPostResponse changeStatus(Long id, Long userId, PublishRequest request) {
        BlogPostEntity entity = request.getRanchCaptureContext()!=null && request.getRanchCaptureContext().qualified()
                ? postRepository.findForPublicationUpdate(id).orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND))
                : findPostOrThrow(id);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);
        PostStatus newStatus = BlogRanchNativeMutationRules.changeStatus(entity, request, LocalDateTime.now());

        if(request.getRanchCaptureContext()!=null) ranchPublicationCapture.capture(entity,userId,request.getRanchCaptureContext(),
                java.util.Objects.equals(entity.getAuthorId(),userId) ? com.mannschaft.app.ranch.reward.api.RanchRewardEnvelope.PublicationKind.MANUAL : com.mannschaft.app.ranch.reward.api.RanchRewardEnvelope.PublicationKind.EDITOR_APPROVAL);

        BlogPostEntity saved = postRepository.save(entity);
        // flush して、応答の audit.version を加算後の値にする（編集画面が次の保存へ送る version になる）
        postRepository.flush();
        log.info("記事ステータス変更: postId={}, status={}", id, newStatus);
        return cmsMapper.toBlogPostResponse(saved);
    }

    /**
     * 記事を論理削除する。
     */
    @Transactional
    public void deletePost(Long id, Long userId) {
        BlogPostEntity entity = findPostOrThrow(id);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);
        softDeletePost(entity, id);
        cascadeIfPublicationSource(List.of(entity));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void deleteScopedPost(Long id, ScopeLifecycleKind kind, Long scopeId) {
        BlogPostEntity entity = findPostOrThrow(id);
        requireSameWriteScope(entity, kind, scopeId);
        BlogPostViewAccessGuard.assertNotPublicationCopy(entity);
        // チーム・組織の記事は掲載元にならないため、個人記事の連動処理は不要。
        softDeletePost(entity, id);
    }

    private void softDeletePost(BlogPostEntity entity, Long id) {
        entity.softDelete();
        postRepository.save(entity);
        log.info("記事削除: postId={}", id);
    }

    private static void requireSameWriteScope(BlogPostEntity entity, ScopeLifecycleKind kind, Long scopeId) {
        boolean matches = switch (kind) {
            case TEAM -> scopeId.equals(entity.getTeamId()) && entity.getOrganizationId() == null;
            case ORGANIZATION -> scopeId.equals(entity.getOrganizationId()) && entity.getTeamId() == null;
        };
        if (!matches) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
    }

    /**
     * 論理削除した記事のうち掲載元になりうる個人記事について、掲載の連動（写しの取り下げ・申請の取消・固定の解除）を
     * 同じ取引で行う（CMP-261207-0834。AC-56a〜56e・57）。チーム・組織の記事・写しは対象外。
     */
    private void cascadeIfPublicationSource(List<BlogPostEntity> deletedPosts) {
        List<Long> sources = deletedPosts.stream()
                .filter(BlogPublicationRequestTxService::isPersonalPost)
                .map(BlogPostEntity::getId)
                .toList();
        if (!sources.isEmpty()) {
            publicationCascadeService.onSourcePostsDeleted(sources);
        }
    }

    /**
     * 記事を複製する。slug は自動採番なので、同時作成の競合は {@link #createPost} と同じく採番し直す。
     *
     * <p>名義（{@code social_profile_id}）は元の記事を保つ（CMP-261206-2114。匿名名義の記事の複製が実名名義に
     * ならないように）。タイトルの接尾辞は複製した利用者の言語（{@link LocaleContextHolder}。ログイン済みは
     * users.locale）で付ける。コピー対象は F06.1「記事の複製」の節に従う。</p>
     *
     * <p>名義の持ち主・有効性の検証は {@link BlogPostDuplicateService} が本メソッドの前に行う（social ドメインへの
     * 問い合わせを本クラスのトランザクションの外に置くため）。Controller は必ずそちらを呼ぶこと。</p>
     */
    @Transactional
    @RetryOnAutoSlugConflict
    public BlogPostResponse duplicatePost(Long id, Long userId) {
        BlogPostEntity original = findPostOrThrow(id);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, original, userId);
        assertFollowersOnlyAllowed(original.getVisibility(), original.getTeamId(), original.getOrganizationId(),
                original.getSocialProfileId());
        String newSlug = uniqueSlug(original.getTeamId(), original.getOrganizationId(), original.getUserId(),
                generateSlug(original.getTitle() + "-copy"));
        short readingTime = calculateReadingTime(original.getBody());

        BlogPostEntity copy = BlogPostEntity.builder()
                .teamId(original.getTeamId())
                .organizationId(original.getOrganizationId())
                .userId(original.getUserId())
                .socialProfileId(original.getSocialProfileId())
                .authorId(userId)
                .title(duplicateTitle(original.getTitle()))
                .slug(newSlug)
                .body(original.getBody())
                .excerpt(original.getExcerpt())
                .coverImageUrl(original.getCoverImageUrl())
                .postType(original.getPostType())
                .visibility(original.getVisibility())
                .readingTimeMinutes(readingTime)
                .seriesId(original.getSeriesId())
                .build();

        BlogPostEntity saved = saveAndFlushSlug(copy, true);
        mediaCopyService.copyMedia(original, saved, userId);

        // タグのコピー
        List<BlogPostTagEntity> tags = postTagRepository.findByBlogPostId(id);
        for (BlogPostTagEntity tag : tags) {
            postTagRepository.save(new BlogPostTagEntity(saved.getId(), tag.getBlogTagId()));
        }

        log.info("記事複製: originalId={}, newId={}", id, saved.getId());
        return cmsMapper.toBlogPostResponse(saved);
    }

    /**
     * 複製タイトル（元のタイトル＋利用者の言語の接尾辞）。未対応言語は messages.properties（ja）に倒れる。
     *
     * <p>タイトルの列（{@code blog_posts.title}）は {@value #MAX_TITLE_LENGTH} 文字まで。接尾辞を付けても収まるよう、
     * 接尾辞の文字数を差し引いた長さへ元のタイトルを codePoint 単位で切り詰める（サロゲートペアを割らない）。</p>
     */
    String duplicateTitle(String originalTitle) {
        java.util.Locale locale = LocaleContextHolder.getLocale();
        String suffixOnly = messageSource.getMessage(DUPLICATE_TITLE_KEY, new Object[] {""}, locale);
        int room = Math.max(0, MAX_TITLE_LENGTH - suffixOnly.codePointCount(0, suffixOnly.length()));
        String title = originalTitle;
        if (title.codePointCount(0, title.length()) > room) {
            title = title.substring(0, title.offsetByCodePoints(0, room));
        }
        return messageSource.getMessage(DUPLICATE_TITLE_KEY, new Object[] {title}, locale);
    }

    /**
     * リビジョン一覧を取得する（{@link BlogPostRevisionService} へ委譲）。
     */
    public List<RevisionResponse> listRevisions(Long postId) {
        return revisionService.listRevisions(postId);
    }

    /**
     * リビジョンから復元する（{@link BlogPostRevisionService} へ委譲）。
     */
    @Transactional
    public BlogPostResponse restoreRevision(Long postId, Long revisionId, Long userId) {
        return revisionService.restoreRevision(postId, revisionId, userId);
    }

    /**
     * プレビュートークンを発行する（{@link BlogPostShareService} へ委譲。認可判定も委譲先で実施）。
     */
    @Transactional
    public BlogPreviewTokenResponse issuePreviewToken(Long id, Long userId) {
        return shareService.issuePreviewToken(id, userId);
    }

    /**
     * プレビュートークンを無効化する（{@link BlogPostShareService} へ委譲。認可判定も委譲先で実施）。
     */
    @Transactional
    public BlogPreviewTokenRevokeResponse revokePreviewToken(Long id, Long userId) {
        return shareService.revokePreviewToken(id, userId);
    }

    /**
     * 下書きを自動保存する（エディタ30秒間隔）。
     *
     * <p>判定の順序は「書込の門（404/403）→ version 照合（409 CMS_009）→ 状態の確認（409 CMS_030）」。
     * 公開側に出る状態（{@link #AUTO_SAVE_REJECTED_STATUSES}）の記事は、記事・version・リビジョン・本文メディアの紐付けを
     * 一切変えずに {@link CmsErrorCode#AUTO_SAVE_NOT_ALLOWED} で拒否する（CMP-261206-0729）。version を先に見るのは、
     * 編集中に他者が公開した場合（公開の PATCH で version が進む）を「他者の更新」（CMS_009）として正しく伝えるため。
     * 読んでから flush までに状態が変わっても、状態の変更は version を進めるので楽観ロックの失敗（CMS_009）に写る。</p>
     */
    @Transactional
    public BlogPostResponse autoSave(Long id, Long userId, AutoSaveRequest request) {
        BlogPostEntity entity = findPostOrThrow(id);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);
        assertVersionMatches(entity, request.getVersion());
        if (AUTO_SAVE_REJECTED_STATUSES.contains(entity.getStatus())) {
            throw new BusinessException(CmsErrorCode.AUTO_SAVE_NOT_ALLOWED);
        }

        if (request.getTitle() != null) {
            entity.update(request.getTitle(), entity.getSlug(),
                    request.getBody() != null ? request.getBody() : entity.getBody(),
                    resolveOptionalText(request.getExcerpt(), entity.getExcerpt()),
                    entity.getCoverImageUrl(), entity.getVisibility(), entity.getPriority(),
                    request.getBody() != null ? calculateReadingTime(request.getBody()) : entity.getReadingTimeMinutes());
        } else if (request.getBody() != null) {
            entity.update(entity.getTitle(), entity.getSlug(), request.getBody(),
                    resolveOptionalText(request.getExcerpt(), entity.getExcerpt()),
                    entity.getCoverImageUrl(), entity.getVisibility(), entity.getPriority(),
                    calculateReadingTime(request.getBody()));
        }

        // flush して、並行更新による楽観ロック失敗をここで CMS_009 に確定させる（応答の audit.version も更新後の値になる）
        BlogPostEntity saved = saveAndFlushSlug(entity, false, true);
        log.info("自動保存: postId={}", id);
        mediaAclService.bindBodyMedia(saved, userId);
        return cmsMapper.toBlogPostResponse(saved);
    }

    /**
     * 一括ステータス変更を実行する。
     */
    @Transactional
    public BulkActionResponse bulkAction(BulkActionRequest request, Long userId) {
        if (request.getIds().size() > 50) {
            throw new BusinessException(CmsErrorCode.BULK_LIMIT_EXCEEDED);
        }

        List<Long> skippedIds = new ArrayList<>();
        List<BlogPostEntity> deleted = new ArrayList<>();
        int processedCount = 0;
        // 一括操作は全件を同一の基準時刻で判定する（処理中に時刻が跨いで挙動が割れないように）。
        LocalDateTime baseTime = LocalDateTime.now();

        // 1 巡目: 全件の門を先に通す（どれかで 403・409 になれば、どの記事も変えずに全体を中断する）
        Map<Long, BlogPostEntity> targets = new java.util.LinkedHashMap<>();
        for (Long id : request.getIds()) {
            BlogPostEntity entity = request.getRanchCaptureContext()!=null ? postRepository.findForPublicationUpdate(id).orElse(null) : postRepository.findById(id).orElse(null);
            if (entity == null) {
                continue;
            }
            // 認可根治戦役 Wave3-B7: 一括操作は対象記事ごとに所有者/スコープADMINを検証する。
            // 閲覧できるが書込できない記事が1件でも含まれる場合は即座に403で全体を中断する
            // （fail-closed。部分適用による越境操作の既成事実化を防ぐ）。
            // CMP-261125-2033: 書込できず閲覧もできない記事は、存在オラクル対策として不存在 ID と同じく skip する。
            // CMP-261207-0834: 書込できる者が写しを含めると 409 CMS_008 で全体を中断する（AC-46a）。
            if (BlogPostViewAccessGuard.writableOrSkipHidden(
                    contentVisibilityChecker, accessControlService, entity, userId)) {
                targets.put(id, entity);
            }
        }

        // 2 巡目: 門を通った記事だけを処理する（不存在・閲覧できない記事は skipped）
        for (Long id : request.getIds()) {
            BlogPostEntity entity = targets.get(id);
            if (entity == null) {
                skippedIds.add(id);
                continue;
            }

            switch (request.getAction().toUpperCase()) {
                case "ARCHIVE" -> {
                    if (entity.getStatus() == PostStatus.PUBLISHED) {
                        entity.changeStatus(PostStatus.ARCHIVED, baseTime);
                        postRepository.save(entity);
                        processedCount++;
                    } else {
                        skippedIds.add(id);
                    }
                }
                case "DELETE" -> {
                    entity.softDelete();
                    postRepository.save(entity);
                    deleted.add(entity);
                    processedCount++;
                }
                case "PUBLISH" -> {
                    if (entity.getStatus() == PostStatus.DRAFT) {
                        // 予約公開（issue #2616・AC-17）: 既に未来の published_at を持つ記事は
                        // 「予約済み」であり、一括公開で予約時刻より前に公開してはならない。
                        // 予約時刻をそのまま渡すことで BlogPostEntity#publish が DRAFT に据え置く。
                        entity.publish(entity.getPublishedAt(), baseTime);
                        if (entity.getStatus() == PostStatus.PUBLISHED) {
                            if(request.getRanchCaptureContext()!=null) {
                                var context=request.getRanchCaptureContext().forAuthor(entity.getAuthorId());
                                ranchPublicationCapture.capture(entity,userId,context,com.mannschaft.app.ranch.reward.api.RanchRewardEnvelope.PublicationKind.BULK);
                                request.getRanchCaptureContext().collect(context);
                            }
                            postRepository.save(entity);
                            processedCount++;
                        } else {
                            // 予約中はスキップ扱い。公開はバッチが予約時刻に行う。
                            skippedIds.add(id);
                        }
                    } else {
                        skippedIds.add(id);
                    }
                }
                default -> skippedIds.add(id);
            }
        }

        // 掲載元の個人記事の削除の連動は、全件の削除を終えてから 1 回でまとめて行う（記事の件数に比例させない）
        cascadeIfPublicationSource(deleted);
        log.info("一括操作: action={}, processed={}, skipped={}", request.getAction(), processedCount, skippedIds.size());
        return new BulkActionResponse(processedCount, skippedIds, request.getAction());
    }

    /**
     * RSS/Atom フィード用の公開記事一覧を取得する。
     *
     * <p>F00 Phase E: 旧 Visibility.PUBLIC 直接フィルタを廃止し、
     * {@link ContentVisibilityChecker#filterAccessible} に可視性判定を委譲する。
     * これにより VisibilityTemplate による細粒度アクセス制御が正しく適用される。
     */
    public List<BlogPostResponse> listPublicPostsForFeed(Long teamId, Long organizationId) {
        List<BlogPostEntity> all;
        if (teamId != null) {
            all = postRepository.findTop20ByTeamIdAndStatusOrderByPublishedAtDesc(
                    teamId, PostStatus.PUBLISHED);
        } else {
            all = postRepository.findTop20ByOrganizationIdAndStatusOrderByPublishedAtDesc(
                    organizationId, PostStatus.PUBLISHED);
        }
        if (all.isEmpty()) {
            return List.of();
        }
        Set<Long> ids = all.stream().map(BlogPostEntity::getId).collect(Collectors.toSet());
        Set<Long> accessibleIds = contentVisibilityChecker.filterAccessible(
                ReferenceType.BLOG_POST, ids, null);
        List<BlogPostEntity> filtered = all.stream()
                .filter(e -> accessibleIds.contains(e.getId()))
                .collect(Collectors.toList());
        // フィード（RSS/Atom）は本文を出力しないが、有料本文が DTO に載るのを防ぐため一覧同様 body を落とす。
        return cmsMapper.toBlogPostResponseList(filtered).stream()
                .map(this::stripBody)
                .collect(Collectors.toList());
    }

    /**
     * セルフレビュー結果を処理する。
     */
    @Transactional
    public BlogPostResponse selfReview(Long postId, Long userId, SelfReviewRequest request) {
        BlogPostEntity entity = request.getRanchCaptureContext()!=null && request.getRanchCaptureContext().qualified()
                ? postRepository.findForPublicationUpdate(postId).orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND))
                : findPostOrThrow(postId);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);

        BlogRanchNativeMutationRules.selfReview(entity, request, LocalDateTime.now());

        if(request.getRanchCaptureContext()!=null) ranchPublicationCapture.capture(entity,userId,request.getRanchCaptureContext(),
                com.mannschaft.app.ranch.reward.api.RanchRewardEnvelope.PublicationKind.SELF_APPROVAL);

        BlogPostEntity saved = postRepository.save(entity);
        // flush して、応答の audit.version を加算後の値にする
        postRepository.flush();
        if (saved.getDeletedAt() != null) {
            // self-review の DELETE（牧場 native 経路を含む）。掲載元の個人記事なら写し・申請を連動させる
            cascadeIfPublicationSource(List.of(saved));
        }
        log.info("セルフレビュー: postId={}, action={}", postId, request.getAction());
        return cmsMapper.toBlogPostResponse(saved);
    }

    /**
     * F19.1 Phase 7: 投稿の public_visible フラグを切り替える。
     *
     * <p>書込の門（{@link BlogPostViewAccessGuard#canWrite}）と同じ判定で通す（CMP-261207-0832 の裁定）。
     * チーム・組織の記事はスコープ ADMIN と {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN だけ（作者本人でも
     * スコープ管理者でなければ不可）、個人ブログの記事は作者本人だけ。書けない人には、記事を閲覧できるなら
     * {@link PublicViewErrorCode#PUBLIC_011}（403）、閲覧できないなら存在オラクル対策として不存在と同一の
     * {@link CmsErrorCode#POST_NOT_FOUND}（404）を返す（CMP-261125-2033）。スコープ管理者の判定は取引の中で
     * role ドメインへ越境しないよう {@link ScopeContentAccessGate} 経由で行う（D-3T）。</p>
     *
     * <p>TODO: BlogPostService (cms ドメイン) が PublicViewErrorCode (publicview ドメイン) を参照している。
     *          将来はイベント駆動化 or cms ドメイン内に独自エラーコードを定義することで解消する。</p>
     *
     * @param postId        対象 BlogPost の ID
     * @param requestUserId 操作ユーザー ID
     * @param publicVisible true=公開ページに表示 / false=非表示
     * @throws BusinessException 記事が存在しない場合（CMS_001、404）
     * @throws BusinessException 書けない人が閲覧できない記事を操作した場合（CMS_001、404）
     * @throws BusinessException 書けない人が閲覧できる記事を操作した場合（PUBLIC_011、403）
     */
    @Transactional
    public UpdatePublicVisibleResponse patchPublicVisible(Long postId, Long requestUserId, boolean publicVisible) {
        BlogPostEntity post = findPostOrThrow(postId);
        // CMP-261207-0832: 書込可は書込の門と同じ（チーム・組織の記事はスコープ管理者、個人記事は作者本人）。
        // 書けない人は、閲覧できれば 403 PUBLIC_011、閲覧できなければ存在オラクル対策として不存在と同一の 404 CMS_001。
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, post, requestUserId,
                canWriteViaGate(post, requestUserId), PublicViewErrorCode.PUBLIC_011);
        // 写しは公開ページ表示の切替もできない（CMP-261207-0834。書込の門を通った後に封鎖する）
        BlogPostViewAccessGuard.assertNotPublicationCopy(post);
        post.updatePublicVisible(publicVisible);
        BlogPostEntity saved = postRepository.save(post);
        // flush して、加算後の version を返す（編集画面が次の保存へ送る version になる）
        postRepository.flush();
        log.info("public_visible 更新: postId={}, publicVisible={}, userId={}", postId, publicVisible, requestUserId);
        return new UpdatePublicVisibleResponse(publicVisible, saved != null ? saved.getVersion() : post.getVersion());
    }

    /**
     * ペイウォール本文ゲートを適用する（F08.9 漏洩根治）。
     *
     * <p>判定の単一真実源は対象スコープ付きの {@link PaymentGateService#checkAccess(String, Long, Long, ContentGateTarget)}
     * （content-gates/check と同一）。FE 専用ペイウォールではバイパス漏洩するため、
     * 可視性(F00)通過の<b>後段</b>で BE 側でも本文をマスクする。</p>
     *
     * <ul>
     *   <li>運営アカウント（SystemAdmin）にゲートの素通しは無い（戦役 Z-A PR4、マスター決定 2026-11-27）。
     *       課金結果に従う。対象スコープの ADMIN の扱いは {@link PaymentGateService} が決める。</li>
     *   <li>{@code accessible=false} のとき body=null。{@code titleHidden=true} なら title も null。
     *       {@code excerpt}/{@code coverImageUrl}/{@code title} はプレビュー素材として残す。</li>
     *   <li>fail-closed: {@code checkAccess} が例外または評価不能なら非表示として扱う。</li>
     * </ul>
     *
     * @param dto          マッピング済みレスポンス
     * @param entity       元エンティティ（authorId / id 参照用）
     * @param viewerUserId 閲覧者ユーザー ID（未認証は null）
     * @return ゲート適用後のレスポンス
     */
    private BlogPostResponse applyPaywallMask(BlogPostResponse dto, BlogPostEntity entity, Long viewerUserId) {
        GateCheckResponse gate;
        try {
            gate = paymentGateService.checkAccess(ContentGateType.POST, entity.getId(), viewerUserId,
                    targetOf(entity));
        } catch (Exception e) {
            // 評価不能（例外）→ null 扱いで fail-closed 経路へ統一する。
            log.warn("ペイウォール判定失敗（記事詳細）: postId={} → fail-closed 判定へ", entity.getId(), e);
            gate = null;
        }

        // checkAccess が null／例外のいずれでも、存在を秘匿して fail-closed にする。
        if (gate == null) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
        if (gate.isAccessible()) {
            // ゲートなし or 課金済 → 全文
            return dto.withAccessState(ContentAccessState.FULL.name());
        }
        // 未課金: 未充足ゲートのtitleHiddenだけで存在秘匿を決める。
        if (gate.isTitleHidden()) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
        // LOCKED は title と最小限の状態だけ。本文・要約・カバー・メディアを返さない。
        return maskContent(dto, false).withAccessState(ContentAccessState.LOCKED.name());
    }

    /**
     * 表示経路の本文について、生の r2Key を署名付き表示 URL へ解決した新インスタンスを返す。
     *
     * <p>ペイウォールでマスクされた本文（{@code body == null}）は解決しない。
     * マスクを解決処理で復活させてはならないためである。</p>
     *
     * <p><b>編集経路（{@link #getMyPostById}）では呼ばないこと</b>。署名 URL には有効期限があり、
     * 編集画面が受け取った署名 URL がそのまま保存されると {@code blog_posts.body} へ
     * 期限付き URL が永続保存され、数十分後に記事の画像が恒久的に壊れる。</p>
     */
    private BlogPostResponse resolveBodyMedia(BlogPostResponse dto, BlogPostEntity entity) {
        BlogPostResponse.BlogPostContentDto content = dto.getContent();
        if (content == null || content.body() == null) {
            return dto;
        }
        BlogMediaScope scope = BlogMediaScope.of(
                entity.getTeamId(), entity.getOrganizationId(), entity.getUserId());
        if (scope == null) {
            log.warn("本文メディア: 記事のスコープを判定できないため解決を見送る: postId={}", entity.getId());
            return dto;
        }
        String resolvedBody = blogBodyMediaResolver.resolveBody(
                content.body(), scope.scopeType(), scope.scopeId(), entity.getId());
        if (resolvedBody == null) {
            resolvedBody = content.body();
        }
        // カバー画像も本文と同じ関門で署名する（CMP-261207-0834 AC-79。写しのカバーは掲載先へ複製したキー）
        String resolvedCover = blogBodyMediaResolver.resolveCoverImage(
                content.coverImageUrl(), scope.scopeType(), scope.scopeId(), entity.getId());
        if (resolvedCover == null) {
            resolvedCover = content.coverImageUrl();
        }
        if (resolvedBody.equals(content.body()) && java.util.Objects.equals(resolvedCover, content.coverImageUrl())) {
            return dto;
        }
        BlogPostResponse.BlogPostContentDto resolved = new BlogPostResponse.BlogPostContentDto(
                content.title(),
                content.slug(),
                resolvedBody,
                content.excerpt(),
                resolvedCover);
        return dto.toBuilder().content(resolved).build();
    }

    /**
     * 本文（および任意で title）をマスクした新インスタンスを返す（{@code withReaction} と同じ toBuilder パターン）。
     */
    private BlogPostResponse maskContent(BlogPostResponse dto, boolean maskTitle) {
        BlogPostResponse.BlogPostContentDto c = dto.getContent();
        if (c == null) {
            return dto;
        }
        BlogPostResponse.BlogPostContentDto masked = new BlogPostResponse.BlogPostContentDto(
                maskTitle ? null : c.title(),
                c.slug(),
                null, // body をマスク（@JsonInclude(NON_NULL) でフィールド消滅）
                null,
                null);
        return dto.toBuilder().content(masked).build();
    }

    /**
     * 一覧用に body のみを落とした新インスタンスを返す（一覧は本文を一切返さない）。
     */
    private BlogPostResponse stripBody(BlogPostResponse dto) {
        BlogPostResponse.BlogPostContentDto c = dto.getContent();
        if (c == null || c.body() == null) {
            return dto;
        }
        BlogPostResponse.BlogPostContentDto stripped = new BlogPostResponse.BlogPostContentDto(
                c.title(), c.slug(), null, c.excerpt(), c.coverImageUrl());
        return dto.toBuilder().content(stripped).build();
    }

    /** 一覧の課金軸適用。HIDDENは除外し、LOCKEDはタイトルと状態だけ残す。 */
    private BlogPostResponse applyListPaywall(
            BlogPostEntity entity, GateCheckResponse gate) {
        BlogPostResponse dto = stripBody(cmsMapper.toBlogPostResponse(entity));
        if (gate == null) {
            return null;
        }
        if (gate.isAccessible()) {
            return dto.withAccessState(ContentAccessState.FULL.name());
        }
        if (gate.isTitleHidden()) {
            return null;
        }
        return maskContent(dto, false).withAccessState(ContentAccessState.LOCKED.name());
    }

    /**
     * コンテンツの実在スコープを支払い判定へ渡す。
     */
    private static ContentGateTarget targetOf(BlogPostEntity entity) {
        if (entity == null || entity.getId() == null) return null;
        return new ContentGateTarget(entity.getId(), entity.getTeamId(), entity.getOrganizationId());
    }

    private static Optional<Map.Entry<Long, ContentGateTarget>> targetEntry(BlogPostEntity entity) {
        ContentGateTarget target = targetOf(entity);
        return target == null ? Optional.empty() : Optional.of(Map.entry(entity.getId(), target));
    }

    /**
     * 記事エンティティを取得する。存在しない場合は例外をスローする。
     */
    BlogPostEntity findPostOrThrow(Long id) {
        return postRepository.findById(id)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
    }

    /**
     * 推定読了時間を算出する（日本語: 500文字/分、最小1分）。
     */
    private short calculateReadingTime(String body) {
        if (body == null || body.isEmpty()) {
            return 1;
        }
        int charCount = body.length();
        int minutes = (int) Math.ceil((double) charCount / 500);
        return (short) Math.max(1, minutes);
    }

    /**
     * slug を確定させる INSERT/UPDATE を即時に flush し、slug 一意制約違反をこの場で判定する。
     *
     * <p>違反した永続化コンテキストとトランザクションはロールバック専用になるため、ここでは再試行しない。
     * 自動採番なら {@link BlogSlugAutoConflictException} を投げ、{@link BlogSlugConflictRetryAspect} が
     * トランザクションの外側で採番からやり直す。明示指定なら 409（CMS_005）。slug 以外の制約違反はそのまま投げる。</p>
     */
    private BlogPostEntity saveAndFlushSlug(BlogPostEntity entity, boolean autoSlug) {
        return saveAndFlushSlug(entity, autoSlug, false);
    }

    /**
     * 保存済みの version と request の version が一致しなければ 409 CMS_009。
     * 比較は読み込んだ entity との間だけで行い、追加のクエリは発行しない。
     */
    private static void assertVersionMatches(BlogPostEntity entity, Integer requestVersion) {
        if (!java.util.Objects.equals(entity.getVersion(), requestVersion)) {
            throw new BusinessException(CmsErrorCode.VERSION_CONFLICT);
        }
    }

    /**
     * @param versionChecked true なら楽観ロック失敗（読み取りから flush までの間の並行更新）を CMS_009 に写像する
     */
    private BlogPostEntity saveAndFlushSlug(BlogPostEntity entity, boolean autoSlug, boolean versionChecked) {
        try {
            return postRepository.saveAndFlush(entity);
        } catch (ObjectOptimisticLockingFailureException e) {
            if (!versionChecked) {
                throw e;
            }
            throw new BusinessException(CmsErrorCode.VERSION_CONFLICT, e);
        } catch (DataIntegrityViolationException e) {
            if (!BlogSlugAutoConflictException.isSlugUniqueViolation(e)) {
                throw e;
            }
            throw autoSlug
                    ? new BlogSlugAutoConflictException(e)
                    : new BusinessException(CmsErrorCode.DUPLICATE_SLUG, e);
        }
    }

    /**
     * 同一スコープ（チーム・組織・個人）に生存中の同 slug があるか。論理削除済みは数えない。
     * 照合は DB の照合順序に従う（大文字小文字を区別しない＝一意制約と同じ基準）。
     *
     * @param excludeId 判定から除く記事 ID（更新時の自分自身）。作成時は {@code null}
     */
    private boolean slugExists(Long teamId, Long organizationId, Long userId, String slug, Long excludeId) {
        if (teamId != null) {
            return excludeId == null
                    ? postRepository.existsByTeamIdAndSlug(teamId, slug)
                    : postRepository.existsByTeamIdAndSlugAndIdNot(teamId, slug, excludeId);
        }
        if (organizationId != null) {
            return excludeId == null
                    ? postRepository.existsByOrganizationIdAndSlug(organizationId, slug)
                    : postRepository.existsByOrganizationIdAndSlugAndIdNot(organizationId, slug, excludeId);
        }
        // 個人スコープ。userId が null のときに user_id IS NULL（チーム・組織記事）へ一致させない
        if (userId == null) {
            return false;
        }
        return excludeId == null
                ? postRepository.existsByUserIdAndSlug(userId, slug)
                : postRepository.existsByUserIdAndSlugAndIdNot(userId, slug, excludeId);
    }

    /**
     * 明示指定された slug が同一スコープで未使用であることを確認する。使用済みなら 409（CMS_005）。
     *
     * @param excludeId 判定から除く記事 ID（更新時の自分自身）。作成時は {@code null}
     */
    private String requireUniqueSlug(Long teamId, Long organizationId, Long userId, String slug, Long excludeId) {
        if (slugExists(teamId, organizationId, userId, slug, excludeId)) {
            throw new BusinessException(CmsErrorCode.DUPLICATE_SLUG);
        }
        return slug;
    }

    /** 自動生成した base が使用済みなら -2, -3 ... の連番を付けて同一スコープで一意にする。 */
    private String uniqueSlug(Long teamId, Long organizationId, Long userId, String base) {
        if (!slugExists(teamId, organizationId, userId, base, null)) {
            return base;
        }
        for (int n = 2; n <= 1000; n++) {
            String candidate = base + "-" + n;
            if (!slugExists(teamId, organizationId, userId, candidate, null)) {
                return candidate;
            }
        }
        // 連番が尽きた場合は乱数サフィックスで確定させる（base は 180 文字以内なので 200 文字に収まる）
        return base + "-" + java.util.UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * slug を自動生成する。
     */
    private String generateSlug(String title) {
        // 英数字とハイフンのみ、それ以外はnanoidベースで生成
        String base = title.replaceAll("[^a-zA-Z0-9\\-]", "").toLowerCase();
        if (base.isEmpty()) {
            base = java.util.UUID.randomUUID().toString().substring(0, 12);
        }
        return base.substring(0, Math.min(base.length(), 180));
    }

    /**
     * チームID文字列（スラッグ or Long文字列）を内部Long IDに解決する。
     *
     * <p>後方互換のため Long 文字列（数値文字列）も受け入れる。
     * 数値でない場合はスラッグとして {@link TeamService#findIdBySlug}
     * から内部IDを引く。</p>
     *
     * @param idStr チームのスラッグまたは内部Long ID文字列
     * @return 内部Long ID
     * @throws BusinessException チームが見つからない場合（CMS_024）
     */
    private Long resolveTeamId(String idStr) {
        return BlogPostScopeSlugResolver.resolveTeamId(idStr, teamService);
    }

    /**
     * 組織ID文字列（スラッグ or Long文字列）を内部Long IDに解決する。
     *
     * <p>後方互換のため Long 文字列（数値文字列）も受け入れる。
     * 数値でない場合はスラッグとして {@link OrganizationService#findIdBySlug}
     * から内部IDを引く。</p>
     *
     * @param idStr 組織のスラッグまたは内部Long ID文字列
     * @return 内部Long ID
     * @throws BusinessException 組織が見つからない場合（CMS_025）
     */
    private Long resolveOrganizationId(String idStr) {
        return BlogPostScopeSlugResolver.resolveOrganizationId(idStr, organizationService);
    }

    /**
     * 検分第2巡 残存経路チェック用: 指定スコープ（team もしくは organization）が
     * PROVISIONED（承諾前の事前作成状態）でないことを確認する。数値 ID 直指定で
     * PROVISIONED スコープを通過させない防御多層。teamId/organizationId が
     * 両方 null（個人記事）の場合は対象外。PROVISIONED は存在秘匿のため
     * {@link CmsErrorCode#POST_NOT_FOUND} に畳む。
     *
     * <p>CI red根治（CrossDomainEntityImportArchTest, D-1）: 当初 {@code TeamEntity}/
     * {@code OrganizationEntity} を直接 import して {@code lifecycleStatus} を比較していたが、
     * cms ドメインが team/organization ドメインの Entity（の nested enum）へ新規依存する形になり
     * クロスドメイン Entity 参照番人に違反した。{@link TeamService#isProvisioned(Long)} /
     * {@link OrganizationService#isProvisioned(Long)}（boolean のみを返す既存の D-1 準拠 API、
     * 柱②-2/②-3 で新設済み）経由に変更し、Entity を一切 cms ドメインへ持ち込まない。</p>
     */
    private void assertScopeNotProvisioned(Long teamId, Long organizationId) {
        if (teamId != null && teamService.isProvisioned(teamId)) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        } else if (organizationId != null && organizationService.isProvisioned(organizationId)) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
    }
}
