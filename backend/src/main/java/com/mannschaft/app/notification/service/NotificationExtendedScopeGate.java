package com.mannschaft.app.notification.service;

import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * 通知・確認通知の ID（またはトークン）から所属スコープ種別を引き、先行リリースの閉鎖中に範囲外スコープ（委員会）なら
 * 403 {@code FEATURE_GATE_001} にするための、notification ドメインの読み取り専用の窓口（戦役 CMP-261201-2347 陣 A3-5b）。
 *
 * <p>受信箱（inbox ドメイン）は通知の実体・Repository を直接読まず、本クラスの公開メソッド（ID とスコープ種別の名前だけを返す）
 * 経由で判定する（ドメイン間は ID 参照＋サービス経由）。判定そのものは {@link ExtendedScopeTypeGuard}。</p>
 *
 * <p>どのメソッドも「本人に見えるもの」だけを返す・判定する。本人に見えない（他人宛・除外・不在・無効トークン）なら空・何もしない
 * （呼び出し側の従来の不在応答に任せ、実在を漏らさない）。</p>
 */
@Component
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class NotificationExtendedScopeGate {

    private final NotificationRepository notificationRepository;
    private final ConfirmableNotificationRecipientRepository recipientRepository;
    private final ExtendedScopeTypeGuard extendedScopeTypeGuard;

    /**
     * 本人宛ての通知のスコープ種別の名前。他人宛・不在は空。
     *
     * @param userId         本人のユーザー ID
     * @param notificationId 通知 ID
     * @return スコープ種別の名前（例: {@code "COMMITTEE"}）
     */
    public Optional<String> ownNotificationScopeType(Long userId, Long notificationId) {
        return notificationRepository.findByIdAndUserId(notificationId, userId)
                .map(n -> n.getScopeType() == null ? null : n.getScopeType().name());
    }

    /**
     * 本人の（除外されていない）確認通知の受信者行から、親の確認通知のスコープ種別の名前。本人の行でない・不在は空。
     *
     * @param userId      本人のユーザー ID
     * @param recipientId 受信者行 ID（受信箱の CONFIRMABLE の sourceId）
     * @return スコープ種別の名前
     */
    public Optional<String> ownConfirmableRecipientScopeType(Long userId, Long recipientId) {
        return recipientRepository.findById(recipientId)
                .filter(r -> r.getExcludedAt() == null)
                .filter(r -> userId.equals(r.getRecipientUserId()))
                .map(r -> r.getConfirmableNotification().getScopeType().name());
    }

    /**
     * 有効な確認トークンの持ち主（見える人）にだけ、閉鎖中の範囲外スコープ（委員会）は 403 {@code FEATURE_GATE_001} を投げる。
     * 無効なトークンは何もしない（確認処理の従来の 400 に任せる）。
     * 取消・除外済みの受信者のトークンでも、行が残っていて委員会なら 403 にする（閉鎖中は確認処理へ進ませないことを優先し、
     * 取消・除外の判定より前に問う。トークンを持つ本人には委員会の存在は既知なので漏洩にならない）。
     *
     * @param confirmToken 確認トークン
     */
    public void requireConfirmTokenInScope(String confirmToken) {
        if (!extendedScopeTypeGuard.shouldExcludeOutOfScope()) {
            return;
        }
        recipientRepository.findGateViewByConfirmToken(confirmToken)
                .ifPresent(view -> extendedScopeTypeGuard.requireInScope(view.getScopeType()));
    }
}
