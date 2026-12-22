package com.mannschaft.app.billing.campaign;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.auth.service.AuditLogService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** 運営が割引キャンペーンの下書きを管理する窓口。 */
@RestController
@RequiredArgsConstructor
@RequireFeature({"FEATURE_EXTENDED_SCOPE_ENABLED", "FEATURE_PROMOTION_ENABLED"})
@PreAuthorize("hasRole('SYSTEM_ADMIN')")
@RequestMapping("/api/v1/system-admin/discount-campaigns")
public class DiscountCampaignAdminController {
    private final DiscountCampaignAdminService service;
    private final ObjectMapper objectMapper;
    private final DiscountCampaignLifecycle lifecycle;
    private final DiscountCampaignUsageService usages;
    private final AuditLogService audit;

    @GetMapping
    @Operation(operationId = "listDiscountCampaignDrafts", summary = "割引キャンペーンの一覧")
    public CursorPagedResponse<DiscountCampaignResponse> list(
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        return service.list(cursor, limit);
    }

    @GetMapping("/{id}")
    @Operation(operationId = "getDiscountCampaignDraft", summary = "割引キャンペーンの詳細")
    public ApiResponse<DiscountCampaignResponse> find(@PathVariable("id") UUID id) {
        return ApiResponse.of(service.find(id));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(operationId = "createDiscountCampaignDraft", summary = "割引キャンペーンの下書きを作成")
    public ApiResponse<DiscountCampaignResponse> create(@RequestHeader("Idempotency-Key") UUID requestKey,
                                                        @Valid @RequestBody DiscountCampaignDraftRequest request) {
        long actorId = SecurityUtils.getCurrentUserId();
        String requestHash = fingerprint(request);
        try {
            return ApiResponse.of(service.create(actorId, requestKey, requestHash, request));
        } catch (DataIntegrityViolationException ex) {
            // 同じ作成キーが並行して確定した場合に、失敗したトランザクションの外で照合する。
            return ApiResponse.of(service.findCreated(actorId, requestKey, requestHash).orElseThrow(() -> ex));
        }
    }

    @PutMapping("/{id}")
    @Operation(operationId = "updateDiscountCampaignDraft", summary = "割引キャンペーンの下書きを更新")
    public ApiResponse<DiscountCampaignResponse> update(@PathVariable("id") UUID id,
                                                        @Valid @RequestBody DiscountCampaignDraftRequest request) {
        return ApiResponse.of(service.update(id, SecurityUtils.getCurrentUserId(), request));
    }

    @PostMapping("/{id}/publish")
    @Operation(operationId = "publishDiscountCampaign", summary = "割引キャンペーンを公開")
    public ApiResponse<DiscountCampaignLifecycle.Publication> publish(@PathVariable("id") UUID id,
            @Valid @RequestBody DiscountCampaignLifecycleRequest request) {
        return ApiResponse.of(lifecycle.publish(id, request.expectedVersion(), SecurityUtils.getCurrentUserId(), request.idempotencyKey()));
    }

    public record StopResponse(String status) { }

    @PostMapping("/{id}/stop")
    @Operation(operationId = "stopDiscountCampaign", summary = "割引キャンペーンを停止")
    public ApiResponse<StopResponse> stop(@PathVariable("id") UUID id,
            @Valid @RequestBody DiscountCampaignLifecycleRequest request) {
        lifecycle.stop(id, request.expectedVersion(), SecurityUtils.getCurrentUserId(), request.idempotencyKey());
        return ApiResponse.of(new StopResponse("STOPPED"));
    }

    @GetMapping("/{id}/usages")
    @Operation(operationId = "listDiscountCampaignUsages", summary = "割引キャンペーンの利用状況")
    public CursorPagedResponse<DiscountCampaignUsage> usages(@PathVariable("id") UUID id,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        var result = usages.list(id, cursor, limit);
        audit.recordSync("DISCOUNT_CAMPAIGN_USAGES_VIEWED", SecurityUtils.getCurrentUserId(), null,
                null, null, null, null, null, "{\"campaignId\":\"" + id + "\"}");
        return result;
    }

    private String fingerprint(DiscountCampaignDraftRequest request) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(objectMapper.writeValueAsBytes(request)));
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("下書きの作成条件を照合できません", ex);
        }
    }
}
