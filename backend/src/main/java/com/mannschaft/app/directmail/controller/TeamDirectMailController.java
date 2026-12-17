package com.mannschaft.app.directmail.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.directmail.dto.CreateDirectMailRequest;
import com.mannschaft.app.directmail.dto.DirectMailRecipientResponse;
import com.mannschaft.app.directmail.dto.DirectMailResponse;
import com.mannschaft.app.directmail.dto.DirectMailStatsResponse;
import com.mannschaft.app.directmail.dto.EstimateRecipientsRequest;
import com.mannschaft.app.directmail.dto.EstimateRecipientsResponse;
import com.mannschaft.app.directmail.dto.PreviewMailRequest;
import com.mannschaft.app.directmail.dto.PreviewMailResponse;
import com.mannschaft.app.directmail.dto.ScheduleMailRequest;
import com.mannschaft.app.directmail.dto.UpdateDirectMailRequest;
import com.mannschaft.app.directmail.service.DirectMailService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;

/**
 * チームダイレクトメールコントローラー。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/direct-mails")
@Tag(name = "チームダイレクトメール", description = "F09.6 チームDM配信")
@RequiredArgsConstructor
public class TeamDirectMailController {

    private final DirectMailService directMailService;
    /** 親チーム上限の門（CMP-261124-0159 PR-W7）。DirectMailService は凍結ストアの照合キーに載るため、門はトランザクションの外のここで通す。 */
    private final ScopeContentAccessGate scopeContentAccessGate;


    /**
     * メールを作成する（下書き保存）。
     */
    @PostMapping
    @Operation(summary = "ダイレクトメール作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<DirectMailResponse>> createMail(
            @PathVariable Long teamId, @Valid @RequestBody CreateDirectMailRequest request) {
        DirectMailResponse response = directMailService.createMail("TEAM", teamId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * メール一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "ダイレクトメール一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<DirectMailResponse>> listMails(
            @PathVariable Long teamId, @PageableDefault(size = 20) Pageable pageable) {
        requireContentAccess(teamId);
        PagedResponse<DirectMailResponse> response =
                directMailService.listMails("TEAM", teamId, SecurityUtils.getCurrentUserId(), pageable);
        return ResponseEntity.ok(response);
    }

    /**
     * メール詳細を取得する。
     */
    @GetMapping("/{id}")
    @Operation(summary = "ダイレクトメール詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<DirectMailResponse>> getMail(
            @PathVariable Long teamId, @PathVariable Long id) {
        requireContentAccess(teamId);
        DirectMailResponse response =
                directMailService.getMail("TEAM", teamId, SecurityUtils.getCurrentUserId(), id);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * メールを編集する。
     */
    @PutMapping("/{id}")
    @Operation(summary = "ダイレクトメール編集")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<DirectMailResponse>> updateMail(
            @PathVariable Long teamId, @PathVariable Long id,
            @Valid @RequestBody UpdateDirectMailRequest request) {
        DirectMailResponse response =
                directMailService.updateMail("TEAM", teamId, SecurityUtils.getCurrentUserId(), id, request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * メールを即時送信する。
     */
    @PostMapping("/{id}/send")
    @Operation(summary = "ダイレクトメール即時送信")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "送信開始")
    public ResponseEntity<ApiResponse<DirectMailResponse>> sendMail(
            @PathVariable Long teamId, @PathVariable Long id) {
        DirectMailResponse response =
                directMailService.sendMail("TEAM", teamId, SecurityUtils.getCurrentUserId(), id);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * メールを予約送信する。
     */
    @PostMapping("/{id}/schedule")
    @Operation(summary = "ダイレクトメール予約送信")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "予約成功")
    public ResponseEntity<ApiResponse<DirectMailResponse>> scheduleMail(
            @PathVariable Long teamId, @PathVariable Long id,
            @Valid @RequestBody ScheduleMailRequest request) {
        DirectMailResponse response =
                directMailService.scheduleMail("TEAM", teamId, SecurityUtils.getCurrentUserId(), id, request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 送信をキャンセルする。
     */
    @PostMapping("/{id}/cancel")
    @Operation(summary = "ダイレクトメール送信キャンセル")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "キャンセル成功")
    public ResponseEntity<ApiResponse<DirectMailResponse>> cancelMail(
            @PathVariable Long teamId, @PathVariable Long id) {
        DirectMailResponse response =
                directMailService.cancelMail("TEAM", teamId, SecurityUtils.getCurrentUserId(), id);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 受信者一覧を取得する。
     */
    @GetMapping("/{id}/recipients")
    @Operation(summary = "受信者一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<DirectMailRecipientResponse>> listRecipients(
            @PathVariable Long teamId, @PathVariable Long id,
            @PageableDefault(size = 50) Pageable pageable) {
        requireWithinTeamContentCap(teamId);
        PagedResponse<DirectMailRecipientResponse> response =
                directMailService.listRecipients("TEAM", teamId, SecurityUtils.getCurrentUserId(), id, pageable);
        return ResponseEntity.ok(response);
    }

    /**
     * 送信統計を取得する。
     */
    @GetMapping("/{id}/stats")
    @Operation(summary = "送信統計")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<DirectMailStatsResponse>> getStats(
            @PathVariable Long teamId, @PathVariable Long id) {
        requireContentAccess(teamId);
        DirectMailStatsResponse response =
                directMailService.getStats("TEAM", teamId, SecurityUtils.getCurrentUserId(), id);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * メールプレビューを生成する。
     */
    @PostMapping("/preview")
    @Operation(summary = "メールプレビュー")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "プレビュー生成成功")
    public ResponseEntity<ApiResponse<PreviewMailResponse>> preview(
            @PathVariable Long teamId, @Valid @RequestBody PreviewMailRequest request) {
        requireContentAccess(teamId);
        PreviewMailResponse response =
                directMailService.preview("TEAM", teamId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 配信対象数を見積もる。
     */
    @PostMapping("/estimate-recipients")
    @Operation(summary = "配信対象数見積")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "見積成功")
    public ResponseEntity<ApiResponse<EstimateRecipientsResponse>> estimateRecipients(
            @PathVariable Long teamId, @Valid @RequestBody EstimateRecipientsRequest request) {
        requireWithinTeamContentCap(teamId);
        EstimateRecipientsResponse response =
                directMailService.estimateRecipients("TEAM", teamId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /** 読み取り（一覧・詳細・統計・プレビュー）の入口で親チーム上限を判定する（存在確認より先。拒否は部外者と同一の 403 COMMON_002）。 */
    private void requireContentAccess(Long teamId) {
        scopeContentAccessGate.checkScopeContentAccess(SecurityUtils.getCurrentUserId(), teamId, "TEAM");
    }

    /**
     * 管理者専用の読み取り（受信者一覧・配信対象見積）にも親チーム上限を重ねる。
     * 在籍を失い user_roles だけに ADMIN が残った者を、非公開チームの宛先情報へ通さない。
     */
    private void requireWithinTeamContentCap(Long teamId) {
        if (scopeContentAccessGate.isBeyondTeamContentCap(SecurityUtils.getCurrentUserId(), teamId, "TEAM")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
