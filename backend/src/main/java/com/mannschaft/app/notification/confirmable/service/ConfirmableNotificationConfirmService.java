package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.entity.ConfirmedVia;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.event.ConfirmableNotificationConfirmedEvent;
import com.mannschaft.app.notification.confirmable.event.ConfirmableReminderResendEvent;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.stream.Collectors;

/**
 * F04.9 確認通知の確認・キャンセル・リマインド再送を担当するサービス。
 *
 * <p>ファサード {@link ConfirmableNotificationService} から委譲される確認系処理を実装する。</p>
 *
 * <p><b>CMP-260920-1040（軍議第8版確定稿 §8.2・§9.2・§9.3・§10・§11.1）</b>: 親行を扱うすべての操作は、
 * そのトランザクションで最初に親を読む操作を {@code findByIdForUpdate} にする（ロック順序は
 * 「親の行 → 受信者の行」）。完了判定は受信者を全件読み込む COUNT/List 走査ではなく、ロックした
 * 親行の {@code unconfirmedCount} カウンタだけで行う（confirm 1回あたりのクエリ数が受信者数に
 * 比例しないようにする・AC-42）。confirm と confirmByToken は本質的に同じ判定ロジックを共有する
 * （private {@link #doConfirm} に集約・§9.3）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfirmableNotificationConfirmService {

    private final ConfirmableNotificationRepository notificationRepository;
    private final ConfirmableNotificationRecipientRepository recipientRepository;
    private final UserRepository userRepository;
    private final ApplicationEventPublisher eventPublisher;
    /** CMP-261002-1602 AC1-3: 確認時に本人宛ての通知の行を既読にする（同じ notification ドメイン・同じ TX）。 */
    private final NotificationRepository appNotificationRepository;

    /** 配信・リマインドで受信者へ作る通知の行のソース種別（ConfirmableFanoutChunkSink 等と同じ値）。 */
    static final String APP_NOTIFICATION_SOURCE_TYPE = "CONFIRMABLE_NOTIFICATION";

    /**
     * 確認したら既読にする、受信者宛ての通知の種別（配信・同期送信・ペナルティ適用の同期送信・
     * 手動リマインド・自動リマインド 1/2 回目）。
     * 送信者向けの未確認アラート（CONFIRMABLE_NOTIFICATION_SENDER_ALERT）は送信者への別の知らせなので含めない。
     */
    static final List<String> RECIPIENT_NOTIFICATION_TYPES = List.of(
            "CONFIRMABLE_NOTIFICATION",
            "RECRUITMENT_PENALTY_APPLIED",
            "CONFIRMABLE_NOTIFICATION_REMINDER",
            "CONFIRMABLE_NOTIFICATION_REMINDER_1",
            "CONFIRMABLE_NOTIFICATION_REMINDER_2");

    /**
     * 認証済みユーザーがアプリ内から確認通知を確認する。
     *
     * <p><b>CMP-260923-0954 W3b（存在オラクルの封鎖）</b>: 通知の実在・状態を受信者以外へ漏らさないため、
     * 次の順序で処理する。</p>
     * <ol>
     *   <li>受信者行をロックなしで特定する（呼び出しユーザー自身の、除外されていない行のみ）。
     *       通知が不在・非受信者・除外済みのいずれも {@code NOT_FOUND} に畳み、この時点で拒否する
     *       （拒否経路では {@code FOR UPDATE} を1本も発行しない。通知の状態も見ない）。</li>
     *   <li>親（通知）の行を {@code FOR UPDATE}（§11.1・ロック順序は親 → 受信者）。</li>
     *   <li>受信者の行を {@code FOR UPDATE} して読み直す（ロック取得前の読み取りは使い回さない）。</li>
     *   <li>状態判定（ACTIVE 以外は {@code ALREADY_CANCELLED}、確認済みは {@code ALREADY_CONFIRMED}）。
     *       ここへ到達できるのは受信者本人だけなので、状態を見せてよい。</li>
     * </ol>
     *
     * <p>パスの teamId / orgId は見ない（受信者本人の自己スコープ EP。殿の判断6）。</p>
     *
     * @param notificationId 確認通知ID
     * @param userId         確認するユーザーID
     */
    @Transactional
    public void confirm(Long notificationId, Long userId) {
        // 手順1: 受信者行をロックなしで特定する（存在確認だけ。エンティティは読み込まない）。
        if (!recipientRepository.existsByConfirmableNotificationIdAndUserIdAndExcludedAtIsNull(
                notificationId, userId)) {
            throw new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND);
        }

        // 手順2: 親の行を FOR UPDATE（ロック順序は 親 → 受信者）。
        ConfirmableNotificationEntity notification = notificationRepository.findByIdForUpdate(notificationId)
                .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));

        // 手順3: 受信者の行を FOR UPDATE して読み直す（手順1からロック取得までの間の除外・削除に備える）。
        ConfirmableNotificationRecipientEntity recipient =
                recipientRepository.findByNotificationIdAndUserIdForUpdate(notificationId, userId)
                        .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));
        if (recipient.isExcluded()) {
            throw new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND);
        }

        // 手順4: 状態判定は認可（受信者本人であること）の後。
        if (!notification.isActive()) {
            throw new BusinessException(ConfirmableNotificationErrorCode.ALREADY_CANCELLED);
        }

        doConfirm(notification, recipient, ConfirmedVia.APP);

        log.info("確認通知確認（APP）: notificationId={}, userId={}", notificationId, userId);

        eventPublisher.publishEvent(new ConfirmableNotificationConfirmedEvent(
                notificationId, userId, recipient.getConfirmedAt()));
    }

    /**
     * トークンURL経由で確認通知を確認する（認証不要）。
     *
     * <p>軍議第8版確定稿 §10.1 confirmByToken の手順:
     * <ol>
     *   <li>トークンから notification_id を引く（不変列のみ・通常の SELECT でよい）</li>
     *   <li>親の行を FOR UPDATE でロックする</li>
     *   <li>受信者の行をトークンで FOR UPDATE して読み直す</li>
     *   <li>確認済みにし、カウンタを減らす</li>
     *   <li>完了を判定する</li>
     * </ol>
     * ロック順序は「親の行 → 受信者の行」で §9.2 の規約と揃える。</p>
     *
     * @param confirmToken 確認トークン（UUID文字列）
     */
    @Transactional
    public void confirmByToken(String confirmToken) {
        // 手順1: トークンから notification_id を引く（不変列のみ）。
        ConfirmableNotificationRecipientEntity unlockedRecipient =
                recipientRepository.findByConfirmToken(confirmToken)
                        .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.INVALID_TOKEN));
        Long notificationId = unlockedRecipient.getConfirmableNotification().getId();

        // 手順2: 親の行を FOR UPDATE でロックする。
        ConfirmableNotificationEntity notification = notificationRepository.findByIdForUpdate(notificationId)
                .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));

        if (!notification.isActive()) {
            throw new BusinessException(ConfirmableNotificationErrorCode.ALREADY_CANCELLED);
        }

        // 手順3: 受信者の行をトークンで FOR UPDATE して読み直す（ロック取得前の読み取りは使い回さない）。
        ConfirmableNotificationRecipientEntity recipient =
                recipientRepository.findByConfirmTokenForUpdate(confirmToken)
                        .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.INVALID_TOKEN));

        doConfirm(notification, recipient, ConfirmedVia.TOKEN);

        log.info("確認通知確認（TOKEN）: notificationId={}, userId={}",
                notification.getId(), recipient.getUser().getId());

        eventPublisher.publishEvent(new ConfirmableNotificationConfirmedEvent(
                notification.getId(),
                recipient.getUser().getId(),
                recipient.getConfirmedAt()));
    }

    /**
     * confirm / confirmByToken 共通の確認処理（§9.3）。
     *
     * <p>手順4〜5に相当: 除外・二重確認チェック → 確認記録 → unconfirmed_count 減算 →
     * 配信中（delivery_status != DELIVERED）は完了判定を保留する（§8.2）。</p>
     */
    private void doConfirm(ConfirmableNotificationEntity notification,
            ConfirmableNotificationRecipientEntity recipient, ConfirmedVia via) {
        if (recipient.isExcluded()) {
            throw new BusinessException(via == ConfirmedVia.TOKEN
                    ? ConfirmableNotificationErrorCode.INVALID_TOKEN
                    : ConfirmableNotificationErrorCode.NOT_FOUND);
        }
        if (Boolean.TRUE.equals(recipient.getIsConfirmed())) {
            throw new BusinessException(ConfirmableNotificationErrorCode.ALREADY_CONFIRMED);
        }

        recipient.confirm(via);
        recipientRepository.save(recipient);

        // §10.1: カウンタはロックした親行に対してのみ更新する。
        notification.decrementUnconfirmedCount();

        // §8.2: 配信が終わる（DELIVERED）まで完了判定を保留する。
        if (notification.isReadyToComplete()) {
            notification.complete();
            log.info("確認通知完了（全員確認）: notificationId={}", notification.getId());
        }
        notificationRepository.save(notification);

        // CMP-261002-1602 AC1-3: 配信・リマインドで本人に届いた通知の行を既読にし、インボックスのカードが
        // 未読のまま残らないようにする。notifications は同じ notification ドメインのため、確認と同じ TX で
        // 原子的に更新する（確認が巻き戻れば既読化も巻き戻る）。
        int read = appNotificationRepository.markAsReadByUserIdAndSource(
                recipient.getUser().getId(), APP_NOTIFICATION_SOURCE_TYPE, notification.getId(),
                RECIPIENT_NOTIFICATION_TYPES);
        log.debug("確認通知の通知行を既読化: notificationId={}, count={}", notification.getId(), read);
    }

    /**
     * 確認通知をキャンセルする（ADMIN操作）。
     *
     * <p>§10.2: 親の行を FOR UPDATE でロックしてから status を読み直し、ACTIVE のときだけ遷移させる
     * （§9.2 の finish 等と同じロック順序に統一。AC-45・AC-64・AC-66）。</p>
     *
     * @param notificationId    確認通知ID
     * @param cancelledByUserId キャンセル実行者のユーザーID
     */
    @Transactional
    public void cancel(Long notificationId, Long cancelledByUserId) {
        ConfirmableNotificationEntity notification = notificationRepository.findByIdForUpdate(notificationId)
                .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));

        // ロック取得後に再判定する。ACTIVE 以外（CANCELLED / COMPLETED / EXPIRED）はすべて拒否。
        if (!notification.isActive()) {
            throw new BusinessException(ConfirmableNotificationErrorCode.ALREADY_CANCELLED);
        }

        UserEntity cancelledBy = userRepository.findById(cancelledByUserId).orElse(null);
        notification.cancel(cancelledBy);
        notificationRepository.save(notification);

        log.info("確認通知キャンセル: notificationId={}, cancelledByUserId={}",
                notificationId, cancelledByUserId);
    }

    /**
     * 手動リマインドを再送する（ADMIN操作）。
     *
     * <p>ACTIVE 状態の通知に対して、未確認の受信者全員にリマインドを再送する。</p>
     *
     * @param notificationId 確認通知ID
     */
    @Transactional
    public void resendReminder(Long notificationId) {
        ConfirmableNotificationEntity notification = notificationRepository.findById(notificationId)
                .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));

        if (!notification.isActive()) {
            throw new BusinessException(ConfirmableNotificationErrorCode.ALREADY_CANCELLED);
        }

        // 未確認かつ除外されていない受信者を取得
        List<ConfirmableNotificationRecipientEntity> unconfirmedRecipients =
                recipientRepository.findActiveUnconfirmedByNotificationId(notificationId);

        if (unconfirmedRecipients.isEmpty()) {
            log.info("手動リマインド再送: 未確認受信者なし notificationId={}", notificationId);
            return;
        }

        // 未確認受信者のユーザーIDを収集
        List<Long> targetUserIds = unconfirmedRecipients.stream()
                .map(r -> r.getUser().getId())
                .collect(Collectors.toList());

        // Issue #2997 G4-b: 通知の配送は業務TXの外へ出す。ここでは受信者IDのスナップショットを載せたイベントを
        // publish するだけにし、AFTER_COMMIT + @Async("event-pool") の
        // ConfirmableReminderResendNotificationListener が受信者ごとに sendOne（REQUIRES_NEW）で配送する。
        // 業務TXがロールバックすれば通知は出ず、通知側の失敗がこのTX（HTTP 204）へ波及しない。
        // HTTP 204 は「再送を受け付けた」の意味（配送完了は保証しない）。
        eventPublisher.publishEvent(new ConfirmableReminderResendEvent(notificationId, targetUserIds));

        log.info("手動リマインド再送受付: notificationId={}, targetCount={}", notificationId, targetUserIds.size());
    }
}
