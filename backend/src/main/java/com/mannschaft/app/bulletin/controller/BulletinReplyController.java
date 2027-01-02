package com.mannschaft.app.bulletin.controller;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.CreateReplyRequest;
import com.mannschaft.app.bulletin.dto.ReplyResponse;
import com.mannschaft.app.bulletin.dto.UpdateReplyRequest;
import com.mannschaft.app.bulletin.service.BulletinReplyService;
import com.mannschaft.app.bulletin.service.BulletinReplyWriteFacade;
import com.mannschaft.app.bulletin.service.BulletinReplyWritePrecheck;
import com.mannschaft.app.bulletin.service.BulletinReplyResponseEnricher;
import com.mannschaft.app.bulletin.service.BulletinScopeIdResolver;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;

/**
 * 掲示板返信コントローラー。返信のCRUD APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/{scopeType}/{scopeId}/bulletin/threads/{threadId}/replies")
@Tag(name = "掲示板返信", description = "F05.1 掲示板返信CRUD")
@RequiredArgsConstructor
public class BulletinReplyController {

    private final BulletinReplyService replyService;
    private final BulletinReplyWriteFacade replyWrites;
    private final BulletinReplyWritePrecheck replyPrecheck;
    private final BulletinReplyResponseEnricher responseEnricher;
    private final BulletinScopeIdResolver scopeIdResolver;


    /**
     * 返信一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "返信一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<ReplyResponse>> listReplies(
            @PathVariable String scopeType,
            @PathVariable String scopeId,
            @PathVariable Long threadId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        ScopeType type = ScopeType.fromScopedPath(scopeType);
        Long resolvedScopeId = scopeIdResolver.resolve(type, scopeId);
        Page<ReplyResponse> result = responseEnricher.enrich(replyService.listReplies(
                type, resolvedScopeId, threadId, SecurityUtils.getCurrentUserId(), PageRequest.of(page, size)));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    /**
     * 返信を作成する。
     */
    @PostMapping
    @Operation(summary = "返信作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<ReplyResponse>> createReply(
            @PathVariable String scopeType,
            @PathVariable String scopeId,
            @PathVariable Long threadId,
            @Valid @RequestBody CreateReplyRequest request) {
        ScopeType type = ScopeType.fromScopedPath(scopeType);
        Long resolvedScopeId = scopeIdResolver.resolve(type, scopeId);
        Long userId = SecurityUtils.getCurrentUserId();
        var target = replyWrites.captureScoped(type, resolvedScopeId, threadId);
        ReplyResponse author = responseEnricher.enrich(replyPrecheck.precheckCreate(
                type, resolvedScopeId, threadId, userId, request.getParentId()));
        ReplyResponse saved = target.isPresent()
                ? replyWrites.create(target.get(), request.getParentId(), userId, request.getBody())
                : replyService.createReply(type, resolvedScopeId, threadId, userId, request);
        ReplyResponse response = saved.toBuilder().authorId(author.getAuthorId()).author(author.getAuthor()).build();
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 返信を更新する。
     */
    @PutMapping("/{replyId}")
    @Operation(summary = "返信更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<ReplyResponse>> updateReply(
            @PathVariable String scopeType,
            @PathVariable String scopeId,
            @PathVariable Long threadId,
            @PathVariable Long replyId,
            @Valid @RequestBody UpdateReplyRequest request) {
        ScopeType type = ScopeType.fromScopedPath(scopeType);
        Long resolvedScopeId = scopeIdResolver.resolve(type, scopeId);
        Long userId = SecurityUtils.getCurrentUserId();
        var target = replyWrites.captureScoped(type, resolvedScopeId, threadId);
        ReplyResponse author = responseEnricher.enrich(replyPrecheck.precheckUpdate(
                type, resolvedScopeId, threadId, replyId, userId));
        ReplyResponse saved = target.isPresent()
                ? replyWrites.update(target.get(), replyId, userId, request.getBody())
                : replyService.updateReply(type, resolvedScopeId, threadId, replyId, userId, request);
        ReplyResponse response = saved.toBuilder().authorId(author.getAuthorId()).author(author.getAuthor()).build();
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 返信を削除する。
     */
    @DeleteMapping("/{replyId}")
    @Operation(summary = "返信削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteReply(
            @PathVariable String scopeType,
            @PathVariable String scopeId,
            @PathVariable Long threadId,
            @PathVariable Long replyId) {
        ScopeType type = ScopeType.fromScopedPath(scopeType);
        Long resolvedScopeId = scopeIdResolver.resolve(type, scopeId);
        Long userId = SecurityUtils.getCurrentUserId();
        var scope = replyWrites.captureScoped(type, resolvedScopeId, threadId);
        if (scope.isPresent()) {
            replyWrites.delete(scope.get(), replyId, userId);
        } else {
            replyService.deleteReply(type, resolvedScopeId, threadId, replyId, userId);
        }
        return ResponseEntity.noContent().build();
    }
}
