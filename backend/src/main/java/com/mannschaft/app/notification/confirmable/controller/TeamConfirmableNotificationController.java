package com.mannschaft.app.notification.confirmable.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationCreateRequest;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationDetailResponse;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationRecipientResponse;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationResponse;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationSendAcceptedResponse;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableRecipientPreviewRequest;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableRecipientPreviewResponse;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.mapper.ConfirmableNotificationMapper;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationRecipientPageFacade;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationService;
import com.mannschaft.app.notification.confirmable.service.ConfirmableScopeAuthorizer;
import com.mannschaft.app.notification.confirmable.service.ConfirmableRecipientPreviewService;
import com.mannschaft.app.common.BusinessException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.stream.Collectors;

/**
 * F04.9 チーム確認通知コントローラー。
 *
 * <p>確認通知の送信・一覧・詳細・キャンセル・リマインド再送・受信者一覧・確認APIを提供する。</p>
 */
@RestController
@RequestMapping("/api/v1/teams/{teamId}/confirmable-notifications")
@Tag(name = "チーム確認通知", description = "F04.9 チーム確認通知 CRUD・ステータス管理")
@RequiredArgsConstructor
public class TeamConfirmableNotificationController {

    private final ConfirmableNotificationService notificationService;
    private final ConfirmableRecipientPreviewService recipientPreviewService;
    private final ConfirmableNotificationRecipientRepository recipientRepository;
    private final ConfirmableNotificationMapper mapper;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ConfirmableScopeAuthorizer scopeAuthorizer;
    private final ConfirmableNotificationRecipientPageFacade recipientPageFacade;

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
     * 確認通知を送信する（CMP-260920-1040 軍議第8版確定稿 §3.3・AC-19）。
     *
     * <p>宛先は {@code targets} / {@code recipientGroupId} / 省略（既定＝自チーム）で指定する
     * （公開 API の {@code recipientUserIds} は廃止・AC-11）。本体・targets・fanoutジョブを同一
     * トランザクションで作成し、受信者行は作らずに <b>202 Accepted</b> を返す（AC-19）。</p>
     */
    @PostMapping
    @Operation(summary = "確認通知送信")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "202", description = "受付成功（非同期配信）")
    public ResponseEntity<ApiResponse<ConfirmableNotificationSendAcceptedResponse>> send(
            @PathVariable Long teamId,
            @Valid @RequestBody ConfirmableNotificationCreateRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 認可根治 Wave3-B12notif → CMP-260909-1141: 通知送信は管理操作（受信者へ強制配信）。
        // 設計書 F04.9 §2 のとおり「ADMIN、または SEND_NOTIFICATION を持つ DEPUTY_ADMIN」で判定する。
        accessControlService.checkAdminOrHasPermissionInScope(
                currentUserId, teamId, ScopeType.TEAM.name(), SEND_NOTIFICATION);
        ConfirmableNotificationSendAcceptedResponse response = notificationService.sendAsync(
                ScopeType.TEAM, teamId, request, currentUserId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.of(response));
    }

    /** 送信前に宛先の見込み件数を取得する。 */
    @PostMapping("/recipient-preview")
    @Operation(summary = "確認通知の宛先件数プレビュー")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ConfirmableRecipientPreviewResponse>> previewRecipients(
            @PathVariable Long teamId,
            @Valid @RequestBody ConfirmableRecipientPreviewRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrHasPermissionInScope(
                currentUserId, teamId, ScopeType.TEAM.name(), SEND_NOTIFICATION);
        return ResponseEntity.ok(ApiResponse.of(recipientPreviewService.previewForPublicRequest(
                ScopeType.TEAM, teamId, currentUserId, request)));
    }

    /**
     * チームの確認通知一覧を取得する（作成日時降順）。
     */
    @GetMapping
    @Operation(summary = "確認通知一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<ConfirmableNotificationResponse>>> list(
            @PathVariable Long teamId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 認可根治 Wave3-B12notif: 一覧は閲覧系のため checkMembership（非メンバーの BOLA 一覧取得を根治）。
        // 親チーム上限（CMP-261124-0159 PR-W7）: 非公開チームの一覧は在籍の正規メンバー以上にだけ返す。
        scopeContentAccessGate.checkScopeContentAccess(currentUserId, teamId, ScopeType.TEAM.name());
        List<ConfirmableNotificationEntity> entities =
                notificationService.listByScope(ScopeType.TEAM, teamId);
        List<ConfirmableNotificationResponse> responses = entities.stream()
                .map(entity -> {
                    ConfirmableNotificationResponse res = mapper.toResponse(entity);
                    // 確認済み受信者数をリポジトリから取得してセット
                    long confirmedCount = recipientRepository
                            .countByConfirmableNotificationIdAndIsConfirmedTrue(entity.getId());
                    res.setConfirmedCount(confirmedCount);
                    return res;
                })
                .collect(Collectors.toList());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }

    /**
     * 確認通知の詳細を取得する。
     *
     * <p>スコープ整合チェック：通知のスコープがリクエストの teamId と一致することを確認する。</p>
     */
    @GetMapping("/{notificationId}")
    @Operation(summary = "確認通知詳細取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ConfirmableNotificationDetailResponse>> getDetail(
            @PathVariable Long teamId,
            @PathVariable Long notificationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        ConfirmableNotificationEntity entity = notificationService.getDetail(notificationId);

        // 存在オラクル封鎖（CMP-260923-0954 W3b）: 他スコープの通知は不在 ID と同一の NOT_FOUND に畳む。
        requireInScope(entity, teamId);
        // 閲覧系は在籍が条件。無関係な者は不在 ID と同一の NOT_FOUND、関係者の権限不足は 403。
        scopeAuthorizer.requireMember(currentUserId, ScopeType.TEAM, teamId, ConfirmableNotificationErrorCode.NOT_FOUND);

        ConfirmableNotificationDetailResponse response = mapper.toDetailResponse(entity);
        long confirmedCount = recipientRepository
                .countByConfirmableNotificationIdAndIsConfirmedTrue(notificationId);
        response.setConfirmedCount(confirmedCount);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 確認通知をキャンセルする。
     *
     * <p>ACTIVE 状態の通知のみキャンセル可能。完了・期限切れ済みはエラー。</p>
     */
    @PatchMapping("/{notificationId}/cancel")
    @Operation(summary = "確認通知キャンセル")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "キャンセル成功")
    public ResponseEntity<Void> cancel(
            @PathVariable Long teamId,
            @PathVariable Long notificationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        ConfirmableNotificationEntity entity = notificationService.getDetail(notificationId);

        // 存在オラクル封鎖（CMP-260923-0954 W3b）: 他スコープの通知は不在 ID と同一の NOT_FOUND に畳む。
        requireInScope(entity, teamId);
        // 認可根治 Wave3-B12notif → CMP-260909-1141: キャンセルは管理操作のため SEND_NOTIFICATION で判定。
        // 状態の判定（409）は認可の後（部外者に通知の状態を漏らさない）。
        scopeAuthorizer.requireSendPermission(
                currentUserId, ScopeType.TEAM, teamId, ConfirmableNotificationErrorCode.NOT_FOUND);

        notificationService.cancel(notificationId, currentUserId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 未確認受信者にリマインドを再送する。
     *
     * <p>ACTIVE 状態かつ未確認受信者が存在する場合にのみ再送を実行する。</p>
     */
    @PostMapping("/{notificationId}/resend-reminder")
    @Operation(summary = "リマインド再送")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "再送成功")
    public ResponseEntity<Void> resendReminder(
            @PathVariable Long teamId,
            @PathVariable Long notificationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        ConfirmableNotificationEntity entity = notificationService.getDetail(notificationId);

        // 存在オラクル封鎖（CMP-260923-0954 W3b）: 他スコープの通知は不在 ID と同一の NOT_FOUND に畳む。
        requireInScope(entity, teamId);
        // 認可根治 Wave3-B12notif → CMP-260909-1141: リマインド再送は管理操作のため SEND_NOTIFICATION で判定。
        scopeAuthorizer.requireSendPermission(
                currentUserId, ScopeType.TEAM, teamId, ConfirmableNotificationErrorCode.NOT_FOUND);

        notificationService.resendReminder(notificationId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 確認通知の受信者一覧を取得する。
     *
     * <p><b>F04.9 Phase D 認可分岐</b>:
     * <ul>
     *   <li>ADMIN+ → 全件返す（HIDDEN を含むすべての公開範囲で閲覧可）</li>
     *   <li>非 ADMIN かつ {@code unconfirmedVisibility = HIDDEN} → 403</li>
     *   <li>非 ADMIN かつ {@code unconfirmedVisibility = CREATOR_AND_ADMIN} → 403（既存挙動）</li>
     *   <li>非 ADMIN かつ {@code unconfirmedVisibility = ALL_MEMBERS} かつ
     *       呼び出しユーザーが当通知の受信者である場合 → 未確認者のみ返す
     *       （confirmedAt / confirmedVia / excludedAt は NULL マスク）</li>
     *   <li>それ以外 → 403</li>
     * </ul>
     * </p>
     */
    @GetMapping("/{notificationId}/recipients")
    @Operation(summary = "受信者一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<ConfirmableNotificationRecipientResponse>>> getRecipients(
            @PathVariable Long teamId,
            @PathVariable Long notificationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        ConfirmableNotificationEntity notification = notificationService.getDetail(notificationId);

        // 存在オラクル封鎖（CMP-260923-0954 W3b）: 他スコープの通知は不在 ID と同一の NOT_FOUND に畳む。
        // ADMIN であっても他 scope の notificationId で受信者一覧を覗ける副次 BOLA を根治（Wave3-B12notif）。
        requireInScope(notification, teamId);

        // 親チーム上限（CMP-261124-0159 PR-W7）: ADMIN の高速パス・受信者本人の経路にも上限を重ねる。
        // 在籍を失い user_roles だけに ADMIN が残る者・非公開チームのサポーター等は、権限なしと同じ拒否にする。
        if (scopeContentAccessGate.isBeyondTeamContentCap(currentUserId, teamId, ScopeType.TEAM.name())) {
            // 上限による拒否は部外者・不在 ID と同一の NOT_FOUND（関係者の 403 に分けない）。
            throw new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND);
        }

        // ADMIN+ なら全件返す（既存挙動）
        // CMP-260920-1040是正: getRecipients は退会者でも500化しないネイティブ投影から
        // 直接DTOを返すため、mapper を経由しない（家老の検出・殿の確認）。
        if (accessControlService.isAdminOrAbove(currentUserId, teamId, ScopeType.TEAM.name())) {
            List<ConfirmableNotificationRecipientResponse> responses =
                    notificationService.getRecipients(notificationId);
            return ResponseEntity.ok(ApiResponse.of(responses));
        }

        // 非 ADMIN は ALL_MEMBERS かつ受信者本人のみ閲覧可（Service 層で公開範囲・受信者判定 + マスク済みDTO取得）。
        // 受信者行を持つ元メンバーも従来どおり見られる（殿の判断4）。
        // CMP-260920-1040是正: getRecipientsForMember はネイティブ投影から直接マスク済みDTOを返すため、
        // mapper を経由しない（家老の検出・殿の確認。退会者を含んでも500化しない）。
        try {
            List<ConfirmableNotificationRecipientResponse> responses =
                    notificationService.getRecipientsForMember(notificationId, currentUserId);
            return ResponseEntity.ok(ApiResponse.of(responses));
        } catch (BusinessException e) {
            if (e.getErrorCode() != CommonErrorCode.COMMON_002) {
                throw e;
            }
            // 閲覧できない非 ADMIN: 関係者なら 403、無関係な者は不在 ID と同一の NOT_FOUND（存在オラクル封鎖）。
            throw scopeAuthorizer.denial(
                    currentUserId, ScopeType.TEAM, teamId, ConfirmableNotificationErrorCode.NOT_FOUND);
        }
    }

    /**
     * CMP-260920-1040: 受信者一覧をページングして取得する（軍議第8版確定稿 §9.5・AC-30・AC-59・AC-60）。
     */
    @GetMapping("/{notificationId}/recipients/page")
    @Operation(summary = "受信者一覧取得（ページング）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationRecipientPageResponse>>
            getRecipientsPage(
                    @PathVariable Long teamId,
                    @PathVariable Long notificationId,
                    @org.springframework.web.bind.annotation.RequestParam(defaultValue = "0") int page,
                    @org.springframework.web.bind.annotation.RequestParam(defaultValue = "50") int size,
                    @org.springframework.web.bind.annotation.RequestParam(defaultValue = "false") boolean unconfirmedOnly) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // CMP-260923-0954 W3b: 認可（スコープ解決・所属・ADMIN 判定）は tx の外のファサードが済ませてから tx 本体へ渡す。
        return ResponseEntity.ok(ApiResponse.of(recipientPageFacade.getRecipientsPage(
                ScopeType.TEAM, teamId, notificationId, currentUserId, page, size, unconfirmedOnly)));
    }

    /**
     * ログインユーザーが確認通知を確認済みにする（MEMBER以上）。
     *
     * <p>ACTIVE 状態の通知に対して自分自身の確認のみ可能。</p>
     *
     * <p><b>認可（{@link AuthorizedInService} 付与の根拠・認可根治戦役 Wave7 監査済）</b>:
     * パス変数 {@code teamId} は自身ではスコープ判定に用いない（本 EP の実処理は
     * notificationId のみで完結する）。認可の実体は
     * {@code ConfirmableNotificationConfirmService#confirm(Long, Long)} が受信者行を
     * （{@code ConfirmableNotificationRecipientRepository#existsByConfirmableNotificationIdAndUserIdAndExcludedAtIsNull}）
     * <b>呼び出しユーザー自身の、除外されていない受信者行のみ</b>ロックなしで特定し、
     * 該当しない場合（通知の不在・非受信者・除外済み）は状態によらず {@code NOT_FOUND} を投げる構造にある
     * （CMP-260923-0954 W3b: 通知の実在・状態を受信者以外へ漏らさない）。
     * このため他人宛の確認通知を確認済みにすることは構造上できない自己スコープ EP であり、
     * {@code teamId} の実スコープと notificationId の実スコープが仮に食い違っていても、確認できるのは
     * 常に呼び出しユーザー自身の受信者行のみで権限昇格は発生しない。
     * データ依存でない構造的な自己スコープ認可のため白名簿クラス呼び出しを持たず、
     * 本マーカーで監査済であることを明示する。</p>
     */
    @PostMapping("/{notificationId}/confirm")
    @Operation(summary = "確認通知を確認済みにする")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "確認成功")
    @AuthorizedInService
    public ResponseEntity<Void> confirm(
            @PathVariable Long teamId,
            @PathVariable Long notificationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        notificationService.confirm(notificationId, currentUserId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 通知がパスのスコープ配下でなければ、不在 ID と同一の {@code NOT_FOUND} を投げる
     * （他スコープの実在 ID を不在と別の応答にすると、応答の差だけで ID の実在が判る）。
     */
    private static void requireInScope(ConfirmableNotificationEntity entity, Long teamId) {
        if (ScopeType.TEAM != entity.getScopeType() || !teamId.equals(entity.getScopeId())) {
            throw new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND);
        }
    }
}
