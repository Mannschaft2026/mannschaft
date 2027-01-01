package com.mannschaft.app.admin.controller;

import com.mannschaft.app.admin.dto.CreateFeedbackRequest;
import com.mannschaft.app.admin.dto.FeedbackResponse;
import com.mannschaft.app.admin.service.FeedbackService;
import com.mannschaft.app.admin.service.FeedbackVoteService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.SelfScopedEndpoint;

/**
 * 一般ユーザー向けフィードバック（目安箱）コントローラー。
 */
@RestController
@RequestMapping("/api/v1/feedbacks")
@Tag(name = "フィードバック", description = "F10.1 フィードバック投稿・投票API")
@RequiredArgsConstructor
public class FeedbackController {

    private final FeedbackService feedbackService;
    private final FeedbackVoteService feedbackVoteService;


    /**
     * フィードバックを投稿する。
     *
     * <p>本文の宛先（scopeType / scopeId）を受け取るため自己スコープ EP ではない。
     * TEAM / ORGANIZATION 宛ては {@code FeedbackService#createFeedback} が
     * {@code AccessControlService#checkMembership} で投稿者の在籍を検証し、GENERAL（運営宛て）は
     * 認証済みの誰でも投稿できる（CMP-260917-1135）。</p>
     */
    @PostMapping
    @Operation(summary = "フィードバック投稿")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "投稿成功")
    public ResponseEntity<ApiResponse<FeedbackResponse>> createFeedback(
            @Valid @RequestBody CreateFeedbackRequest request) {
        FeedbackResponse response = feedbackService.createFeedback(request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 自分のフィードバック一覧を取得する。
     *
     * <p>サポート閲覧（F10.9）中は匿名・記名を問わず 403（SUPPORT_ACCESS_004）。本人の許可があっても、
     * 運営に匿名の投稿者が分かるのを防ぐ（CMP-261228-0549）。</p>
     */
    @SupportAccessDenied
    @SelfScopedEndpoint("FeedbackService#getMyFeedbacks は"
        + "SecurityUtils.getCurrentUserId() のフィードバックのみ findBySubmittedBy で返す")
    @GetMapping("/me")
    @Operation(summary = "自分のフィードバック一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<FeedbackResponse>> getMyFeedbacks(Pageable pageable) {
        Page<FeedbackResponse> page = feedbackService.getMyFeedbacks(SecurityUtils.getCurrentUserId(), pageable);
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                page.getTotalElements(), page.getNumber(), page.getSize(), page.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(page.getContent(), meta));
    }

    /**
     * フィードバックに投票する。
     *
     * <p>FeedbackVoteService#vote は、SecurityUtils.getCurrentUserId() がその意見を見られることを検証し、
     * 見られない場合は存在しない ID と同じ 404（ADMIN_FB_003）を返す。重複投票はその後に防ぐ。</p>
     */
    @AuthorizedInService
    @PostMapping("/{id}/votes")
    @Operation(summary = "フィードバック投票")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "投票成功")
    public ResponseEntity<Void> vote(@PathVariable Long id) {
        feedbackVoteService.vote(id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    /**
     * フィードバックの投票を取り消す。
     *
     * <p>FeedbackService#unvote は SecurityUtils.getCurrentUserId() 自身の
     * 投票のみ existsByFeedbackIdAndUserId で検証してから取り消す。</p>
     */
    @AuthorizedInService
    @DeleteMapping("/{id}/votes")
    @Operation(summary = "フィードバック投票取消")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "取消成功")
    public ResponseEntity<Void> unvote(@PathVariable Long id) {
        feedbackService.unvote(id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }
}
