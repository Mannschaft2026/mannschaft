package com.mannschaft.app.tournament.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.tournament.dto.CreateTemplateRequest;
import com.mannschaft.app.tournament.dto.PresetResponse;
import com.mannschaft.app.tournament.dto.TemplateResponse;
import com.mannschaft.app.tournament.dto.UpdateTemplateRequest;
import com.mannschaft.app.tournament.service.SystemPresetService;
import com.mannschaft.app.tournament.service.TournamentTemplateService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;


/**
 * テンプレート管理コントローラー（組織ADMIN）。
 * 7 endpoints: GET list, POST create, POST clone, GET detail, PATCH update, DELETE, GET public presets
 *
 * <p>認可根治戦役 Wave2 トランシェ2C: 従来は認可が完全欠落しており、認証さえあれば他組織の
 * テンプレートを閲覧/更新/削除できる IDOR/BOLA の穴だった（{@link TournamentTemplateService}
 * 参照）。閲覧は組織メンバー、変更（作成/複製/更新/削除）は主催組織 ADMIN/DEPUTY_ADMIN。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@Tag(name = "大会テンプレート管理", description = "F08.7 テンプレートCRUD")
@RequiredArgsConstructor
public class TournamentTemplateController {

    private final TournamentTemplateService templateService;
    private final SystemPresetService presetService;


    @GetMapping("/api/v1/organizations/{orgId}/tournament-templates")
    @Operation(summary = "テンプレート一覧")
    public ResponseEntity<PagedResponse<TemplateResponse>> listTemplates(
            @PathVariable Long orgId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<TemplateResponse> result = templateService.listTemplates(
                orgId, SecurityUtils.getCurrentUserId(), PageRequest.of(page, size));
        return ResponseEntity.ok(PagedResponse.of(result.getContent(),
                new PagedResponse.PageMeta(result.getTotalElements(), page, size, result.getTotalPages())));
    }

    @PostMapping("/api/v1/organizations/{orgId}/tournament-templates")
    @Operation(summary = "テンプレート作成（ゼロから）")
    public ResponseEntity<ApiResponse<TemplateResponse>> createTemplate(
            @PathVariable Long orgId,
            @Valid @RequestBody CreateTemplateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.of(templateService.createTemplate(orgId, SecurityUtils.getCurrentUserId(), request)));
    }

    @PostMapping("/api/v1/organizations/{orgId}/tournament-templates/clone/{presetId}")
    @Operation(summary = "プリセットから複製して作成")
    public ResponseEntity<ApiResponse<TemplateResponse>> cloneFromPreset(
            @PathVariable Long orgId,
            @PathVariable Long presetId) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.of(templateService.cloneFromPreset(orgId, SecurityUtils.getCurrentUserId(), presetId)));
    }

    @GetMapping("/api/v1/organizations/{orgId}/tournament-templates/{templateId}")
    @Operation(summary = "テンプレート詳細")
    public ResponseEntity<ApiResponse<TemplateResponse>> getTemplate(
            @PathVariable Long orgId,
            @PathVariable Long templateId) {
        return ResponseEntity.ok(ApiResponse.of(
                templateService.getTemplate(orgId, templateId, SecurityUtils.getCurrentUserId())));
    }

    @PatchMapping("/api/v1/organizations/{orgId}/tournament-templates/{templateId}")
    @Operation(summary = "テンプレート更新")
    public ResponseEntity<ApiResponse<TemplateResponse>> updateTemplate(
            @PathVariable Long orgId,
            @PathVariable Long templateId,
            @Valid @RequestBody UpdateTemplateRequest request) {
        return ResponseEntity.ok(ApiResponse.of(templateService.updateTemplate(
                orgId, templateId, SecurityUtils.getCurrentUserId(), request)));
    }

    @DeleteMapping("/api/v1/organizations/{orgId}/tournament-templates/{templateId}")
    @Operation(summary = "テンプレート論理削除")
    public ResponseEntity<Void> deleteTemplate(
            @PathVariable Long orgId,
            @PathVariable Long templateId) {
        templateService.deleteTemplate(orgId, templateId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    // SecurityConfig の anyRequest().authenticated() で認証必須。全組織共通のシステム公開
    // プリセット一覧を返すのみで、ユーザー固有情報は含まない。
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/api/v1/tournament-presets")
    @Operation(summary = "公開プリセット一覧")
    public ResponseEntity<PagedResponse<PresetResponse>> listPublicPresets(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<PresetResponse> result = presetService.listPresets(PageRequest.of(page, size));
        return ResponseEntity.ok(PagedResponse.of(result.getContent(),
                new PagedResponse.PageMeta(result.getTotalElements(), page, size, result.getTotalPages())));
    }
}
