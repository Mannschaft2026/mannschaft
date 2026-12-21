package com.mannschaft.app.cms.controller;

import com.mannschaft.app.cms.dto.PublicationRequestApplyRequest;
import com.mannschaft.app.cms.dto.PublicationRequestApproveRequest;
import com.mannschaft.app.cms.dto.PublicationRequestRejectRequest;
import com.mannschaft.app.cms.dto.PublicationRequestResponse;
import com.mannschaft.app.cms.service.BlogPublicationRequestService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedInService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 個人ブログ記事の掲載申請 API（CMP-261207-0834。仕様 F06.1「掲載申請フロー」）。
 *
 * <p>申請・取消は申請者本人（{@code /users/me}）、承認・却下・取り下げは掲載先のスコープ管理者（取り下げは写しの作者も）
 * が使う。認可はすべて {@link BlogPublicationRequestService} の門で判定する（他ドメインを取引の外で引くため）。</p>
 */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "ブログ掲載申請", description = "F06.1 個人ブログ記事のチーム・組織への掲載申請と審査")
@RequiredArgsConstructor
public class BlogPublicationController {

    private final BlogPublicationRequestService publicationRequestService;

    /**
     * 個人ブログ記事の掲載を申請する。掲載先の承認不要が ON なら即掲載する。
     */
    @PostMapping("/users/me/blog/posts/{id}/publication-requests")
    @Operation(summary = "掲載申請", operationId = "applyBlogPublicationRequest")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "申請成功（承認不要なら即掲載）")
    @AuthorizedInService // BlogPublicationRequestService#apply が掲載先の門（BlogPublicationTargetGuard: 実在・ACTIVE・未アーカイブで作者が正式メンバー以上。不適格は 404 CMS_024/025）と記事の門（作者本人の個人記事のみ。見えない記事は不存在と同一の 404 CMS_001、見える他人の記事は 403 COMMON_002）を検証する
    public ResponseEntity<ApiResponse<PublicationRequestResponse>> apply(
            @PathVariable Long id,
            @Valid @RequestBody PublicationRequestApplyRequest request) {
        PublicationRequestResponse response = publicationRequestService.apply(id, SecurityUtils.getCurrentUserId(),
                request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 自分の審査待ちの掲載申請を取り消す。
     */
    @DeleteMapping("/users/me/blog/publication-requests/{requestId}")
    @Operation(summary = "掲載申請の取消", operationId = "cancelBlogPublicationRequest")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "取消成功")
    @AuthorizedInService // BlogPublicationRequestTxService#cancel が申請者本人であることを検証する（他人の申請・不存在・不正な ID は同一の 404 CMS_033）
    public ResponseEntity<Void> cancel(@PathVariable String requestId) {
        publicationRequestService.cancel(requestId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * 掲載申請を承認する（写しを作る、または既存の写しの中身を差し替える）。
     */
    @PatchMapping("/blog/publication-requests/{requestId}/approve")
    @Operation(summary = "掲載申請の承認", operationId = "approveBlogPublicationRequest")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "承認成功")
    @AuthorizedInService // BlogPublicationReviewAccessGuard が掲載先のスコープ管理者（ADMIN・MANAGE_CONTENT を持つ DEPUTY_ADMIN）を検証する（所属者は 403 COMMON_002、部外者・不存在・掲載先の削除は同一の 404 CMS_033）
    public ResponseEntity<ApiResponse<PublicationRequestResponse>> approve(
            @PathVariable String requestId,
            @Valid @RequestBody PublicationRequestApproveRequest request) {
        return ResponseEntity.ok(ApiResponse.of(
                publicationRequestService.approve(requestId, SecurityUtils.getCurrentUserId(), request)));
    }

    /**
     * 掲載申請を却下する。
     */
    @PatchMapping("/blog/publication-requests/{requestId}/reject")
    @Operation(summary = "掲載申請の却下", operationId = "rejectBlogPublicationRequest")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "却下成功")
    @AuthorizedInService // BlogPublicationReviewAccessGuard が掲載先のスコープ管理者を検証する（承認と同じ判定表）
    public ResponseEntity<ApiResponse<PublicationRequestResponse>> reject(
            @PathVariable String requestId,
            @Valid @RequestBody PublicationRequestRejectRequest request) {
        return ResponseEntity.ok(ApiResponse.of(
                publicationRequestService.reject(requestId, SecurityUtils.getCurrentUserId(), request)));
    }

    /**
     * 掲載を取り下げる（写しの論理削除）。
     */
    @DeleteMapping("/blog/publications/{postId}")
    @Operation(summary = "掲載の取り下げ", operationId = "withdrawBlogPublication")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "取り下げ成功")
    @AuthorizedInService // BlogPublicationRequestService#withdraw が書込の門（掲載先のスコープ管理者または写しの作者）を検証する（書けない者は閲覧可なら 403 COMMON_002、不可なら不存在と同一の 404 CMS_001）
    public ResponseEntity<Void> withdraw(@PathVariable Long postId) {
        publicationRequestService.withdraw(postId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }
}
