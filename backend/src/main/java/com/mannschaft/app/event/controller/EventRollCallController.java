package com.mannschaft.app.event.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.event.dto.RollCallCandidateResponse;
import com.mannschaft.app.event.dto.RollCallEntryRequest;
import com.mannschaft.app.event.dto.RollCallSessionRequest;
import com.mannschaft.app.event.dto.RollCallSessionResponse;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.service.EventRollCallService;
import com.mannschaft.app.event.service.EventScopeAccessGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 主催者点呼コントローラー。F03.12 §14 主催者点呼（一括チェックイン）APIを提供する。
 *
 * <p>スマホを持たない子供・高齢者向けに、チームの ADMIN/STAFF が点呼形式で
 * 参加予定者の出欠を一括記録し、ケア対象者の保護者へ自動通知する。</p>
 *
 * <p><b>認可（認可根治 Wave3-B12event）:</b> 全 EP に認可が一切敷設されておらず、Javadoc で
 * 謳われている「権限: ADMIN/STAFF」が実装されていなかった（参加予定者の氏名・ケア対象フラグ・
 * 見守り者数を含む個人情報が非メンバーにも閲覧・改竄可能だった）。DEPUTY_ADMIN を STAFF 相当として
 * 扱う既存基盤 {@link EventScopeAccessGuard#requireScopeAdmin} で全 EP を ADMIN/DEPUTY_ADMIN に限定する。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/events/{eventId}/roll-call")
@Tag(name = "主催者点呼", description = "F03.12 §14 主催者点呼（一括チェックイン）機能")
@RequiredArgsConstructor
public class EventRollCallController {

    private final EventRollCallService rollCallService;
    private final EventScopeAccessGuard eventScopeAccessGuard;
    /** 管理者向けの閲覧に親チーム上限を AND する共通の門（CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 点呼候補者一覧を取得する。
     *
     * <p>RSVP=ATTENDING/MAYBE の参加予定者を返す。
     * 各候補者にケア対象フラグ・見守り者数・既存チェックイン状態が付与される。</p>
     *
     * @param teamId  チームID
     * @param eventId イベントID
     * @return 点呼候補者レスポンスリスト
     */
    @GetMapping("/candidates")
    @Operation(summary = "点呼候補者一覧取得",
               description = "RSVP=ATTENDING/MAYBEの参加予定者一覧。ケア対象フラグ・保護者数・既チェックイン状態を含む。権限: ADMIN/STAFF")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<RollCallCandidateResponse>>> getCandidates(
            @PathVariable Long teamId,
            @PathVariable Long eventId) {
        Long operatorUserId = SecurityUtils.getCurrentUserId();
        // 閲覧（参加予定者の氏名・ケア対象フラグを返す）なので、管理者判定に親チーム上限を AND する。
        requireAdminWithinContentCap(operatorUserId, teamId, eventId);
        List<RollCallCandidateResponse> candidates =
                rollCallService.getRollCallCandidates(eventId, teamId, operatorUserId);
        return ResponseEntity.ok(ApiResponse.of(candidates));
    }

    /**
     * 点呼セッションを一括登録する。
     *
     * <p>1 トランザクションで複数メンバーの出欠を記録する。
     * rollCallSessionId を冪等キーとして使用するため、再送時は既存レコードを上書きする。
     * ケア対象者（isUnderCare=true）かつ PRESENT の場合、保護者へ即時通知が送信される（notifyGuardiansImmediately=true 時）。</p>
     *
     * @param teamId  チームID
     * @param eventId イベントID
     * @param request 点呼セッションリクエスト
     * @return 点呼セッション処理結果サマリ
     */
    @PostMapping
    @Operation(summary = "点呼セッション一括登録",
               description = "PRESENT/ABSENT/LATE を一括記録。ケア対象+PRESENT の場合は保護者通知を送信。冪等キー: rollCallSessionId。権限: ADMIN/STAFF")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "登録成功")
    public ResponseEntity<ApiResponse<RollCallSessionResponse>> submitRollCall(
            @PathVariable Long teamId,
            @PathVariable Long eventId,
            @Valid @RequestBody RollCallSessionRequest request) {
        Long operatorUserId = SecurityUtils.getCurrentUserId();
        eventScopeAccessGuard.requireScopeAdmin(operatorUserId, EventScopeType.TEAM, teamId, eventId);
        RollCallSessionResponse response =
                rollCallService.submitRollCall(eventId, teamId, operatorUserId, request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 過去の点呼セッション一覧を取得する（主催者向け履歴）。
     *
     * @param teamId  チームID
     * @param eventId イベントID
     * @return 点呼セッションIDリスト
     */
    @GetMapping("/sessions")
    @Operation(summary = "点呼セッション履歴一覧",
               description = "過去に実施した点呼セッションのIDリストを返す。権限: ADMIN")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<String>>> getSessions(
            @PathVariable Long teamId,
            @PathVariable Long eventId) {
        requireAdminWithinContentCap(SecurityUtils.getCurrentUserId(), teamId, eventId);
        List<String> sessions = rollCallService.getRollCallSessions(eventId);
        return ResponseEntity.ok(ApiResponse.of(sessions));
    }

    /**
     * 点呼結果を個別修正する（誤チェックの訂正）。
     *
     * <p>既送信の保護者通知タイムスタンプは引き継ぎ、重複通知を抑止する。</p>
     *
     * @param teamId  チームID
     * @param eventId イベントID
     * @param userId  修正対象ユーザーID
     * @param entry   修正内容
     * @return 204 No Content
     */
    @PatchMapping("/{userId}")
    @Operation(summary = "点呼結果個別修正",
               description = "誤チェックの訂正。既送信保護者通知は再送しない。権限: ADMIN")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "修正成功")
    public ResponseEntity<Void> patchRollCallEntry(
            @PathVariable Long teamId,
            @PathVariable Long eventId,
            @PathVariable Long userId,
            @Valid @RequestBody RollCallEntryRequest entry) {
        Long operatorUserId = SecurityUtils.getCurrentUserId();
        eventScopeAccessGuard.requireScopeAdmin(operatorUserId, EventScopeType.TEAM, teamId, eventId);
        rollCallService.patchRollCallEntry(eventId, userId, entry, operatorUserId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 管理者向けの閲覧（参加予定者の氏名・ケア対象・遅刻欠席の申告を返す）の認可。従来の管理者判定
     * （{@link EventScopeAccessGuard#requireScopeAdmin}）に、親チーム上限を AND する（CMP-261124-0159 PR-W9）。
     * 在籍を失いロール（user_roles）だけが残った元管理者は、非公開チーム（{@code MEMBERS_AND_ABOVE}）の中身を読めない
     * （拒否は部外者と同一の 403 COMMON_002）。Z-C1: main #5590 の SYSTEM_ADMIN の上限免除は撤去（SYSTEM_ADMIN はチーム・組織に入らない運用管理専用。非所属なら部外者と同一）。ガードのクラスは @Transactional のため、
     * 上限の判定は新しい入口を足さず Controller が行う。
     */
    private void requireAdminWithinContentCap(Long userId, Long teamId, Long eventId) {
        if (userId != null && scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, "TEAM")) {
            throw new com.mannschaft.app.common.BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
        }
        eventScopeAccessGuard.requireScopeAdmin(userId, EventScopeType.TEAM, teamId, eventId);
    }
}
