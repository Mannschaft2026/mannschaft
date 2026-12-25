package com.mannschaft.app.timeline.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.timeline.dto.CreatePostRequest;
import com.mannschaft.app.timeline.dto.PostDetailResponse;
import com.mannschaft.app.timeline.dto.PostResponse;
import com.mannschaft.app.timeline.dto.TimelineFeedResponse;
import com.mannschaft.app.timeline.dto.UpdatePostRequest;
import com.mannschaft.app.timeline.service.ReachableTimelinePost;
import com.mannschaft.app.timeline.service.TimelinePostAccessGuard;
import com.mannschaft.app.timeline.service.TimelinePostAccessGuard.ManagementOperation;
import com.mannschaft.app.timeline.service.TimelinePostService;
import com.mannschaft.app.timeline.service.TimelineScopeIdResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * タイムライン投稿コントローラー。投稿のCRUD・リプライ・ピン留めAPIを提供する。
 */
@RestController
@RequestMapping("/api/v1/timeline/posts")
@Tag(name = "タイムライン投稿", description = "F04.1 タイムライン投稿CRUD")
@RequiredArgsConstructor
public class TimelinePostController {

    private final TimelinePostService postService;
    private final com.mannschaft.app.timeline.service.TimelineRanchNativeOperationFacade ranchNative;
    private final jakarta.servlet.http.HttpServletRequest servletRequest;
    /** slug/Long 文字列 → 内部 Long ID の共有リゾルバ（フィード取得経路と共通）。 */
    private final TimelineScopeIdResolver scopeIdResolver;
    /** F06.4.1 努力由来の投稿を F00 に通す共通 source guard（timeline の read TX の外で判定する）。 */
    private final com.mannschaft.app.timeline.service.TimelineEffortReadGuard effortReadGuard;
    /**
     * CMP-261216-0924: 編集・削除・ピン留めで、見えない投稿を不在と同じ 404 にする判定（判定順 1・2）。
     * 可視性は配下配信・村の在籍を引くため、書き込みトランザクションの外（ここ）で判定する。資格（403）は Service が判定する。
     */
    private final TimelinePostAccessGuard postAccessGuard;
    /**
     * 名無しさん第1弾（CMP-261222-2300）: 投稿者の在籍で名無しを決め、行ごとの操作可否を載せる。
     * 他ドメインの Repository を読むため、Service のトランザクションの外（ここ）で通す。
     */
    private final com.mannschaft.app.timeline.service.TimelinePostAuthorDecorator authorDecorator;


    /**
     * 投稿を作成する。
     *
     * <p>FE はチーム/組織タイムラインで {@code scopeId} に slug 文字列（例 {@code "team-000092"}）を
     * 送るため、サービスへ渡す前に {@link TimelineScopeIdResolver} で内部 Long ID に解決する。
     * これにより GET feed（既に slug 解決済み）と対称になり、書き込み経路の 400 を根治する。</p>
     */
    @PostMapping
    @Operation(summary = "投稿作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<PostResponse>> createPost(
            @Valid @RequestBody CreatePostRequest request) {
        Long resolvedScopeId = scopeIdResolver.resolve(request.getScopeTypeOrDefault(), request.getScopeId());
        PostResponse response = ranchNative.create(request, resolvedScopeId, SecurityUtils.getCurrentUserId(),
                servletRequest.getAttribute("originalAdminId") != null)
                .orElseGet(() -> postService.createPost(request, resolvedScopeId, SecurityUtils.getCurrentUserId()));
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.of(authorDecorator.decorate(response, SecurityUtils.getCurrentUserId())));
    }

    /**
     * 投稿詳細を取得する。
     */
    @GetMapping("/{id}")
    @Operation(summary = "投稿詳細取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<PostDetailResponse>> getPost(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        // F06.4.1: 努力由来の投稿は F00 を通るときだけ SharedRecord を載せて返す（通らなければ存在しない投稿と同じ 404）。
        PostDetailResponse response = effortReadGuard.visibleDetail(
                authorDecorator.decorate(postService.getPostDetail(id, userId), userId), userId);
        if (response == null) {
            throw new com.mannschaft.app.common.BusinessException(com.mannschaft.app.timeline.TimelineErrorCode.POST_NOT_FOUND);
        }
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 投稿を更新する。
     */
    @PatchMapping("/{id}")
    @Operation(summary = "投稿更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<PostResponse>> updatePost(
            @PathVariable Long id,
            @Valid @RequestBody UpdatePostRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        // 到達判定で取得した投稿をそのまま渡す（Service で取り直さない。取得は 1 回）
        ReachableTimelinePost post = postAccessGuard.requireReachableForManagement(id, userId, ManagementOperation.EDIT);
        PostResponse response = authorDecorator.decorate(postService.updatePost(post, request, userId), userId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 投稿を削除する（論理削除）。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "投稿削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deletePost(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        ReachableTimelinePost post = postAccessGuard.requireReachableForManagement(id, userId, ManagementOperation.DELETE);
        postService.deletePost(post, userId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 投稿のリプライ一覧を取得する。
     *
     * <p>FE の {@code getReplies} は {@code TimelineFeedResponse}
     * （{@code {data:{pinned:[],posts:[...]},meta:{nextCursor,...}}}）を期待し
     * {@code res.data.posts} / {@code res.meta.nextCursor} を読む。フィード（{@code /feed}・
     * {@code /my}）と同一形式で返すことで、旧 {@code {data:[配列]}} 形状による
     * 「返信が表示されない（常に undefined）」を根治する。クエリは FE が送る
     * {@code cursor} / {@code limit} に一致させる。リプライも {@code enrichPosts} を通して
     * 著者名/アバター・投稿元名/slug・代理主体を付与する。</p>
     */
    @GetMapping("/{id}/replies")
    @Operation(summary = "リプライ一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<TimelineFeedResponse> getReplies(
            @PathVariable Long id,
            @RequestParam(required = false) Long cursor,
            @RequestParam(defaultValue = "20") int limit) {
        Long userId = SecurityUtils.getCurrentUserId();
        // F06.4.1: 親が F00 を通らない努力由来の投稿なら、詳細と同じく存在しない投稿として 404
        if (!effortReadGuard.isVisible(id, userId)) {
            throw new com.mannschaft.app.common.BusinessException(com.mannschaft.app.timeline.TimelineErrorCode.POST_NOT_FOUND);
        }
        int pageSize = limit > 0 ? limit : 20;
        com.mannschaft.app.timeline.service.TimelineVisiblePage page = effortReadGuard.fillVisiblePage(
                cursor, pageSize,
                (position, count) -> authorDecorator.decorate(postService.getReplies(id, position, count, userId), userId),
                userId);
        return ResponseEntity.ok(TimelineFeedResponse.ofVisiblePage(List.of(), page, pageSize));
    }

    /**
     * 投稿のピン留め状態を切り替える。
     */
    @PostMapping("/{id}/pin")
    @Operation(summary = "ピン留め切替")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "切替成功")
    public ResponseEntity<ApiResponse<PostResponse>> togglePin(
            @PathVariable Long id,
            @RequestParam boolean pinned) {
        Long userId = SecurityUtils.getCurrentUserId();
        ReachableTimelinePost post = postAccessGuard.requireReachableForManagement(id, userId, ManagementOperation.PIN);
        PostResponse response = authorDecorator.decorate(postService.togglePin(post, pinned, userId), userId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
