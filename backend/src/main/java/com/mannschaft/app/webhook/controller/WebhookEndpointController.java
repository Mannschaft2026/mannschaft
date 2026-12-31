package com.mannschaft.app.webhook.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import com.mannschaft.app.webhook.service.WebhookEndpointService;
import com.mannschaft.app.webhook.service.WebhookEndpointService.CreateWebhookEndpointRequest;
import com.mannschaft.app.webhook.service.WebhookEndpointService.UpdateWebhookEndpointRequest;
import com.mannschaft.app.webhook.service.WebhookEndpointService.WebhookEndpointCreatedResponse;
import com.mannschaft.app.webhook.service.WebhookEndpointService.WebhookEndpointResponse;
import com.mannschaft.app.webhook.service.WebhookTestSendService;
import com.mannschaft.app.webhook.service.WebhookTestSendService.WebhookTestSendResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Webhookエンドポイント管理コントローラー。
 * Outgoing Webhook のエンドポイント登録・照会・更新・削除・テスト送信APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@SupportAccessDenied
@RestController
@RequestMapping("/api/webhooks/endpoints")
@RequiredArgsConstructor
@Validated
public class WebhookEndpointController {

    private final WebhookEndpointService webhookEndpointService;
    private final WebhookTestSendService webhookTestSendService;

    /**
     * Webhookエンドポイントを作成する。
     * 認可: スコープの ADMIN 本人のみ（DEPUTY_ADMIN・SYSTEM_ADMIN は不可）
     * signingSecret は作成時のレスポンスにのみ含まれる（以降は取得不可）。
     */
    @PostMapping
    public ResponseEntity<ApiResponse<WebhookEndpointCreatedResponse>> createEndpoint(
            @Valid @RequestBody CreateWebhookEndpointRequest request) {
        // 認証済みユーザーIDを取得
        Long userId = SecurityUtils.getCurrentUserId();
        ApiResponse<WebhookEndpointCreatedResponse> response =
                webhookEndpointService.createEndpoint(userId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    /**
     * スコープに紐づくWebhookエンドポイント一覧を取得する。
     * 認可: スコープの ADMIN 本人のみ（DEPUTY_ADMIN・SYSTEM_ADMIN は不可）
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープID
     */
    @GetMapping
    @RequireFeature("FEATURE_WEBHOOK_SYNC_ENABLED")
    public ApiResponse<List<WebhookEndpointResponse>> listEndpoints(
            @RequestParam String scopeType,
            @RequestParam Long scopeId) {
        Long userId = SecurityUtils.getCurrentUserId();
        return webhookEndpointService.listEndpoints(userId, scopeType, scopeId);
    }

    /**
     * Webhookエンドポイントを取得する。
     * 認可: スコープの ADMIN 本人のみ（DEPUTY_ADMIN・SYSTEM_ADMIN は不可）
     *
     * @param id エンドポイントID
     */
    @GetMapping("/{id}")
    public ApiResponse<WebhookEndpointResponse> getEndpoint(
            @PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        return webhookEndpointService.getEndpoint(userId, id);
    }

    /**
     * Webhookエンドポイントを更新する。
     * 認可: スコープの ADMIN 本人のみ（DEPUTY_ADMIN・SYSTEM_ADMIN は不可）
     *
     * @param id      エンドポイントID
     * @param request 更新リクエスト（nullフィールドは変更なし）
     */
    @PutMapping("/{id}")
    public ApiResponse<WebhookEndpointResponse> updateEndpoint(
            @PathVariable Long id,
            @Valid @RequestBody UpdateWebhookEndpointRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        return webhookEndpointService.updateEndpoint(userId, id, request);
    }

    /**
     * Webhookエンドポイントを論理削除する。
     * 認可: スコープの ADMIN 本人のみ（DEPUTY_ADMIN・SYSTEM_ADMIN は不可）
     *
     * @param id エンドポイントID
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteEndpoint(
            @PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        webhookEndpointService.deleteEndpoint(userId, id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 宛先へテスト用の本文をその場で1回送り、結果を返す（届かなくても200）。記録も再送もしない。停止中の宛先にも送れる。
     * 宛先ごとに1分5回まで（超過は429）。
     * 認可: スコープの ADMIN 本人のみ（DEPUTY_ADMIN・SYSTEM_ADMIN は不可）
     *
     * @param id エンドポイントID
     */
    @PostMapping("/{id}/test")
    @RequireFeature("FEATURE_WEBHOOK_SYNC_ENABLED")
    public ApiResponse<WebhookTestSendResponse> sendTest(
            @PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        return ApiResponse.of(webhookTestSendService.send(userId, id));
    }
}
