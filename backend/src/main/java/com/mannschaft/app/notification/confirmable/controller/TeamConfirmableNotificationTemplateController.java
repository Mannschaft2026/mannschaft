package com.mannschaft.app.notification.confirmable.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationTemplateCreateRequest;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationTemplateResponse;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationTemplateUpdateRequest;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationTemplateEntity;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.mapper.ConfirmableNotificationMapper;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationTemplateService;
import com.mannschaft.app.notification.confirmable.service.ConfirmableScopeAuthorizer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * F04.9 チーム確認通知テンプレートコントローラー。
 *
 * <p>確認通知テンプレートの CRUD（一覧・作成・更新・論理削除）APIを提供する。</p>
 */
@RestController
@RequestMapping("/api/v1/teams/{teamId}/confirmable-notification-templates")
@Tag(name = "確認通知テンプレート", description = "F04.9 チーム確認通知テンプレート CRUD")
@RequiredArgsConstructor
public class TeamConfirmableNotificationTemplateController {

    private final ConfirmableNotificationTemplateService templateService;
    private final ConfirmableNotificationMapper mapper;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ConfirmableScopeAuthorizer scopeAuthorizer;

    /**
     * F04.9 §2 が定める確認通知の送信権限（CMP-260909-1141）。
     *
     * <p>書き込み系（送信・キャンセル・リマインド再送・設定更新・テンプレート CRUD）は
     * 「ADMIN、または本権限を持つ DEPUTY_ADMIN」で認可する。カタログ登録と DEPUTY_ADMIN への
     * 既定付与（{@code is_default=1}）は
     * {@code V216.20260918083734__add_send_notification_permission.sql} が行う。
     * 閲覧系は従来どおり {@code checkMembership} のままである。</p>
     */
    private static final String SEND_NOTIFICATION = "SEND_NOTIFICATION";

    /**
     * チームの確認通知テンプレート一覧を取得する（論理削除済み除外）。
     *
     * <p>認可根治戦役 Wave7: 閲覧系のため {@code checkMembership}（兄弟の通知一覧取得と同じ粒度）。</p>
     */
    @GetMapping
    @Operation(summary = "確認通知テンプレート一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<ConfirmableNotificationTemplateResponse>>> list(
            @PathVariable Long teamId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 親チーム上限（CMP-261124-0159 PR-W7）: 非公開チームのテンプレートは在籍の正規メンバー以上にだけ返す。
        scopeContentAccessGate.checkScopeContentAccess(currentUserId, teamId, ScopeType.TEAM.name());
        List<ConfirmableNotificationTemplateEntity> entities =
                templateService.findAll(ScopeType.TEAM, teamId);
        return ResponseEntity.ok(ApiResponse.of(mapper.toTemplateResponseList(entities)));
    }

    /**
     * 確認通知テンプレートを作成する。
     *
     * <p>認可根治戦役 Wave7 → CMP-260909-1141: 管理操作のため
     * {@code checkAdminOrHasPermissionInScope(..., "SEND_NOTIFICATION")}（兄弟の通知送信と同じ粒度）。</p>
     */
    @PostMapping
    @Operation(summary = "確認通知テンプレート作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<ConfirmableNotificationTemplateResponse>> create(
            @PathVariable Long teamId,
            @Valid @RequestBody ConfirmableNotificationTemplateCreateRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrHasPermissionInScope(
                currentUserId, teamId, ScopeType.TEAM.name(), SEND_NOTIFICATION);
        ConfirmableNotificationTemplateResponse response = templateService.create(
                ScopeType.TEAM,
                teamId,
                request.getName(),
                request.getTitle(),
                request.getBody(),
                request.getDefaultPriority(),
                request.getDefaultRecipientGroupId(),
                currentUserId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.of(response));
    }

    /**
     * 確認通知テンプレートを更新する。
     *
     * <p>認可根治戦役 Wave7: 認可に用いるスコープは URL のパス変数ではなく<b>テンプレート実体
     * （{@code scope_type}/{@code scope_id}）由来</b>で確定する。パス変数のスコープと実体のスコープが
     * 一致しない場合は {@code TEMPLATE_NOT_FOUND}（404）を返して<b>存在を秘匿</b>する
     * （403 を返すと当該 ID のテンプレートが実在することを漏らすため）。</p>
     */
    @PutMapping("/{templateId}")
    @Operation(summary = "確認通知テンプレート更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<ConfirmableNotificationTemplateResponse>> update(
            @PathVariable Long teamId,
            @PathVariable Long templateId,
            @Valid @RequestBody ConfirmableNotificationTemplateUpdateRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        ConfirmableNotificationTemplateEntity existing = templateService.findById(templateId);
        // 存在オラクル封鎖（CMP-260923-0954 W3b）: 他スコープのテンプレートは不在 ID と同一の TEMPLATE_NOT_FOUND に畳む。
        if (ScopeType.TEAM != existing.getScopeType() || !teamId.equals(existing.getScopeId())) {
            throw new BusinessException(ConfirmableNotificationErrorCode.TEMPLATE_NOT_FOUND);
        }
        // 同スコープの権限不足は 403、無関係な者は不在 ID と同一の TEMPLATE_NOT_FOUND。
        scopeAuthorizer.requireSendPermission(
                currentUserId, ScopeType.TEAM, teamId, ConfirmableNotificationErrorCode.TEMPLATE_NOT_FOUND);
        ConfirmableNotificationTemplateResponse response = templateService.update(
                templateId,
                request.getName(),
                request.getTitle(),
                request.getBody(),
                request.getDefaultPriority(),
                request.getDefaultRecipientGroupId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 確認通知テンプレートを論理削除する。
     *
     * <p>物理削除は行わない。削除後も確認通知の template_id 参照が壊れない。</p>
     *
     * <p>認可根治戦役 Wave7: {@link #update} と同じくテンプレート実体由来のスコープ突合を行い、
     * 不一致は {@code TEMPLATE_NOT_FOUND}（404・存在秘匿）とする。権限の無い無関係な者も同じ応答にする。</p>
     */
    @DeleteMapping("/{templateId}")
    @Operation(summary = "確認通知テンプレート削除（論理削除）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> delete(
            @PathVariable Long teamId,
            @PathVariable Long templateId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        ConfirmableNotificationTemplateEntity existing = templateService.findById(templateId);
        // 存在オラクル封鎖（CMP-260923-0954 W3b）: 他スコープのテンプレートは不在 ID と同一の TEMPLATE_NOT_FOUND に畳む。
        if (ScopeType.TEAM != existing.getScopeType() || !teamId.equals(existing.getScopeId())) {
            throw new BusinessException(ConfirmableNotificationErrorCode.TEMPLATE_NOT_FOUND);
        }
        // 同スコープの権限不足は 403、無関係な者は不在 ID と同一の TEMPLATE_NOT_FOUND。
        scopeAuthorizer.requireSendPermission(
                currentUserId, ScopeType.TEAM, teamId, ConfirmableNotificationErrorCode.TEMPLATE_NOT_FOUND);
        templateService.softDelete(templateId);
        return ResponseEntity.noContent().build();
    }
}
