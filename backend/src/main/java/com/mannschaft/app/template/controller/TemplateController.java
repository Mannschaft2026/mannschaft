package com.mannschaft.app.template.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.template.dto.ModuleSummaryResponse;
import com.mannschaft.app.template.dto.TemplateResponse;
import com.mannschaft.app.template.dto.TemplateSummaryResponse;
import com.mannschaft.app.template.service.ModuleScopeView;
import com.mannschaft.app.template.service.TemplateService;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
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
 * テンプレート参照コントローラー。テンプレート一覧・詳細・紐付きモジュール取得を提供する。
 *
 * <p>閉鎖中は範囲外のモジュールを除き、一覧の {@code moduleCount} は除いた後の件数にする（陣 A4-7 T1。キャッシュの外で絞る）。</p>
 */
@RestController
@RequestMapping("/api/v1/templates")
@Tag(name = "テンプレート管理")
@RequiredArgsConstructor
public class TemplateController {

    private final TemplateService templateService;
    private final ModuleScopeView moduleScopeView;

    /**
     * アクティブなテンプレート一覧を取得する。
     *
     * <p>SecurityConfig の anyRequest().authenticated()（既定ルール）で保護され、
     * TeamTemplateEntity は組織非依存のグローバルカタログのため全認証ユーザーに同一内容を返す。</p>
     */
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping
    @Operation(summary = "テンプレート一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<TemplateSummaryResponse>>> getTemplates() {
        return ResponseEntity.ok(ApiResponse.of(moduleScopeView.templates(templateService.getTemplates())));
    }

    /**
     * テンプレート詳細を取得する。
     *
     * <p>SecurityConfig の anyRequest().authenticated()（既定ルール）で保護され、
     * TeamTemplateEntity は組織非依存のグローバルカタログのため全認証ユーザーに同一内容を返す。</p>
     */
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/{id}")
    @Operation(summary = "テンプレート詳細取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<TemplateResponse>> getTemplate(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(moduleScopeView.template(templateService.getTemplate(id).getData())));
    }

    /**
     * テンプレートに紐付くモジュール一覧を取得する。
     *
     * <p>SecurityConfig の anyRequest().authenticated()（既定ルール）で保護され、
     * TeamTemplateEntity は組織非依存のグローバルカタログのため全認証ユーザーに同一内容を返す。</p>
     */
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/{id}/modules")
    @Operation(summary = "テンプレートモジュール一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<ModuleSummaryResponse>>> getTemplateModules(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(moduleScopeView.templateModules(templateService.getTemplateModules(id))));
    }
}
