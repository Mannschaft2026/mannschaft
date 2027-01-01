package com.mannschaft.app.activity.controller;

import com.mannschaft.app.activity.dto.ActivityAttachmentDownloadUrlResponse;
import com.mannschaft.app.activity.dto.ActivityAttachmentResponse;
import com.mannschaft.app.activity.service.ActivityAttachmentService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 活動記録の添付の閲覧（CMP-261201-2347 陣 A4-5 T7。F06.4 §添付ファイル）。
 *
 * <p>汎用のファイル共有 API（{@code /api/v1/files/*}）は先行リリースの範囲外で閉鎖中のため、範囲内の活動記録の口から
 * 添付だけを見せる。認可は {@link ActivityAttachmentService}（活動記録の正準認可 AND 記録の添付に含まれる AND
 * スコープ一致 AND ファイル共有の ACL）。</p>
 *
 * <p><b>認可方式（{@link AuthorizedInService} メソッド付与）</b>: 両メソッドとも先頭で
 * {@code ActivityDetailService#requireReadableAttachments}（{@code requireActualForAutomatic} と同一の正準認可。
 * 所属・DRAFT・可視レベル・自動生成記録の source ACL）を通し、続けて {@code SharedFileScopedAccess} が
 * スコープ一致とファイル共有の ACL（{@code SharedFolderAccessGuard}）を当てる。委譲が深く機械走査の深さ上限に
 * 届かないため、印で明示する。試験: {@code ActivityAttachmentContractIT}。</p>
 */
@RestController
@RequestMapping("/api/v1/activities/{activityId}/attachments")
@Tag(name = "活動記録の添付", description = "F06.4 活動記録の添付の閲覧（一括メタ・DL URL）")
@RequiredArgsConstructor
public class ActivityAttachmentController {

    private final ActivityAttachmentService attachments;

    /** 添付のメタを保存順で一括で返す。見られない添付は {@code available=false}（名前なし）。 */
    @AuthorizedInService
    @GetMapping
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "活動記録の詳細に付く添付の閲覧。活動記録の中核機能で、機能フラグに依存させない（認可は活動記録の閲覧権限とファイル共有の ACL の両方）")
    @Operation(summary = "活動記録の添付一覧（一括メタ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<ActivityAttachmentResponse>>> listActivityAttachments(
            @PathVariable Long activityId) {
        return ResponseEntity.ok(ApiResponse.of(attachments.list(activityId, SecurityUtils.getCurrentUserId())));
    }

    /**
     * 添付の DL 用署名 URL を返す。記録の添付に無い fileId は 404。
     *
     * <p>応答の短期署名 URL は第三者がそのまま使える資格情報なので、サポート閲覧の代理中は拒否する
     * （F10.9 戦役 Z-B。書出しは全禁止。ファイル共有の DL URL・共有リンクと同じ扱い）。</p>
     */
    @SupportAccessDenied
    @AuthorizedInService
    @GetMapping("/{fileId}/download-url")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "活動記録の詳細に付く添付の閲覧。活動記録の中核機能で、機能フラグに依存させない（認可は活動記録の閲覧権限とファイル共有の ACL の両方）")
    @Operation(summary = "活動記録の添付の DL URL")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ActivityAttachmentDownloadUrlResponse>> getActivityAttachmentDownloadUrl(
            @PathVariable Long activityId, @PathVariable Long fileId) {
        return ResponseEntity.ok(ApiResponse.of(
                attachments.downloadUrl(activityId, fileId, SecurityUtils.getCurrentUserId())));
    }
}
