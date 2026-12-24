package com.mannschaft.app.social.controller;

import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.social.dto.FollowListResponse;
import com.mannschaft.app.social.service.UserFollowListReader;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.dto.FollowRequest;
import com.mannschaft.app.social.dto.FollowResponse;
import com.mannschaft.app.social.service.FollowService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.SelfScopedEndpoint;

/**
 * フォローコントローラー。フォロー・アンフォロー・一覧取得APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/social/follows")
@Tag(name = "フォロー管理", description = "F04.4 フォロー・フォロワー管理")
@RequiredArgsConstructor
public class FollowController {

    private final FollowService followService;
    private final UserFollowListReader userFollowListReader;
    private final ExtendedScopeGate extendedScopeGate;
    /** 運営アカウントの所属禁止の判定を取引の外で済ませる（social の取引を role へ越境させない。D-3T）。 */
    private final PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;


    /**
     * フォローする。
     */
    @PostMapping
    @Operation(summary = "フォロー")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "フォロー成功")
    @SelfScopedEndpoint("FollowService#follow が作成する FollowEntity の followerId は常に "
            + "SecurityUtils.getCurrentUserId() のみを使う（リクエストの followedId は他人のデータへの"
            + "到達点ではなくフォロー対象の指定にすぎない）")
    public ResponseEntity<ApiResponse<FollowResponse>> follow(
            @Valid @RequestBody FollowRequest request) {
        // 先行リリース閉鎖（FEATURE_GATE）を先に効かせる。閉じた機能は呼び手が誰でも一律に閉鎖応答を返し（@RequireFeature と同じ順序）、
        // 開いている対象（個人フォロー等）だけを運営アカウント所属禁止の判定へ進める。
        assertTeamOrOrgFollowOpen(request.getFollowedType());
        Long userId = SecurityUtils.getCurrentUserId();
        FollowResponse response = PlatformAccountAffiliationPolicy.callJudged(
                platformAccountAffiliationPolicy.judge(List.of(userId)),
                () -> followService.follow(request.getFollowedType(), request.getFollowedId(), userId));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * アンフォローする。
     */
    @DeleteMapping
    @Operation(summary = "アンフォロー")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "アンフォロー成功")
    @SelfScopedEndpoint("FollowService#unfollow の検索条件が (FollowerType.USER, "
            + "SecurityUtils.getCurrentUserId()) を follower 側キーとして固定するため、"
            + "他人のフォロー行には到達しない（FollowService.java:81-84）")
    public ResponseEntity<Void> unfollow(
            @RequestParam String followedType,
            @RequestParam Long followedId) {
        assertTeamOrOrgFollowOpen(followedType);
        followService.unfollow(followedType, followedId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * フォロー一覧を取得する。
     */
    @GetMapping("/following")
    @Operation(summary = "フォロー一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @SelfScopedEndpoint("UserFollowListReader#getFollowing の検索条件が (FollowerType.USER, "
            + "SecurityUtils.getCurrentUserId()) のみに束縛される。FollowPageQueryService はこの認証IDで followerId を固定する")
    public ResponseEntity<CursorPagedResponse<FollowListResponse>> getFollowing(
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String cursor) {
        return ResponseEntity.ok(userFollowListReader.getFollowing(SecurityUtils.getCurrentUserId(), size, cursor));
    }

    /**
     * フォロワー一覧を取得する。
     */
    @GetMapping("/followers")
    @Operation(summary = "フォロワー一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @SelfScopedEndpoint("UserFollowListReader#getFollowers の検索条件が (FollowedType.USER, "
            + "SecurityUtils.getCurrentUserId()) のみに束縛される。FollowPageQueryService はこの認証IDで followedId を固定する")
    public ResponseEntity<CursorPagedResponse<FollowListResponse>> getFollowers(
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String cursor) {
        return ResponseEntity.ok(userFollowListReader.getFollowers(SecurityUtils.getCurrentUserId(), size, cursor));
    }

    /**
     * フォロー状態を確認する。
     */
    @GetMapping("/check")
    @Operation(summary = "フォロー状態確認")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "確認成功")
    @SelfScopedEndpoint("FollowService#isFollowing の検索条件が (FollowerType.USER, "
            + "SecurityUtils.getCurrentUserId()) を follower 側キーとして固定するため、判定結果は "
            + "認証ユーザー自身とfollowedIdの関係のみを表す真偽値であり、他人の保護されたデータは含まない")
    public ResponseEntity<ApiResponse<Boolean>> isFollowing(
            @RequestParam String followedType,
            @RequestParam Long followedId) {
        assertTeamOrOrgFollowOpen(followedType);
        boolean following = followService.isFollowing(followedType, followedId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(following));
    }

    /**
     * 個人→チーム・組織のフォロー関係は先行リリースの範囲外（陣 A3-4。マスター裁可 2026-12-06 論点2・殿の追加裁可）。
     *
     * <p>種別による判定はここ一箇所に集約する。閉鎖中は対象種別が TEAM・ORGANIZATION の
     * フォロー・解除・状態確認を {@code FEATURE_GATE_001}（403）で拒否する。一覧（following / followers）と
     * フォロー数からの TEAM・ORGANIZATION の除外は {@code FollowPageQueryService} が DB 側で種別を絞って行う（取得後に除くと
     * 1 ページの件数が size に満たなくなるため）。
     * 個人→ユーザーのフォロー（ソーシャルプロフィール）は範囲内なので閉じない。チーム間フレンドの相互フォローは
     * {@code TeamFriendsController} 経由で別経路のため巻き込まない。</p>
     */
    private boolean isClosedType(String type) {
        boolean teamOrOrg = FollowerType.TEAM.name().equals(type)
                || FollowerType.ORGANIZATION.name().equals(type);
        return teamOrOrg && extendedScopeGate.isClosed();
    }

    private void assertTeamOrOrgFollowOpen(String type) {
        if (isClosedType(type)) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
    }
}
