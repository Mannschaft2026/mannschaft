package com.mannschaft.app.webhook.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import com.mannschaft.app.webhook.service.WebhookDeliveryService;
import com.mannschaft.app.webhook.service.WebhookDeliveryService.DeliveryLogResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Webhook配信ログ管理コントローラー。
 * Outgoing Webhook の配信ログ照会・リトライAPIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@SupportAccessDenied
@RestController
@RequestMapping("/api/webhooks")
@RequiredArgsConstructor
@Validated
public class WebhookDeliveryController {

    private final WebhookDeliveryService webhookDeliveryService;

    /**
     * エンドポイントに紐づく配信ログ一覧をページネーション付きで取得する。
     * 認可: スコープの ADMIN 本人のみ（DEPUTY_ADMIN・SYSTEM_ADMIN は不可）
     *
     * @param endpointId 対象エンドポイントID
     * @param page       ページ番号（0始まり、省略時0）
     * @param size       1ページあたりの件数（省略時20。100を超える指定は100に丸める）
     */
    @GetMapping("/endpoints/{endpointId}/deliveries")
    public PagedResponse<DeliveryLogResponse> listDeliveryLogs(
            @PathVariable Long endpointId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        Long userId = SecurityUtils.getCurrentUserId();
        return webhookDeliveryService.listDeliveryLogs(userId, endpointId, page, size);
    }

    /**
     * 失敗した配信の再送を受け付ける（同じ配信ログを送信待ちに戻す）。失敗以外の配信・無効な宛先は409。
     * 認可: スコープの ADMIN 本人のみ（DEPUTY_ADMIN・SYSTEM_ADMIN は不可）
     *
     * @param id 再送対象の配信ログID
     */
    @PostMapping("/deliveries/{id}/retry")
    public ApiResponse<Void> retryDelivery(
            @PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        webhookDeliveryService.retryDelivery(userId, id);
        return ApiResponse.of(null);
    }
}
