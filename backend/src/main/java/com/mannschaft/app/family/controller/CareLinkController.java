package com.mannschaft.app.family.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.PrivateSelfAccessGuard;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.family.CareCategory;
import com.mannschaft.app.family.CareLinkStatus;
import com.mannschaft.app.family.dto.CareLinkNotifySettingsRequest;
import com.mannschaft.app.family.dto.CareLinkResponse;
import com.mannschaft.app.family.dto.InviteRecipientRequest;
import com.mannschaft.app.family.dto.InviteWatcherRequest;
import com.mannschaft.app.family.service.CareLinkService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * ケアリンクコントローラー（認証済みユーザー操作）。
 * 自分に紐付くケアリンクの管理 API を提供する。F03.12。
 *
 * <p><b>認可</b>:</p>
 * <ul>
 *   <li><b>一覧・招待の発行</b> — 自分側の当事者 ID は常に
 *       {@code SecurityUtils.getCurrentUserId()} で確定した認証主体であり、リクエストから
 *       他ユーザーを当事者に据えることはできない（自己スコープ）。招待は
 *       {@code status=PENDING} で作成されるだけで、相手側の承認がない限り成立しない
 *       （成立させられるのは招待を受けた側のみ）。</li>
 *   <li><b>リンク ID を受け取る通知設定変更・解除</b> — {@code CareLinkService} が
 *       <b>entity 由来の当事者 ID</b>と認証主体を照合する。不存在の linkId は
 *       {@code FAMILY_025}（404）で存在を秘匿し、当事者以外は {@code FAMILY_030}（403）。</li>
 * </ul>
 *
 * <p>契約は {@code CareLinkInvitationScopeContractIT} で固定する。</p>
 */
// 先行リリース 陣 A3-6: マスター裁可 2026-12-06（論点5）で範囲内へ編入したため閉鎖キーを外した。
// A1 より前と同じくクラス単位の機能別キーは持たず、各メソッドを常時到達（CORE）として宣言する。
@RestController
@RequestMapping("/api/v1/me/care-links")
@Tag(name = "ケアリンク", description = "F03.12 ケア対象者イベント参加見守り通知システム")
@RequiredArgsConstructor
public class CareLinkController {

    private final CareLinkService careLinkService;
    private final NameResolverService nameResolverService;
    private final PrivateSelfAccessGuard privateSelfAccessGuard;

    /**
     * 自分がケア対象者として登録されているアクティブな見守り者一覧を取得する。
     */
    @SelfScopedEndpoint("当事者の自分側 ID は SecurityUtils.getCurrentUserId() で確定した認証主体固定"
            + "（CareLinkService#getActiveLinksForCareRecipient）")
    @GetMapping("/watchers")
    @Operation(summary = "見守り者一覧取得（ケア対象者視点）")
    @RequireFeature("FEATURE_FAMILY_CARE_ENABLED")
    public ResponseEntity<ApiResponse<List<CareLinkResponse>>> getActiveWatchers() {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(
                careLinkService.getActiveLinksForCareRecipient(currentUserId)));
    }

    /**
     * 自分が見守る対象者一覧（ウォッチ中）を取得する。
     */
    @SelfScopedEndpoint("当事者の自分側 ID は SecurityUtils.getCurrentUserId() で確定した認証主体固定"
            + "（CareLinkService#getActiveLinksForWatcher）")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の子アカウント切替・代理操作が依存する CareLink。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @GetMapping("/recipients")
    @Operation(summary = "ケア対象者一覧取得（見守り者視点）")
    public ResponseEntity<ApiResponse<List<CareLinkResponse>>> getActiveRecipients(HttpServletRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        List<CareLinkResponse> links = careLinkService.getActiveLinksForWatcher(currentUserId);
        // 変身時は従来のリンク情報を維持し、新たな児童名を照会しない。
        if (!privateSelfAccessGuard.isAdminImpersonation(request)) {
            links = withActiveMinorDisplayNames(currentUserId, links);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(links));
    }

    /** 正規の本人が現在見守る児童だけ、実名ではなくニックネームを一括で取得する。 */
    private List<CareLinkResponse> withActiveMinorDisplayNames(Long watcherId, List<CareLinkResponse> links) {
        List<Long> minorIds = links.stream()
                .filter(link -> isActiveMinorLinkFor(link, watcherId))
                .map(CareLinkResponse::getCareRecipientUserId)
                .distinct()
                .toList();
        if (minorIds.isEmpty()) {
            return links;
        }
        Map<Long, String> names = nameResolverService.resolveUserDisplayNames(minorIds);
        return links.stream().map(link -> {
            String name = isActiveMinorLinkFor(link, watcherId) ? names.get(link.getCareRecipientUserId()) : null;
            return name == null || name.isBlank() ? link : link.toBuilder().careRecipientDisplayName(name).build();
        }).toList();
    }

    private boolean isActiveMinorLinkFor(CareLinkResponse link, Long watcherId) {
        return watcherId.equals(link.getWatcherUserId()) && link.getCareRecipientUserId() != null
                && link.getStatus() == CareLinkStatus.ACTIVE && link.getCareCategory() == CareCategory.MINOR;
    }

    /**
     * 保留中の招待一覧を取得する。
     */
    @SelfScopedEndpoint("当事者の自分側 ID は SecurityUtils.getCurrentUserId() で確定した認証主体固定"
            + "（CareLinkService#getPendingInvitationsForUser）")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の子アカウント切替・代理操作が依存する CareLink。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @GetMapping("/invitations")
    @Operation(summary = "保留中招待一覧取得")
    public ResponseEntity<ApiResponse<List<CareLinkResponse>>> getPendingInvitations() {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(
                careLinkService.getPendingInvitationsForUser(currentUserId)));
    }

    /**
     * ケア対象者が見守り者を招待する。
     */
    @SelfScopedEndpoint("自分側の当事者 ID は SecurityUtils.getCurrentUserId() で確定した認証主体固定であり、"
            + "PENDING で作成されるだけで相手の承認がない限り成立しない（CareLinkService#inviteWatcher）")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の子アカウント切替・代理操作が依存する CareLink。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @PostMapping("/invite-watcher")
    @Operation(summary = "見守り者招待（ケア対象者から）")
    public ResponseEntity<ApiResponse<CareLinkResponse>> inviteWatcher(
            @Valid @RequestBody InviteWatcherRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(
                careLinkService.inviteWatcher(currentUserId, request)));
    }

    /**
     * 見守り者がケア対象者を招待する。
     */
    @SelfScopedEndpoint("自分側の当事者 ID は SecurityUtils.getCurrentUserId() で確定した認証主体固定であり、"
            + "PENDING で作成されるだけで相手の承認がない限り成立しない"
            + "（CareLinkService#inviteCareRecipient）")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の子アカウント切替・代理操作が依存する CareLink。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @PostMapping("/invite-recipient")
    @Operation(summary = "ケア対象者招待（見守り者から）")
    public ResponseEntity<ApiResponse<CareLinkResponse>> inviteRecipient(
            @Valid @RequestBody InviteRecipientRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(
                careLinkService.inviteCareRecipient(currentUserId, request)));
    }

    /**
     * ケアリンクの通知設定を更新する。
     *
     * <p><b>認可根拠（{@link AuthorizedInService}）</b>: {@code CareLinkService#updateNotifySettings}
     * が linkId で取得した entity の当事者 ID（ケア対象者・見守り者）と認証主体を照合する
     * （{@code CareLinkService#requireParty}）。当事者以外は {@code FAMILY_030}（403）、
     * 不存在の linkId は {@code FAMILY_025}（404）。</p>
     */
    @AuthorizedInService
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の子アカウント切替・代理操作が依存する CareLink。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @PatchMapping("/{linkId}")
    @Operation(summary = "ケアリンク通知設定更新")
    public ResponseEntity<ApiResponse<CareLinkResponse>> updateNotifySettings(
            @PathVariable Long linkId,
            @RequestBody CareLinkNotifySettingsRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(
                careLinkService.updateNotifySettings(linkId, currentUserId, request)));
    }

    /**
     * ケアリンクを解除する。
     *
     * <p><b>認可根拠（{@link AuthorizedInService}）</b>: {@code CareLinkService#revokeLink}
     * が linkId で取得した entity の当事者 ID と認証主体を照合する
     * （{@code CareLinkService#requireParty}）。当事者以外は {@code FAMILY_030}（403）、
     * 不存在の linkId は {@code FAMILY_025}（404）。解除は当事者のどちらからでも行える。</p>
     */
    @AuthorizedInService
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の子アカウント切替・代理操作が依存する CareLink。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @DeleteMapping("/{linkId}")
    @Operation(summary = "ケアリンク解除")
    public ResponseEntity<Void> revokeLink(@PathVariable Long linkId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        careLinkService.revokeLink(linkId, currentUserId);
        return ResponseEntity.noContent().build();
    }
}
