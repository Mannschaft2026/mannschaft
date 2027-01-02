package com.mannschaft.app.auth.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.event.MaintenanceModeChangedEvent;
import com.mannschaft.app.admin.event.MaintenanceScheduledEvent;
import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.event.BulletinReplyRemovedByModeratorEvent;
import com.mannschaft.app.circulation.event.CirculationExportGeneratedEvent;
import com.mannschaft.app.circulation.event.CirculationExportRequestedEvent;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.event.RecruitmentNoShowWaiverAuditRequestedEvent;
import com.mannschaft.app.member.event.MemberSubtabVisibilityUpdatedEvent;
import com.mannschaft.app.template.event.ScopeFeatureDisplayPolicyUpdatedEvent;
import com.mannschaft.app.loyalty.LoyaltyCommittedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 監査ログイベントリスナー。
 * 全認証・アカウント関連イベントをAuditLogServiceに配線する。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditLogEventListener {

    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    /** 募集の免除原本が確定した後、操作UUIDと公開結果を中央監査に投影する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "確定済みの募集免除の監査証跡は募集機能の稼働状態にかかわらず記録する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleRecruitmentNoShowWaived(RecruitmentNoShowWaiverAuditRequestedEvent event)
            throws JsonProcessingException {
        String metadata = objectMapper.writeValueAsString(Map.of(
                "operationId", event.operationId().toString(),
                "selectedCount", event.selectedCount(),
                "outcome", event.outcome().name()));
        auditLogService.recordSync(AuditEventType.RECRUITMENT_NO_SHOW_WAIVED.name(),
                event.actorUserId(), event.targetUserId(),
                event.scopeType() == RecruitmentScopeType.TEAM ? event.scopeId() : null,
                event.scopeType() == RecruitmentScopeType.ORGANIZATION ? event.scopeId() : null,
                null, null, null, metadata,
                LocalDateTime.ofInstant(event.createdAt(), UserZoneLocalDateTimeParser.SERVER_ZONE));
    }

    /** 他者の返信削除が確定した後、監査証跡を既存の中央監査へ投影する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "確定した他者返信の削除は掲示板の稼働状態にかかわらず監査証跡に残す")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleBulletinReplyRemovedByModerator(BulletinReplyRemovedByModeratorEvent event) {
        auditLogService.recordSync(AuditEventType.BULLETIN_REPLY_DELETED.name(),
                event.actorUserId(), event.ownerUserId(),
                event.scopeType() == ScopeType.TEAM ? event.scopeId() : null,
                event.scopeType() == ScopeType.ORGANIZATION ? event.scopeId() : null,
                null, null, null,
                BulletinReplyRemovedByModeratorEvent.auditMetadata(
                        event.scopeType(), event.scopeId(), event.replyId(), event.ownerUserId()));
    }

    // ─────────────────────────────────────────────
    // AUTH
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleLoginSuccess(LoginSuccessEvent event) {
        auditLogService.recordSync(
            AuditEventType.LOGIN_SUCCESS.name(),
            event.getUserId(),
            null,
            null,
            null,
            event.getIpAddress(),
            event.getUserAgent(),
            event.getSessionHash(),
            loginSuccessMetadata(event)
        );
    }

    /**
     * LOGIN_SUCCESS の metadata（入口方式 {@code method}・2FA 実施有無 {@code mfa}・使用要素 {@code mfa_factor}。
     * 2FA を経ないログインは {@code mfa_factor} を載せない。CMP-261012-0911 判断②）。
     */
    private String loginSuccessMetadata(LoginSuccessEvent event) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        if (event.getMethod() != null) {
            metadata.put("method", event.getMethod());
        }
        metadata.put("mfa", event.getMfaFactor() != null);
        if (event.getMfaFactor() != null) {
            metadata.put("mfa_factor", event.getMfaFactor());
        }
        return toJson(metadata);
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleLoginFailed(LoginFailedEvent event) {
        auditLogService.recordSync(
            AuditEventType.LOGIN_FAILED.name(),
            null,
            null,
            null,
            null,
            event.getIpAddress(),
            event.getUserAgent(),
            null,
            toJson(Map.of("reason", event.getReason()))
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleLogout(LogoutEvent event) {
        AuditEventType type;
        String metadata = null;
        if (event.getLogoutType() == LogoutEvent.LogoutType.ALL_SESSIONS) {
            type = AuditEventType.LOGOUT_ALL_SESSIONS;
        } else {
            type = AuditEventType.LOGOUT_SESSION;
            if (event.getSessionId() != null) {
                metadata = toJson(Map.of("session_id", event.getSessionId()));
            }
        }
        auditLogService.recordSync(
            type.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            event.getSessionHash(),
            metadata
        );
    }

    // ─────────────────────────────────────────────
    // ACCOUNT
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleUserRegistered(UserRegisteredEvent event) {
        auditLogService.recordSync(
            AuditEventType.USER_REGISTERED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            null,
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleEmailVerified(EmailVerifiedEvent event) {
        auditLogService.recordSync(
            AuditEventType.EMAIL_VERIFIED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            null,
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handlePasswordResetRequested(PasswordResetRequestedEvent event) {
        auditLogService.recordSync(
            AuditEventType.PASSWORD_RESET_REQUESTED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            null,
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handlePasswordResetCompleted(PasswordResetCompletedEvent event) {
        auditLogService.recordSync(
            AuditEventType.PASSWORD_RESET_COMPLETED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            null,
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handlePasswordChanged(PasswordChangedEvent event) {
        auditLogService.recordSync(
            AuditEventType.PASSWORD_CHANGED.name(),
            event.getUserId(),
            null,
            null,
            null,
            event.getIpAddress(),
            null,
            SecurityUtils.getCurrentSessionHash(),
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleEmailChangeRequested(EmailChangeRequestedEvent event) {
        auditLogService.recordSync(
            AuditEventType.EMAIL_CHANGE_REQUESTED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            toJson(Map.of("new_email", event.getNewEmail()))
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleEmailChanged(EmailChangedEvent event) {
        auditLogService.recordSync(
            AuditEventType.EMAIL_CHANGED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            toJson(Map.of("old_email", event.getOldEmail(), "new_email", event.getNewEmail()))
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleWithdrawalRequested(WithdrawalRequestedEvent event) {
        auditLogService.recordSync(
            AuditEventType.WITHDRAWAL_REQUESTED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleWithdrawalCancelled(WithdrawalCancelledEvent event) {
        auditLogService.recordSync(
            AuditEventType.WITHDRAWAL_CANCELLED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleAccountLocked(AccountLockedEvent event) {
        auditLogService.recordSync(
            AuditEventType.ACCOUNT_LOCKED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            null,
            toJson(Map.of(
                "reason", event.getReason(),
                "unlock_at", event.getUnlockAt().toString()
            ))
        );
    }

    // ─────────────────────────────────────────────
    // OAUTH
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleOAuthLinked(OAuthLinkedEvent event) {
        auditLogService.recordSync(
            AuditEventType.OAUTH_LINKED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            toJson(Map.of("provider", event.getProvider()))
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleOAuthUnlinked(OAuthUnlinkedEvent event) {
        auditLogService.recordSync(
            AuditEventType.OAUTH_UNLINKED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            toJson(Map.of("provider", event.getProvider()))
        );
    }

    // ─────────────────────────────────────────────
    // MFA
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMfaEnabled(MfaEnabledEvent event) {
        auditLogService.recordSync(
            AuditEventType.MFA_ENABLED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            mfaMetadata(event.getMethod(), null)
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMfaDisabled(MfaDisabledEvent event) {
        auditLogService.recordSync(
            AuditEventType.MFA_DISABLED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            mfaMetadata(event.getMethod(), event.getReason())
        );
    }

    /**
     * CMP-261012-0910 AC-12/AC-35: ログイン時のバックアップコード使用。残数を metadata に残す（平文コードは持たない）。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMfaBackupCodeUsed(MfaBackupCodeUsedEvent event) {
        // ログイン完了直前（セッション確立前）のため session_hash は null のまま
        auditLogService.recordSync(
            AuditEventType.MFA_BACKUP_CODE_USED.name(),
            event.getUserId(),
            null,
            null,
            null,
            event.getIpAddress(),
            event.getUserAgent(),
            null,
            toJson(Map.of("backupCodesRemaining", event.getBackupCodesRemaining()))
        );
    }

    /** MFA 監査の metadata（{@code method} / {@code reason}。null の項目は載せない。AC-35）。 */
    private String mfaMetadata(com.mannschaft.app.auth.TwoFactorMethod method, String reason) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        if (method != null) {
            metadata.put("method", method.name());
        }
        if (reason != null) {
            metadata.put("reason", reason);
        }
        return metadata.isEmpty() ? null : toJson(metadata);
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMfaRecoveryRequested(MfaRecoveryRequestedEvent event) {
        // 未認証フロー（MFA リカバリーはセッション外で発生）: session_hash は null のまま
        auditLogService.recordSync(
            AuditEventType.MFA_RECOVERY_REQUESTED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            null,
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMfaBackupCodesRegenerated(MfaBackupCodesRegeneratedEvent event) {
        auditLogService.recordSync(
            AuditEventType.MFA_BACKUP_CODES_REGENERATED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMfaRecoveryCompleted(MfaRecoveryCompletedEvent event) {
        // 未認証フロー（MFA リカバリー完了はセッション確立前）: session_hash は null のまま
        auditLogService.recordSync(
            AuditEventType.MFA_RECOVERY_COMPLETED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            null,
            null
        );
    }

    // ─────────────────────────────────────────────
    // WEBAUTHN
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleWebAuthnRegistered(WebAuthnRegisteredEvent event) {
        auditLogService.recordSync(
            AuditEventType.WEBAUTHN_CREDENTIAL_REGISTERED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            toJson(Map.of("device_name", event.getDeviceName() != null ? event.getDeviceName() : ""))
        );
    }

    // ─────────────────────────────────────────────
    // ADMIN_ACTION
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleAccountUnlocked(AccountUnlockedEvent event) {
        auditLogService.recordSync(
            AuditEventType.ACCOUNT_UNLOCKED.name(),
            event.getAdminId(),
            event.getTargetUserId(),
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            toJson(Map.of("reason", "ADMIN_ACTION"))
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleUserFrozen(UserFrozenEvent event) {
        auditLogService.recordSync(
            AuditEventType.USER_FROZEN.name(),
            event.getAdminId(),
            event.getTargetUserId(),
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            toJson(Map.of("reason", event.getReason()))
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleUserUnfrozen(UserUnfrozenEvent event) {
        auditLogService.recordSync(
            AuditEventType.USER_UNFROZEN.name(),
            event.getAdminId(),
            event.getTargetUserId(),
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            null
        );
    }

    // ─────────────────────────────────────────────
    // ヘルパー
    // ─────────────────────────────────────────────

    private String toJson(Map<String, Object> map) {
        try {
            return objectMapper.writeValueAsString(map);
        } catch (Exception e) {
            log.warn("監査ログmetadata JSON化失敗: {}", e.getMessage());
            return null;
        }
    }

    // ─────────────────────────────────────────────
    // WEBAUTHN (追加分)
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleWebAuthnLogin(WebAuthnLoginEvent event) {
        auditLogService.recordSync(
            AuditEventType.WEBAUTHN_LOGIN.name(),
            event.getUserId(),
            null,
            null,
            null,
            event.getIpAddress(),
            event.getUserAgent(),
            SecurityUtils.getCurrentSessionHash(),
            event.getCredentialId() != null
                ? toJson(Map.of("credential_id", event.getCredentialId()))
                : null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleWebAuthnLoginFailed(WebAuthnLoginFailedEvent event) {
        auditLogService.recordSync(
            AuditEventType.WEBAUTHN_LOGIN_FAILED.name(),
            event.getUserId(),
            null,
            null,
            null,
            event.getIpAddress(),
            event.getUserAgent(),
            null,
            event.getCredentialId() != null
                ? toJson(Map.of("credential_id", event.getCredentialId()))
                : null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleWebAuthnCredentialRemoved(WebAuthnCredentialRemovedEvent event) {
        auditLogService.recordSync(
            AuditEventType.WEBAUTHN_CREDENTIAL_REMOVED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            event.getCredentialId() != null
                ? toJson(Map.of("credential_id", event.getCredentialId()))
                : null
        );
    }

    /**
     * 再認証の成功（CMP-261021-1338 B7）。method は PASSKEY / PASSWORD / PASSWORD_AND_SECOND_FACTOR / SECOND_FACTOR / EMAIL_OTP。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleReauthenticationSucceeded(ReauthenticationSucceededEvent event) {
        recordReauthentication(AuditEventType.REAUTH_SUCCEEDED, event.getUserId(),
                event.getPurpose(), event.getMethod());
    }

    /**
     * 再認証の失敗（CMP-261021-1338 B7）。失敗は {@code BusinessException} で応答し業務 TX がロールバックされるため、
     * AFTER_COMMIT では発火しない。AFTER_COMPLETION（コミット・ロールバックの両方）で受けて監査を残す。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMPLETION, fallbackExecution = true)
    public void handleReauthenticationFailed(ReauthenticationFailedEvent event) {
        recordReauthentication(AuditEventType.REAUTH_FAILED, event.getUserId(),
                event.getPurpose(), event.getMethod());
    }

    private void recordReauthentication(AuditEventType type, Long userId,
                                        com.mannschaft.app.auth.ReauthPurpose purpose,
                                        com.mannschaft.app.auth.PasskeyManageReauthMethod method) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("purpose", purpose == null ? null : purpose.name());
        metadata.put("method", method == null ? null : method.name());
        auditLogService.recordSync(type.name(), userId, null, null, null, null, null, null, toJson(metadata));
    }

    // ─────────────────────────────────────────────
    // TOKEN / DEVICE (追加分)
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleTokenReuseDetected(TokenReuseDetectedEvent event) {
        auditLogService.recordSync(
            AuditEventType.TOKEN_REUSE_DETECTED.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            null,
            event.getTokenId() != null
                ? toJson(Map.of("token_id", event.getTokenId()))
                : null
        );
    }

    /**
     * CMP-260917-1352 Phase 3: grace window 超過の後継有りトークン再提示を同一端末の再試行と判定して
     * 救済した（全デバイス無効化はしていない）ことを監査ログへ記録する。
     *
     * <p>{@link #handleTokenReuseDetected}（真リプレイ検出・全デバイス無効化）とは別イベント・別
     * {@link com.mannschaft.app.auth.AuditEventType} で記録する。同一種別に混ぜると監視側で
     * 「本物の盗難検知」と区別できなくなり誤報が増え、感度低下（狼少年化）を招くため意図的に分けている。</p>
     *
     * <p>救済は日常的に起こり得る操作（クライアント側タイムアウトからの正当な自動リトライ）であるため、
     * ここでは {@code log.warn} 等の高い警告レベルは使わない（呼び出し元 {@code AuthTokenRotationService}
     * 側で既に {@code log.info} 相当）。本ハンドラも監査記録という「事実の保存」に徹し、
     * アラート的な扱いはしない（過検知で本物のアラートへの感度を下げないため）。</p>
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleTokenReplaySameDeviceRescued(TokenReplaySameDeviceRescuedEvent event) {
        auditLogService.recordSync(
            AuditEventType.TOKEN_REPLAY_RESCUED_SAME_DEVICE.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            null,
            toJson(Map.of(
                "stale_token_id", event.getStaleTokenId() != null ? event.getStaleTokenId() : "",
                "rescued_from_token_id", event.getRescuedFromTokenId() != null ? event.getRescuedFromTokenId() : ""
            ))
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleDeviceFingerprintMismatch(DeviceFingerprintMismatchEvent event) {
        auditLogService.recordSync(
            AuditEventType.DEVICE_FINGERPRINT_MISMATCH.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            event.getTokenId() != null
                ? toJson(Map.of("token_id", event.getTokenId()))
                : null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleNewDeviceLogin(NewDeviceLoginEvent event) {
        auditLogService.recordSync(
            AuditEventType.NEW_DEVICE_LOGIN.name(),
            event.getUserId(),
            null,
            null,
            null,
            event.getIpAddress(),
            null,
            SecurityUtils.getCurrentSessionHash(),
            toJson(Map.of(
                "device_fingerprint", event.getDeviceFingerprint() != null ? event.getDeviceFingerprint() : "",
                "device_name", event.getDeviceName() != null ? event.getDeviceName() : ""
            ))
        );
    }

    // ─────────────────────────────────────────────
    // ACCOUNT (追加分)
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handlePasswordSetup(PasswordSetupEvent event) {
        auditLogService.recordSync(
            AuditEventType.PASSWORD_SETUP.name(),
            event.getUserId(),
            null,
            null,
            null,
            null,
            null,
            SecurityUtils.getCurrentSessionHash(),
            null
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleOAuthUserRegistered(OAuthUserRegisteredEvent event) {
        auditLogService.recordSync(
            AuditEventType.OAUTH_USER_REGISTERED.name(),
            event.getUserId(),
            null,
            null,
            null,
            event.getIpAddress(),
            event.getUserAgent(),
            null,
            event.getProvider() != null
                ? toJson(Map.of("provider", event.getProvider()))
                : null
        );
    }

    // ─────────────────────────────────────────────
    // OAUTH (追加分)
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleOAuthLinkRequested(OAuthLinkRequestedEvent event) {
        auditLogService.recordSync(
            AuditEventType.OAUTH_LINK_REQUESTED.name(),
            event.getUserId(),
            null,
            null,
            null,
            event.getIpAddress(),
            event.getUserAgent(),
            null,
            event.getProvider() != null
                ? toJson(Map.of("provider", event.getProvider()))
                : null
        );
    }

    // ─────────────────────────────────────────────
    // CIRCULATION (F05.2 Phase 11 4-C)
    // ─────────────────────────────────────────────

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleCirculationExportRequested(CirculationExportRequestedEvent event) {
        auditLogService.recordSync(
            AuditEventType.CIRCULATION_EXPORT_REQUESTED.name(),
            event.getActorId(),
            null,
            event.getTeamId(),
            event.getOrganizationId(),
            null,
            null,
            null,
            toJson(Map.of("documentId", event.getDocumentId()))
        );
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleCirculationExportGenerated(CirculationExportGeneratedEvent event) {
        auditLogService.recordSync(
            AuditEventType.CIRCULATION_EXPORT_GENERATED.name(),
            event.getActorId(),
            null,
            event.getTeamId(),
            event.getOrganizationId(),
            null,
            null,
            null,
            toJson(Map.of("documentId", event.getDocumentId()))
        );
    }

    // ─────────────────────────────────────────────
    // MEMBER (F06.6 サブタブ可視性設定。PR #3387 D-3T 根治)
    // ─────────────────────────────────────────────

    /**
     * サブタブ可視性設定の更新を監査ログに記録する。
     *
     * <p>member の書き込み TX のコミット後にだけ動く（ロールバックすれば記録しない）。metadata は member 側で
     * 組み立て済みの文字列をそのまま記録する。本メソッドはすでに event-pool のスレッド上で動くので、
     * 非同期版 {@code record} ではなく同期版 {@code recordSync} を呼ぶ（同じ event-pool への二重投入を避け、
     * 非同期の境界を1段にする）。</p>
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると認証・アカウント操作の監査記録が欠落する。イベントは再生されないため停止期間の監査証跡は恒久的に失われる")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMemberSubtabVisibilityUpdated(MemberSubtabVisibilityUpdatedEvent event) {
        auditLogService.recordSync(
            MemberSubtabVisibilityUpdatedEvent.AUDIT_EVENT_TYPE,
            event.getActorUserId(),
            null,
            event.getTeamId(),
            event.getOrganizationId(),
            null,
            null,
            null,
            event.getMetadataJson()
        );
    }

    /** 一般機能の表示設定保存に成功したcommitだけを既存監査基盤へ記録する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると確定済み表示設定変更の監査証跡が恒久的に欠落する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleScopeFeatureDisplayPolicyUpdated(ScopeFeatureDisplayPolicyUpdatedEvent event) {
        auditLogService.recordSync(ScopeFeatureDisplayPolicyUpdatedEvent.AUDIT_EVENT_TYPE,
                event.getActorUserId(), null, event.getTeamId(), event.getOrganizationId(),
                null, null, null, event.getMetadataJson());
    }

    /** ポイントの初回commitだけを監査へ接続する。秘密や表示名はmetadataへ含めない。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると確定済みポイント操作の監査証跡が恒久的に欠落する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleLoyaltyCommitted(LoyaltyCommittedEvent event) {
        var metadata = new java.util.LinkedHashMap<String, Object>();
        metadata.put("operation", event.operation().name());
        if (event.transactionId() != null) metadata.put("transactionId", event.transactionId());
        if (event.requestId() != null) metadata.put("requestId", event.requestId());
        auditLogService.recordSync(LoyaltyCommittedEvent.AUDIT_EVENT_TYPE, event.actorUserId(),
                event.targetUserId(), event.teamId(), null, null, null, null, toJson(metadata));
    }

    /** 稼働モードの切替を、確定した後に旧モード・新モード・実行者付きで記録する。自動切替の実行者は無い。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると全利用者へ影響する稼働モード切替の監査証跡が恒久的に欠落する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMaintenanceModeChanged(MaintenanceModeChangedEvent event) {
        auditLogService.recordSync(AuditEventType.MAINTENANCE_MODE_CHANGED.name(), event.actorUserId(),
                null, null, null, null, null, null,
                toJson(Map.of("from", event.from().name(), "to", event.to().name())));
    }

    /** メンテナンス予定の登録を、確定した後に登録した運営者付きで記録する。題名と本文は残さない。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると全利用者へ影響するメンテナンス予定の登録の監査証跡が恒久的に欠落する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMaintenanceScheduled(MaintenanceScheduledEvent event) {
        auditLogService.recordSync(AuditEventType.MAINTENANCE_SCHEDULED.name(), event.actorUserId(),
                null, null, null, null, null, null,
                toJson(Map.of("scheduleId", event.scheduleId(), "mode", event.mode().name(),
                        "startsAt", event.startsAt().toString(), "endsAt", event.endsAt().toString())));
    }
}
