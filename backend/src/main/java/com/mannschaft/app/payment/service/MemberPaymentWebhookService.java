package com.mannschaft.app.payment.service;

import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;

/** 所有判定を終えた、会員費の Stripe Webhook を会員費のトランザクションで反映する。 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class MemberPaymentWebhookService {
    private final MemberPaymentRepository memberPaymentRepository;
    private final PaymentItemService paymentItemService;
    @Qualifier("wallClock")
    private final Clock wallClock;
    private final com.mannschaft.app.tournament.fee.TournamentTeamFeeAttemptRepository teamAttempts;

    /**
     * checkout.session.completed を処理する。
     *
     * <p>Billing と通知クレジットの専用イベントは振り分け済みなので、通常の会員費支払いを処理する。</p>
     */
    void handleCheckoutCompleted(StripePaymentProvider.WebhookEventInfo event) {
        if (event.memberPaymentId() == null) {
            log.warn("memberPaymentId が metadata に含まれていません");
            return;
        }

        Long memberPaymentId = Long.parseLong(event.memberPaymentId());
        MemberPaymentEntity payment = memberPaymentRepository.findByIdForUpdate(memberPaymentId).orElse(null);
        if (payment == null) {
            log.warn("支払い記録が見つかりません: memberPaymentId={}", memberPaymentId);
            return;
        }

        if (event.paymentDetails() != null) {
            requireMatchingTeamCheckout(event, payment);
            // Checkout の非同期決済は completed 時点で未入金の場合がある。
            if (!"paid".equalsIgnoreCase(event.paymentDetails().status())) return;
            if (payment.getStatus() != PaymentStatus.PENDING && payment.getStatus() != PaymentStatus.PAID) return;
        }

        // 冪等処理: PAID 済みはスキップ
        if (payment.getStatus() == PaymentStatus.PAID) {
            log.info("既に PAID 済み。スキップします: memberPaymentId={}", memberPaymentId);
            return;
        }

        PaymentItemEntity paymentItem = paymentItemService.findByIdOrThrow(payment.getPaymentItemId());

        LocalDate validFrom = LocalDate.now(wallClock);
        LocalDate validUntil = switch (paymentItem.getType()) {
            case ANNUAL_FEE -> validFrom.plusDays(365);
            case MONTHLY_FEE -> validFrom.plusDays(31);
            case ITEM, DONATION -> null;
            // F08.9 P6: TERM 型は paymentItem.termEndsOn を有効期限とする
            case TERM -> paymentItem.getTermEndsOn();
        };

        payment.markAsPaid(
                event.paymentIntentId(),
                event.amountReceived() != null ? event.amountReceived() : payment.getAmountPaid(),
                validFrom,
                validUntil,
                event.receiptUrl()
        );
        memberPaymentRepository.save(payment);

        log.info("Checkout 完了: memberPaymentId={}, paymentIntentId={}",
                memberPaymentId, event.paymentIntentId());
    }

    /**
     * checkout.session.expired を処理する。
     */
    void handleCheckoutExpired(StripePaymentProvider.WebhookEventInfo event) {
        if (event.memberPaymentId() == null) {
            log.warn("memberPaymentId が metadata に含まれていません");
            return;
        }

        Long memberPaymentId = Long.parseLong(event.memberPaymentId());
        MemberPaymentEntity payment = memberPaymentRepository.findByIdForUpdate(memberPaymentId).orElse(null);
        if (payment == null) {
            log.warn("支払い記録が見つかりません: memberPaymentId={}", memberPaymentId);
            return;
        }

        if (event.paymentDetails() != null) requireMatchingTeamCheckout(event, payment);

        // 冪等処理: PAID / CANCELLED 済みはスキップ
        if (payment.getStatus() != PaymentStatus.PENDING) {
            log.info("PENDING 以外の状態。スキップします: memberPaymentId={}, status={}",
                    memberPaymentId, payment.getStatus());
            return;
        }

        payment.markAsCancelled();
        memberPaymentRepository.save(payment);

        log.info("Checkout 期限切れ: memberPaymentId={}", memberPaymentId);
    }

    /** 新チームCheckoutの非同期決済が失敗した場合のみ、未入金のPENDINGを取消す。 */
    void handleTeamAsyncFailed(StripePaymentProvider.WebhookEventInfo event) {
        if (event.memberPaymentId() == null || event.paymentDetails() == null) return;
        Long id = Long.parseLong(event.memberPaymentId());
        MemberPaymentEntity payment = memberPaymentRepository.findByIdForUpdate(id).orElse(null);
        if (payment == null) throw new StripeWebhookRetryableException("チーム大会費の決済行がありません");
        requireMatchingTeamCheckout(event, payment);
        if (payment.getStatus() == PaymentStatus.PENDING && "unpaid".equalsIgnoreCase(event.paymentDetails().status())) {
            payment.markAsCancelled();
            memberPaymentRepository.save(payment);
        }
    }

    /** 従来のCheckoutには適用せず、新チーム試行の署名済み実額・顧客・参照を照合する。 */
    private void requireMatchingTeamCheckout(StripePaymentProvider.WebhookEventInfo event, MemberPaymentEntity payment) {
        var attempt = teamAttempts.findByMemberPaymentId(payment.getId())
                .orElseThrow(() -> new StripeWebhookRetryableException("チーム大会費の試行がありません"));
        var details = event.paymentDetails();
        boolean sameSession = attempt.getStripeSessionId() == null || attempt.getStripeSessionId().equals(event.sessionId());
        boolean sameAmount = details.amount() != null && payment.getAmountPaid() != null
                && payment.getAmountPaid().compareTo(java.math.BigDecimal.valueOf(details.amount())) == 0;
        if (!sameSession || !sameAmount || !"JPY".equalsIgnoreCase(details.currency())
                || !java.util.Objects.equals(attempt.getStripeCustomerId(), details.customerId())
                || !java.util.Objects.equals("team-fee-" + attempt.getApprovalId(), details.checkoutReference())) {
            throw new StripeWebhookRetryableException("チーム大会費のCheckout内容が一致しません");
        }
    }

    /** 他の決済機能が所有しない返金を会員費へ反映する。 */
    void handleChargeRefunded(StripePaymentProvider.WebhookEventInfo event) {
        if (event.paymentIntentId() == null) {
            log.warn("paymentIntentId が含まれていません");
            return;
        }

        MemberPaymentEntity payment = memberPaymentRepository
                .findByStripePaymentIntentId(event.paymentIntentId())
                .orElse(null);
        if (payment == null) {
            log.warn("支払い記録が見つかりません: paymentIntentId={}", event.paymentIntentId());
            return;
        }

        // 冪等処理: REFUNDED 済みはスキップ
        if (payment.getStatus() == PaymentStatus.REFUNDED) {
            log.info("既に REFUNDED 済み。スキップします: paymentIntentId={}", event.paymentIntentId());
            return;
        }

        // 判定に必要な額が不明なイベントを全額返金として扱わず、Stripe に再送を要求する。
        if (event.refundAmount() == null || event.paymentIntentAmount() == null
                || event.refundAmount().signum() < 0 || event.paymentIntentAmount().signum() <= 0
                || event.refundAmount().compareTo(event.paymentIntentAmount()) > 0) {
            throw new StripeWebhookRetryableException("会費返金イベントの確定額を検証できません");
        }
        // 全額返金か部分返金かを判定
        if (event.refundAmount().compareTo(event.paymentIntentAmount()) < 0) {
            // 部分返金: status は PAID のまま維持
            log.info("部分返金検知: paymentIntentId={}, refundAmount={}, totalAmount={}",
                    event.paymentIntentId(), event.refundAmount(), event.paymentIntentAmount());
            return;
        }

        // 全額返金
        payment.markAsRefunded(event.refundId());
        memberPaymentRepository.save(payment);

        log.info("全額返金 Webhook 処理完了: paymentIntentId={}, refundId={}",
                event.paymentIntentId(), event.refundId());
    }
}
