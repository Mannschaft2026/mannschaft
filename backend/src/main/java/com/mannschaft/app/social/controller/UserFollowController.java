package com.mannschaft.app.social.controller;

import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.social.dto.FollowListResponse;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.social.FollowListVisibility;
import com.mannschaft.app.social.dto.FollowListVisibilityResponse;
import com.mannschaft.app.social.dto.FollowResponse;
import com.mannschaft.app.social.dto.UpdateFollowListVisibilityRequest;
import com.mannschaft.app.social.service.FollowService;
import com.mannschaft.app.social.service.UserFollowListReader;
import com.mannschaft.app.social.service.UserFollowStateReader;
import com.mannschaft.app.social.dto.FollowStateResponse;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * ユーザーフォロー可視化コントローラー。
 * F04.4 / F01.7 Phase 2: 他ユーザーのフォロー中・フォロワー一覧取得および公開設定変更APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/users")
@Tag(name = "ユーザーフォロー可視化", description = "F04.4 / F01.7 Phase 2 フォロー関係の可視化")
@RequiredArgsConstructor
public class UserFollowController {

    private final FollowService followService;
    private final UserFollowListReader userFollowListReader;
    private final UserFollowStateReader userFollowStateReader;
    /** 運営アカウントの判定を取引の外で済ませる（social の読み取りを role へ越境させない。D-3T）。 */
    private final PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;

    /**
     * 相手ユーザーに対するフォロー状態（フォロー／解除ボタンの表示判定）を取得する（CMP-261008-1704 §2.4-1）。
     *
     * <p>相手が存在しない・有効でない・どちら向きかのブロック関係がある場合は、どれも同一の
     * 200 {@code {following:false, canFollow:false, reason:"UNAVAILABLE"}} を返す（存在・状態・ブロックの向きを推測させない）。</p>
     */
    @GetMapping("/{userId}/follow-state")
    @Operation(summary = "ユーザーへのフォロー状態取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @SelfScopedEndpoint("UserFollowStateReader#getFollowState は SecurityUtils.getCurrentUserId() 自身と相手の関係"
            + "（自分のフォローの有無・ブロック関係の有無・相手の有効性）だけを返す。相手が無効・ブロック関係ありは"
            + "理由を区別しない同一の UNAVAILABLE に畳み、他人の保護されたデータを含まない")
    public ResponseEntity<ApiResponse<FollowStateResponse>> getFollowState(@PathVariable Long userId) {
        Long viewerId = SecurityUtils.getCurrentUserId();
        boolean platformAccount = platformAccountAffiliationPolicy.isPlatformAccount(viewerId);
        return ResponseEntity.ok(ApiResponse.of(
                userFollowStateReader.getFollowState(viewerId, userId, platformAccount)));
    }

    /**
     * 他ユーザーのフォロー中一覧を取得する。
     * 対象ユーザーの公開設定に応じてアクセス制御を行う。
     */
    @GetMapping("/{userId}/following")
    @Operation(summary = "他ユーザーのフォロー中一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "閲覧権限なし（非公開設定）")
    @AuthorizedInService // UserFollowListReader#getUserFollowing が checkFollowListAccess で対象ユーザーの FollowListVisibility を判定する
    public ResponseEntity<CursorPagedResponse<FollowListResponse>> getUserFollowing(
            @PathVariable Long userId,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String cursor) {
        return ResponseEntity.ok(userFollowListReader.getUserFollowing(
                userId, SecurityUtils.getCurrentUserId(), size, cursor));
    }

    /**
     * 他ユーザーのフォロワー一覧を取得する。
     * 対象ユーザーの公開設定に応じてアクセス制御を行う。
     */
    @GetMapping("/{userId}/followers")
    @Operation(summary = "他ユーザーのフォロワー一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "閲覧権限なし（非公開設定）")
    @AuthorizedInService // UserFollowListReader#getUserFollowers が checkFollowListAccess で対象ユーザーの FollowListVisibility を判定する
    public ResponseEntity<CursorPagedResponse<FollowListResponse>> getUserFollowers(
            @PathVariable Long userId,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String cursor) {
        return ResponseEntity.ok(userFollowListReader.getUserFollowers(
                userId, SecurityUtils.getCurrentUserId(), size, cursor));
    }

    /**
     * 自分がフォローしているチーム一覧を取得する。
     */
    @GetMapping("/me/followed-teams")
    @Operation(summary = "自分がフォローしているチーム一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @SelfScopedEndpoint("FollowService#getFollowedTeams の検索条件が (FollowerType.USER, "
            + "SecurityUtils.getCurrentUserId(), FollowerType.TEAM) のみに束縛される")
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: 個人→チームのフォローは範囲外
    public ResponseEntity<ApiResponse<List<FollowResponse>>> getFollowedTeams(
            @RequestParam(defaultValue = "20") int size) {
        Long userId = SecurityUtils.getCurrentUserId();
        List<FollowResponse> teams = followService.getFollowedTeams(userId, size);
        return ResponseEntity.ok(ApiResponse.of(teams));
    }

    /**
     * フォロー一覧の公開設定を取得する。
     */
    @GetMapping("/me/follow-list-visibility")
    @Operation(summary = "フォロー一覧公開設定取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @SelfScopedEndpoint("FollowService#getFollowListVisibility の検索条件が "
            + "userRepository.findById(SecurityUtils.getCurrentUserId()) のみに束縛される")
    public ResponseEntity<ApiResponse<FollowListVisibilityResponse>> getFollowListVisibility() {
        Long userId = SecurityUtils.getCurrentUserId();
        FollowListVisibility visibility = followService.getFollowListVisibility(userId);
        return ResponseEntity.ok(ApiResponse.of(new FollowListVisibilityResponse(visibility.name())));
    }

    /**
     * フォロー一覧の公開設定を更新する。
     */
    @PutMapping("/me/follow-list-visibility")
    @Operation(summary = "フォロー一覧公開設定更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "更新成功")
    @SelfScopedEndpoint("FollowService#updateFollowListVisibility の検索・更新条件が "
            + "userRepository.findById(SecurityUtils.getCurrentUserId()) のみに束縛される")
    public ResponseEntity<Void> updateFollowListVisibility(
            @Valid @RequestBody UpdateFollowListVisibilityRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        FollowListVisibility visibility = EnumInputParser.parse(FollowListVisibility.class, request.getVisibility(), "visibility");
        followService.updateFollowListVisibility(userId, visibility);
        return ResponseEntity.noContent().build();
    }
}
