package com.mannschaft.app.matching.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import com.mannschaft.app.matching.dto.CreateReviewRequest;
import com.mannschaft.app.matching.dto.ReviewCreateResponse;
import com.mannschaft.app.matching.dto.TeamReviewSummaryResponse;
import com.mannschaft.app.matching.service.MatchProposalViewAccessGuard;
import com.mannschaft.app.matching.service.MatchReviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;

/**
 * レビューコントローラー。レビューの投稿・取得APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@Tag(name = "マッチングレビュー", description = "F08.1 マッチングレビュー投稿・取得")
@RequiredArgsConstructor
public class MatchReviewController {

    private final MatchReviewService reviewService;
    /** 応募の閲覧可否の門（閲覧できない者には不在と同一応答。CMP-260821-1027）。 */
    private final MatchProposalViewAccessGuard proposalViewGuard;
    /** チームのレビュー一覧に親チーム上限を課す共通の門（CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;


    /**
     * レビュー投稿。
     */
    @PostMapping("/api/v1/matching/reviews")
    @Operation(summary = "レビュー投稿")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<ReviewCreateResponse>> createReview(
            @Valid @RequestBody CreateReviewRequest request) {
        // 認可根治: 認証プリンシパルは userID。レビュアーチームの特定と管理者/副管理者判定は
        // proposal 経由で Service 内で行う（userID を teamId として扱う誤りを撤廃）。
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 応募を閲覧できない者には、応募の実在・状態・親募集の有無を明かさない（不在と同一の MATCHING_002）。
        proposalViewGuard.requireVisible(request.getProposalId(), currentUserId);
        ReviewCreateResponse response = reviewService.createReview(currentUserId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * チームのレビュー一覧。
     *
     * <p>チームの対戦評価（星評価・件数）はマッチング相手選定のため全認証ユーザーに公開される
     * 設計であり、個人の非公開情報は含まない。{@code /api/v1/teams/*}{@code /matching/reviews} は
     * permitAll 未登録のため SecurityConfig の {@code anyRequest().authenticated()}
     * で認証必須が強制される。</p>
     */
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/api/v1/teams/{teamId}/matching/reviews")
    @Operation(summary = "チームのレビュー一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<TeamReviewSummaryResponse>> getTeamReviews(
            @PathVariable Long teamId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        // 公開側のチームのレビューは従来どおり全認証ユーザーに見せる。非公開チーム（MEMBERS_AND_ABOVE）では正式メンバー未満
        // （在籍サポーター・部外者・他チーム・他組織）に見せない。
        // Z-C1: main #5590 の SYSTEM_ADMIN の上限免除は撤去（SYSTEM_ADMIN はチーム・組織に入らない運用管理専用。非所属なら部外者と同一）。
        Long viewerId = SecurityUtils.getCurrentUserIdOrNull();
        if (scopeContentAccessGate.isBeyondTeamContentCap(viewerId, teamId, "TEAM")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        TeamReviewSummaryResponse response = reviewService.getTeamReviews(teamId, PageRequest.of(page, Math.min(size, 50)));
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
