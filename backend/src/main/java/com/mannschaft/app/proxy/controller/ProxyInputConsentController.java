package com.mannschaft.app.proxy.controller;

import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.proxy.dto.CreateProxyInputConsentRequest;
import com.mannschaft.app.proxy.dto.ProxyInputConsentResponse;
import com.mannschaft.app.proxy.dto.ProxyInputRecordResponse;
import com.mannschaft.app.proxy.dto.RevokeProxyInputConsentRequest;
import com.mannschaft.app.proxy.dto.ScanUploadUrlResponse;
import com.mannschaft.app.proxy.entity.ProxyInputConsentEntity;
import com.mannschaft.app.proxy.service.ProxyInputConsentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 代理入力同意書管理コントローラー（F14.1 Phase 12-α）。
 * スマートフォン・PCを持たない住民への代理入力に関する同意書のCRUD・承認・撤回・S3 URL発行を提供する。
 */
@Tag(name = "代理入力", description = "F14.1 非デジタル住民対応・代理入力 同意書管理")
// 先行リリース 陣 A3-6: マスター裁可 2026-12-06（論点5）で範囲内へ編入したため閉鎖キーを外した。
// A1 より前と同じくクラス単位の機能別キーは持たず、各メソッドを常時到達（CORE）として宣言する。
@RestController
@RequiredArgsConstructor
public class ProxyInputConsentController {

    private final ProxyInputConsentService consentService;

    /**
     * 同意書を登録する。
     * 権限: DEPUTY_ADMIN以上（AccessControlServiceでチェック）。
     * 登録後は別ADMINによる承認が必要（PENDING_APPROVALで返す）。
     */
    @Operation(summary = "代理入力同意書登録")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の代理操作（代理入力の同意・記録）。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @PostMapping("/api/v1/organizations/{orgId}/proxy-input-consents")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ProxyInputConsentResponse> createConsent(
            @PathVariable Long orgId,
            @Valid @RequestBody CreateProxyInputConsentRequest request) {
        Long requestUserId = SecurityUtils.getCurrentUserId();
        ProxyInputConsentEntity consent = consentService.createConsent(requestUserId, orgId, request.toCommand());
        return ApiResponse.of(ProxyInputConsentResponse.from(consent));
    }

    /**
     * 組合単位の同意書一覧を取得する。
     * 権限: ADMIN以上（AccessControlServiceでチェック）。
     */
    @Operation(summary = "代理入力同意書一覧（組合単位）")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の代理操作（代理入力の同意・記録）。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @GetMapping("/api/v1/organizations/{orgId}/proxy-input-consents")
    public PagedResponse<ProxyInputConsentResponse> getConsentsByOrganization(
            @PathVariable Long orgId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Long requestUserId = SecurityUtils.getCurrentUserId();
        Page<ProxyInputConsentResponse> result = consentService.getConsentsByOrganization(
                requestUserId, orgId, toPageable(page, size));
        return toPagedResponse(result);
    }

    /**
     * 自分が代理者として保有する有効同意書一覧を取得する（ProxyInputDeskView起動時）。
     * 権限: DEPUTY_ADMIN以上（自分自身のデータのみ）。
     */
    @Operation(summary = "自分の有効代理入力同意書一覧")
    @SelfScopedEndpoint("ProxyInputConsentService#getActiveConsentsForProxy は"
        + "findActiveByProxyUserId(SecurityUtils.getCurrentUserId()) のみを参照する")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の代理操作（代理入力の同意・記録）。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @GetMapping("/api/v1/proxy-input-consents/active")
    public ApiResponse<List<ProxyInputConsentResponse>> getActiveConsents() {
        Long requestUserId = SecurityUtils.getCurrentUserId();
        List<ProxyInputConsentResponse> responses = consentService.getActiveConsentsForProxy(requestUserId)
                .stream()
                .map(ProxyInputConsentResponse::from)
                .toList();
        return ApiResponse.of(responses);
    }

    /**
     * 同意書を承認する。
     * 権限: PROXY_CONSENT_APPROVE 保有かつ proxy_user_id != 自分（自己承認禁止）。
     */
    @Operation(summary = "代理入力同意書承認")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の代理操作（代理入力の同意・記録）。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @PatchMapping("/api/v1/proxy-input-consents/{id}/approve")
    public ApiResponse<ProxyInputConsentResponse> approveConsent(@PathVariable Long id) {
        Long requestUserId = SecurityUtils.getCurrentUserId();
        ProxyInputConsentEntity consent = consentService.approveConsent(requestUserId, id);
        return ApiResponse.of(ProxyInputConsentResponse.from(consent));
    }

    /**
     * 同意書を撤回する。
     * 権限: 本人（subjectUserId）またはADMIN。
     */
    @Operation(summary = "代理入力同意書撤回")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の代理操作（代理入力の同意・記録）。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @PatchMapping("/api/v1/proxy-input-consents/{id}/revoke")
    public ApiResponse<Void> revokeConsent(
            @PathVariable Long id,
            @Valid @RequestBody RevokeProxyInputConsentRequest request) {
        Long requestUserId = SecurityUtils.getCurrentUserId();
        consentService.revokeConsent(requestUserId, id, request.toCommand());
        return ApiResponse.of(null);
    }

    /**
     * 実際の代理入力履歴をページ取得する（監査用）。
     * organizationId指定時は組合管理者またはSYSTEM_ADMINに限定し、同意書の組合IDで境界を強制する。
     * organizationId省略時は本人の履歴を返し、他人のsubjectUserId指定はSYSTEM_ADMINに限定する。
     */
    @Operation(summary = "代理入力履歴一覧（監査用）")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の代理操作（代理入力の同意・記録）。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @GetMapping("/api/v1/proxy-input-records")
    public PagedResponse<ProxyInputRecordResponse> getProxyInputRecords(
            @RequestParam(required = false) Long organizationId,
            @RequestParam(required = false) Long subjectUserId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Long requestUserId = SecurityUtils.getCurrentUserId();
        Pageable pageable = toPageable(page, size);
        Page<ProxyInputRecordResponse> result = organizationId != null
                ? consentService.getRecordsByOrganization(
                        requestUserId, organizationId, subjectUserId, pageable)
                : consentService.getRecordsBySubject(
                        requestUserId,
                        subjectUserId != null ? subjectUserId : requestUserId,
                        pageable);
        return toPagedResponse(result);
    }

    /**
     * スキャン文書アップロード用 presigned PUT URL を発行する（TTL 5分）。
     * クライアントはこのURLを使ってブラウザから直接S3にアップロードし、
     * 返却された s3Key を同意書登録API（POST /proxy-input-consents）に提出する。
     * 権限: ADMIN以上。
     */
    @Operation(summary = "スキャン文書アップロードURL発行")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の代理操作（代理入力の同意・記録）。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @PostMapping("/api/v1/organizations/{orgId}/proxy-input-consents/scan-upload-url")
    public ApiResponse<ScanUploadUrlResponse> generateScanUploadUrl(@PathVariable Long orgId) {
        Long requestUserId = SecurityUtils.getCurrentUserId();
        return ApiResponse.of(ScanUploadUrlResponse.from(
                consentService.generateScanUploadUrl(requestUserId, orgId)));
    }

    /**
     * スキャン文書ダウンロード用 presigned GET URL を発行する（TTL 5分）。
     * 権限: ADMIN以上 or 本人（subjectUserId）。
     */
    @Operation(summary = "スキャン文書ダウンロードURL発行")
    @SupportAccessDenied
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "Guardianship の代理操作（代理入力の同意・記録）。先行リリース陣 A3-6 で範囲内へ編入（マスター裁可 2026-12-06）")
    @GetMapping("/api/v1/proxy-input-consents/{id}/scan-download-url")
    public ApiResponse<String> generateScanDownloadUrl(@PathVariable Long id) {
        Long requestUserId = SecurityUtils.getCurrentUserId();
        return ApiResponse.of(consentService.generateScanDownloadUrl(requestUserId, id));
    }

    private static Pageable toPageable(int page, int size) {
        int normalizedPage = Math.max(page, 0);
        int normalizedSize = Math.min(Math.max(size, 1), 100);
        return PageRequest.of(normalizedPage, normalizedSize);
    }

    private static <T> PagedResponse<T> toPagedResponse(Page<T> result) {
        return PagedResponse.of(
                result.getContent(),
                new PagedResponse.PageMeta(
                        result.getTotalElements(),
                        result.getNumber(),
                        result.getSize(),
                        result.getTotalPages()));
    }
}
