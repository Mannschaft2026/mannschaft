package com.mannschaft.app.digest.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.digest.DigestErrorCode;
import com.mannschaft.app.digest.DigestScopeType;
import com.mannschaft.app.digest.dto.DigestDetailResponse;
import com.mannschaft.app.digest.dto.DigestEditRequest;
import com.mannschaft.app.digest.dto.DigestGenerateRequest;
import com.mannschaft.app.digest.dto.DigestGenerateResponse;
import com.mannschaft.app.digest.dto.DigestListResponse;
import com.mannschaft.app.digest.dto.DigestPublishRequest;
import com.mannschaft.app.digest.dto.DigestPublishResponse;
import com.mannschaft.app.digest.dto.DigestRegenerateRequest;
import com.mannschaft.app.digest.service.DigestGenerationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;

/**
 * タイムラインダイジェストコントローラー。
 * ダイジェストの生成・一覧・詳細・公開・破棄・再生成・編集エンドポイントを提供する。
 * ID 直指定の操作は、所属外の利用者には不在と同じ 404（DIGEST_011）を返す。
 */
@RestController
@RequestMapping("/api/v1/timeline-digest")
@Tag(name = "タイムラインダイジェスト")
@RequiredArgsConstructor
public class DigestController {

    private final DigestGenerationService digestGenerationService;
    /**
     * CMP-261124-0159: ダイジェストの読み取り（履歴一覧・詳細）の共通の門（親チーム上限）。非公開チームでは正式メンバー以上だけが
     * 読める。拒否は従来の所属検証と同一の 403（COMMON_002）。判定はトランザクションの外（本 Controller）で行う。
     * CMP-261226-0124: ID 直指定の操作の所属外判定にも使う。
     */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * ダイジェスト手動生成。
     * AI スタイルの場合は 202 Accepted（非同期）、TEMPLATE の場合は 201 Created（同期）。
     */
    @PostMapping("/generate")
    @Operation(summary = "ダイジェスト手動生成")
    public ResponseEntity<ApiResponse<DigestGenerateResponse>> generate(
            @Valid @RequestBody DigestGenerateRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        DigestGenerateResponse response = digestGenerationService.generate(request, userId);

        HttpStatus status = "GENERATING".equals(response.getStatus())
                ? HttpStatus.ACCEPTED
                : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(ApiResponse.of(response));
    }

    /**
     * ダイジェストをブログ下書きとして公開。
     */
    @PostMapping("/{id}/publish")
    @Operation(summary = "ダイジェストをブログ下書きとして公開")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "公開成功")
    public ResponseEntity<ApiResponse<DigestPublishResponse>> publish(
            @PathVariable Long id,
            @Valid @RequestBody DigestPublishRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        concealFromOutsider(id, userId);
        DigestPublishResponse response = digestGenerationService.publish(id, request, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * ダイジェスト履歴一覧取得。
     */
    @GetMapping
    @Operation(summary = "ダイジェスト履歴一覧取得")
    public ResponseEntity<DigestListResponse> list(
            @RequestParam String scopeType,
            @RequestParam Long scopeId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long cursor,
            @RequestParam(required = false) Integer limit) {
        Long userId = SecurityUtils.getCurrentUserId();
        scopeContentAccessGate.checkScopeContentAccess(userId, scopeId, DigestScopeType.valueOf(scopeType).name());
        DigestListResponse response = digestGenerationService.list(
                scopeType, scopeId, status, cursor, limit, userId);
        return ResponseEntity.ok(response);
    }

    /**
     * ダイジェスト詳細取得。
     */
    @GetMapping("/{id}")
    @Operation(summary = "ダイジェスト詳細取得")
    public ResponseEntity<ApiResponse<DigestDetailResponse>> getDetail(@PathVariable Long id) {
        // entity 由来のスコープで門を通す（BOLA 対策。不在と所属外は DIGEST_011 の 404）
        Long userId = SecurityUtils.getCurrentUserId();
        DigestGenerationService.DigestScope scope = concealFromOutsider(id, userId);
        scopeContentAccessGate.checkScopeContentAccess(userId, scope.scopeId(), scope.scopeType());
        DigestDetailResponse response = digestGenerationService.getDetail(id);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * ダイジェスト破棄（GENERATED のみ）。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "ダイジェスト破棄")
    public ResponseEntity<ApiResponse<DigestDetailResponse>> discard(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        concealFromOutsider(id, userId);
        DigestDetailResponse response = digestGenerationService.discard(id, userId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * ダイジェスト再生成。
     */
    @PostMapping("/{id}/regenerate")
    @Operation(summary = "ダイジェスト再生成")
    public ResponseEntity<ApiResponse<DigestGenerateResponse>> regenerate(
            @PathVariable Long id,
            @Valid @RequestBody DigestRegenerateRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        concealFromOutsider(id, userId);
        DigestGenerateResponse response = digestGenerationService.regenerate(id, request, userId);

        HttpStatus status = "GENERATING".equals(response.getStatus())
                ? HttpStatus.ACCEPTED
                : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(ApiResponse.of(response));
    }

    /**
     * ダイジェストのインライン編集（GENERATED のみ）。
     */
    @PatchMapping("/{id}")
    @Operation(summary = "ダイジェストのインライン編集")
    public ResponseEntity<ApiResponse<DigestDetailResponse>> edit(
            @PathVariable Long id,
            @Valid @RequestBody DigestEditRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        concealFromOutsider(id, userId);
        DigestDetailResponse response = digestGenerationService.edit(id, request, userId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * ID 直指定の操作で、所属外の利用者には不在と同じ DIGEST_011（404）を返し、実在を隠す（CMP-261226-0124）。
     * 所属外とは、そのスコープの中身を閲覧できず、かつ管理者（ADMIN / DEPUTY_ADMIN）でもないこと。
     * 非公開チームでは、在籍を失ってロールだけが残った元管理者は管理者に数えず、所属外とする（F00 §20.2 規則 9）。
     * 公開チーム・組織では、在籍行の無い管理者は従来どおり所属外にしない。
     * 所属者の権限不足（403）は、呼び出し先の既存の認可がそのまま判定する。
     *
     * <p>判定はトランザクションの外（本 Controller）で行う。</p>
     */
    private DigestGenerationService.DigestScope concealFromOutsider(Long digestId, Long userId) {
        DigestGenerationService.DigestScope scope = digestGenerationService.findDigestScope(digestId);
        if (!scopeContentAccessGate.canAccessScopeContent(userId, scope.scopeId(), scope.scopeType())
                && !scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(
                        userId, scope.scopeId(), scope.scopeType())) {
            throw new BusinessException(DigestErrorCode.DIGEST_011);
        }
        return scope;
    }
}
