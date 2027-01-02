package com.mannschaft.app.cms.controller;

import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import com.mannschaft.app.cms.dto.AutoSaveRequest;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.BlogPreviewTokenResponse;
import com.mannschaft.app.cms.dto.BlogPreviewTokenRevokeResponse;
import com.mannschaft.app.cms.dto.UpdatePublicVisibleRequest;
import com.mannschaft.app.cms.dto.UpdatePublicVisibleResponse;
import com.mannschaft.app.cms.dto.BlogReactionResponse;
import com.mannschaft.app.cms.dto.BulkActionRequest;
import com.mannschaft.app.cms.dto.BulkActionResponse;
import com.mannschaft.app.cms.dto.CreateBlogPostRequest;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.dto.UpdateBlogPostRequest;
import com.mannschaft.app.cms.service.BlogFeedService;
import com.mannschaft.app.cms.service.BlogPostDuplicateService;
import com.mannschaft.app.cms.service.BlogPostService;
import com.mannschaft.app.cms.service.BlogPostDirectWriteFacade;
import com.mannschaft.app.cms.service.BlogPostScopeSlugResolver;
import com.mannschaft.app.cms.service.BlogScopeAccessGuard;
import com.mannschaft.app.cms.service.BlogReactionService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedInService;
import org.springframework.lang.Nullable;

/**
 * ブログ記事コントローラー。記事のCRUD・公開制御・リビジョン管理APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/blog")
@Tag(name = "ブログ", description = "F06.1 ブログ記事CRUD・公開制御・リビジョン管理")
@RequiredArgsConstructor
public class BlogPostController {

    private final BlogPostService postService;
    private final BlogPostDirectWriteFacade postWrites;
    /** 複製の入口（名義の検証つき。CMP-261206-2114）。 */
    private final BlogPostDuplicateService duplicateService;
    private final com.mannschaft.app.cms.service.BlogPostEditSourceService editSourceService;
    private final com.mannschaft.app.cms.service.BlogRanchNativeOperationFacade ranchNative;
    private final BlogScopeAccessGuard scopeAccessGuard;
    private final BlogFeedService feedService;
    private final BlogReactionService reactionService;
    /** 記事応答のスコープ slug の付与。BlogPostService の取引の外で他ドメインの slug を引く（D-3T）。 */
    private final BlogPostScopeSlugResolver scopeSlugResolver;
    private final com.mannschaft.app.cms.service.BlogWithdrawnUserIdMasker withdrawnUserIdMasker;


    /**
     * 記事一覧を取得する。
     */
    @GetMapping("/posts")
    @Operation(summary = "記事一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<BlogPostResponse>> listPosts(
            @RequestParam(required = false) String teamId,
            @RequestParam(required = false) String organizationId,
            @RequestParam(required = false) String postType,
            @RequestParam(required = false) List<Long> tagIds,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long authorId,
            @RequestParam(required = false) String visibility,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        // フィルタパラメータは BlogPostRepository のクエリ拡張時に対応予定
        // 範囲外は丸めて 200（size は 1〜100、page は 0 以上。application.yml の max-page-size=100 に合わせる）。
        PageRequest pageRequest = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100));
        // スコープの解決と可視性の門は、BlogPostService の取引の外で先に通す（CMP-261007-2052・D-3T）。
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        Page<BlogPostResponse> result;
        if (teamId != null) {
            Long resolvedTeamId = scopeAccessGuard.resolveVisibleTeam(teamId, viewerUserId);
            // スコープ管理者の判定も取引の外で行い、真偽だけを渡す（CMP-261202-1047・D-3T）
            result = postService.listByTeam(resolvedTeamId.toString(), pageRequest,
                    scopeAccessGuard.isScopeManager(viewerUserId, true, resolvedTeamId));
        } else if (organizationId != null) {
            Long resolvedOrgId = scopeAccessGuard.resolveVisibleOrganization(organizationId, viewerUserId);
            result = postService.listByOrganization(resolvedOrgId.toString(), pageRequest,
                    scopeAccessGuard.isScopeManager(viewerUserId, false, resolvedOrgId));
        } else {
            result = postService.listByOrganization(null, pageRequest, false);
        }
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(scopeSlugResolver.attachAll(result.getContent()), meta));
    }

    /**
     * 記事詳細をslugで取得する。
     *
     * <p>{@code teamId} / {@code organizationId} は一覧と同じく slug・数値文字列の双方を受け、
     * {@link BlogScopeAccessGuard} がチーム・組織それぞれとして解決し可視性を確かめる（CMP-261007-2052）。
     * {@code Long} で受けるとグローバルの {@code ScopeSlugIdConverter} が先に働き、不在 slug だけが別の
     * エラーコードになる（存在オラクル）うえ組織の slug がチームとして解決されるため、String で受ける。
     * 門は BlogPostService の取引の外で先に通し、Service には解決済みの ID だけを渡す（D-3T）。
     * {@code userId} も同じ理由で String で受け、空白は未指定として扱う（AC-20: スコープ未指定は 404 CMS_001）。</p>
     */
    @GetMapping("/posts/{slug}")
    @Operation(summary = "記事詳細（slug）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<BlogPostResponse>> getPostBySlug(
            @PathVariable String slug,
            @RequestParam(required = false) String teamId,
            @RequestParam(required = false) String organizationId,
            @RequestParam(required = false) String userId) {
        Long currentUserId = SecurityUtils.getCurrentUserIdOrNull();
        BlogScopeAccessGuard.ResolvedScope scope =
                scopeAccessGuard.resolveVisibleScopeForDetail(teamId, organizationId, currentUserId);
        Long personalUserId = scopeAccessGuard.parsePersonalUserId(userId);
        if (scope.teamId() == null && scope.organizationId() == null && personalUserId != null) {
            // 個人ブログの持ち主が退会者・不存在なら記事不存在と同一の 404（CMP-261218-1621。取引の外で確認する）
            scopeAccessGuard.assertPersonalBlogOwnerExists(personalUserId);
        }
        BlogPostResponse response = postService.getBySlug(
                scope.teamId(), scope.organizationId(), personalUserId, slug);
        // リアクション情報（みたよ！）を付与する
        BlogReactionResponse reactionStatus = reactionService.getReactionStatus(response.getId(), currentUserId);
        response = response.withReaction(reactionStatus.isMitayo(), reactionStatus.getMitayoCount());
        return ResponseEntity.ok(ApiResponse.of(scopeSlugResolver.attach(response)));
    }

    /**
     * 編集画面用に記事の生ソースを取得する（CMP-261202-1046）。
     *
     * <p>作者本人とそのスコープの ADMIN/DEPUTY_ADMIN だけが取得できる（書込 API と同じ書込の門）。本文の署名 URL は
     * 解決しない（編集して保存すると期限付き URL が本文へ永続保存されるため）。応答の {@code audit.version} を
     * 次の PUT へ送る。</p>
     */
    @GetMapping("/posts/{id}/edit-source")
    @Operation(summary = "記事の編集用ソース取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @AuthorizedInService // BlogPostEditSourceService#getEditablePostById が書込の門（BlogPostViewAccessGuard#assertWritableOrHide）で書込可を検証する（個人記事は投稿者本人、チーム・組織の記事はスコープ ADMIN・MANAGE_CONTENT を持つ DEPUTY_ADMIN。閲覧不可は不存在と同一の404）
    public ResponseEntity<ApiResponse<BlogPostResponse>> getEditSource(@PathVariable Long id) {
        BlogPostResponse response = editSourceService.getEditablePostById(id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(scopeSlugResolver.attach(response)));
    }

    /**
     * 記事を作成する。
     */
    @PostMapping("/posts")
    @Operation(summary = "記事作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<BlogPostResponse>> createPost(
            @Valid @RequestBody CreateBlogPostRequest request) {
        BlogPostResponse response = postWrites.createPost(SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(scopeSlugResolver.attach(response)));
    }

    /**
     * 記事を更新する。
     */
    @PutMapping("/posts/{id}")
    @Operation(summary = "記事更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<BlogPostResponse>> updatePost(
            @PathVariable Long id,
            @Valid @RequestBody UpdateBlogPostRequest request) {
        BlogPostResponse response = postWrites.updatePost(id, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.ok(ApiResponse.of(scopeSlugResolver.attach(response)));
    }

    /**
     * 記事を削除する。
     */
    @DeleteMapping("/posts/{id}")
    @Operation(summary = "記事削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deletePost(@PathVariable Long id) {
        postWrites.deletePost(id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * 公開ステータスを変更する。
     */
    @PatchMapping("/posts/{id}/publish")
    @Operation(summary = "公開ステータス変更")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "変更成功")
    public ResponseEntity<ApiResponse<BlogPostResponse>> changeStatus(
            @PathVariable Long id,
            @Valid @RequestBody PublishRequest request, jakarta.servlet.http.HttpServletRequest servletRequest) {
        Long actor = SecurityUtils.getCurrentUserId();
        BlogPostResponse response = ranchNative.changeStatus(id, actor, request,
                SupportAccessContextHolder.isActive())
                .orElseGet(() -> postService.changeStatus(id, actor, request));
        return ResponseEntity.ok(ApiResponse.of(scopeSlugResolver.attach(response)));
    }

    /**
     * 下書きを自動保存する（エディタ30秒間隔）。
     */
    @PatchMapping("/posts/{id}/auto-save")
    @Operation(summary = "下書き自動保存")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "保存成功")
    public ResponseEntity<ApiResponse<BlogPostResponse>> autoSave(
            @PathVariable Long id,
            @Valid @RequestBody AutoSaveRequest request) {
        BlogPostResponse response = postService.autoSave(id, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.ok(ApiResponse.of(scopeSlugResolver.attach(response)));
    }

    /**
     * 一括ステータス変更を実行する（ARCHIVE / DELETE / PUBLISH）。
     */
    @PatchMapping("/posts/bulk")
    @Operation(summary = "一括ステータス変更")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "処理成功")
    public ResponseEntity<ApiResponse<BulkActionResponse>> bulkAction(
            @Valid @RequestBody BulkActionRequest request) {
        Long actor=SecurityUtils.getCurrentUserId();
        boolean impersonated=SupportAccessContextHolder.isActive();
        BulkActionResponse response = ranchNative.bulk(request,actor,impersonated)
                .orElseGet(() -> postService.bulkAction(request,actor));
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * RSS/Atomフィードを取得する（PUBLIC記事のみ）。
     */
    @GetMapping(value = "/feed", produces = {MediaType.APPLICATION_XML_VALUE, "application/rss+xml", "application/atom+xml"})
    @Operation(summary = "RSS/Atomフィード取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<String> getFeed(
            @RequestParam(required = false) Long teamId,
            @RequestParam(required = false) Long organizationId,
            @RequestParam(defaultValue = "rss") String format) {
        List<BlogPostResponse> posts = postService.listPublicPostsForFeed(teamId, organizationId);
        String xml = feedService.generateFeedXml(posts, format, teamId, organizationId);

        String contentType = "atom".equalsIgnoreCase(format)
                ? "application/atom+xml; charset=UTF-8"
                : "application/rss+xml; charset=UTF-8";

        return ResponseEntity.ok()
                .header("Content-Type", contentType)
                .header("Cache-Control", "public, max-age=600")
                .body(xml);
    }

    /**
     * 記事を複製する。
     */
    @PostMapping("/posts/{id}/duplicate")
    @Operation(summary = "記事複製")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "複製成功")
    public ResponseEntity<ApiResponse<BlogPostResponse>> duplicatePost(@PathVariable Long id) {
        BlogPostResponse response = duplicateService.duplicate(id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(scopeSlugResolver.attach(response)));
    }

    /**
     * リビジョン一覧を取得する。
     */
    @GetMapping("/posts/{id}/revisions")
    @Operation(summary = "リビジョン一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<com.mannschaft.app.cms.dto.RevisionResponse>>> listRevisions(
            @PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(withdrawnUserIdMasker.maskRevisions(postService.listRevisions(id))));
    }

    /**
     * リビジョンから復元する。
     */
    @PostMapping("/posts/{id}/revisions/{revisionId}/restore")
    @Operation(summary = "リビジョン復元")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "復元成功")
    @AuthorizedInService // BlogPostRevisionService#restoreRevision の書込の門（BlogPostViewAccessGuard#assertWritableOrHide）で書込可を検証する（個人記事は投稿者本人、チーム・組織の記事はスコープ ADMIN・MANAGE_CONTENT を持つ DEPUTY_ADMIN。閲覧不可は不存在と同一の404）
    public ResponseEntity<ApiResponse<BlogPostResponse>> restoreRevision(
            @PathVariable Long id,
            @PathVariable Long revisionId) {
        BlogPostResponse response = postService.restoreRevision(id, revisionId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(scopeSlugResolver.attach(response)));
    }

    /**
     * プレビュートークンを発行する。平文は応答の1回だけ返す（以後は再発行のみ。旧トークンは失効する）。
     */
    @PostMapping("/posts/{id}/preview-token")
    @Operation(summary = "プレビュートークン発行")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "発行成功")
    @AuthorizedInService // BlogPostShareService#issuePreviewToken の書込の門（BlogPostViewAccessGuard#assertWritableOrHide）で書込可を検証する（個人記事は投稿者本人、チーム・組織の記事はスコープ ADMIN・MANAGE_CONTENT を持つ DEPUTY_ADMIN。閲覧不可は不存在と同一の404）
    public ResponseEntity<ApiResponse<BlogPreviewTokenResponse>> issuePreviewToken(@PathVariable Long id) {
        BlogPreviewTokenResponse response = postService.issuePreviewToken(id, SecurityUtils.getCurrentUserId());
        // 平文トークンを含む応答なので、ブラウザや中継にキャッシュさせない。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(response));
    }

    /**
     * プレビュートークンを無効化する。
     */
    @DeleteMapping("/posts/{id}/preview-token")
    @Operation(summary = "プレビュートークン無効化")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "無効化成功（加算後の version を返す）")
    @AuthorizedInService // BlogPostShareService#revokePreviewToken の書込の門（BlogPostViewAccessGuard#assertWritableOrHide）で書込可を検証する（個人記事は投稿者本人、チーム・組織の記事はスコープ ADMIN・MANAGE_CONTENT を持つ DEPUTY_ADMIN。閲覧不可は不存在と同一の404）
    public ResponseEntity<ApiResponse<BlogPreviewTokenRevokeResponse>> revokePreviewToken(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(postService.revokePreviewToken(id, SecurityUtils.getCurrentUserId())));
    }

    /**
     * F19.1 Phase 7: ブログ投稿の public_visible フラグを切り替える。
     *
     * <p>書込の門と同じ人だけが操作できる（個人記事は投稿者本人、チーム・組織の記事はスコープ ADMIN・MANAGE_CONTENT を持つ
     * DEPUTY_ADMIN。CMP-261207-0832）。他のユーザーは、記事を閲覧できるなら 403、閲覧できないなら不存在と同一の 404 を返す（CMP-261125-2033）。</p>
     */
    @PatchMapping("/posts/{id}/public-visible")
    @Operation(summary = "投稿公開設定変更", description = "個人記事は投稿者本人、チーム・組織の記事はスコープ管理者が public_visible フラグを切り替える（F19.1 Phase 7）。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功（加算後の version を返す）")
    @AuthorizedInService // BlogPostService#patchPublicVisible が書込の門（BlogPostViewAccessGuard#assertWritableOrHide）で書込可を検証する（個人記事は投稿者本人、チーム・組織の記事はスコープ ADMIN・MANAGE_CONTENT を持つ DEPUTY_ADMIN。本メソッド上部の javadoc 参照）
    public ResponseEntity<ApiResponse<UpdatePublicVisibleResponse>> patchPublicVisible(
            @PathVariable Long id,
            @Valid @RequestBody UpdatePublicVisibleRequest req) {
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(postService.patchPublicVisible(id, userId, req.getPublicVisible())));
    }
}
