package com.mannschaft.app.billing;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingPayerHandoverActorOperations.LockedActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.service.PaymentMethodService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 柱③-B 請求担当引継（CMP-260901-1538）: 引継フローの<b>トランザクション単位</b>（設計書 §3.1〜§3.7）。
 *
 * <p>{@link BillingPayerHandoverService} は「DB tx → commit → Stripe → DB tx」という多段構成を取る
 * （外部 API 呼び出しを長い {@code @Transactional} の内側に抱えない・既存
 * {@link BillingCheckoutService} と同流儀）。Spring の自己呼び出しではプロキシを経ず
 * {@code @Transactional} が効かないため、<b>個々のトランザクション単位を本クラスへ切り出す</b>。</p>
 *
 * <p><b>通知</b>: 業務 tx 内では {@link ApplicationEventPublisher#publishEvent} だけを行い、
 * 実配送は {@code AFTER_COMMIT} リスナー（{@link BillingPayerHandoverNotificationListener}）へ委ねる。</p>
 *
 * <p><b>時刻</b>: handover 側は {@link Instant}、{@code billing_contracts} 側は {@link LocalDateTime}。
 * 変換は既存 {@code BillingContractService#cancelPaidAtPeriodEnd} と対称に {@code clock.getZone()} を用いる
 * （{@code ZoneId.of("...")} のリテラル直書きは番人 {@code DateTimeAndZoneGuardTest} が拒否する）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingPayerHandoverTxService {

    /** 終端状態（{@code open_old_contract_id} 生成列で NULL になる 3 値・設計書 §4.2）。 */
    static final List<PayerHandoverStatus> TERMINAL_STATUSES = List.of(
            PayerHandoverStatus.COMPLETED, PayerHandoverStatus.FAILED, PayerHandoverStatus.EXPIRED);

    private final BillingPayerHandoverRequestRepository handoverRequestRepository;
    private final BillingContractRepository billingContractRepository;
    private final ActiveContractPointerRepository activeContractPointerRepository;
    private final BillingOperationAuthorizer billingOperationAuthorizer;
    private final BillingPayerHandoverCandidateResolver candidateResolver;
    /** 退会申請の現在状態（作成側と対称に、取消側も処理時点の真値を見る・検分3巡目 P1-4）。 */
    private final com.mannschaft.app.auth.service.WithdrawalStateQueryService withdrawalStateQueryService;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;
    private final PaymentApprovalService approvals;
    private final SecretTokenVault approvalContents;

    // ============================================================
    // 承諾（AC-11 / AC-12 / AC-16）
    // ============================================================

    /**
     * 承諾可否を<b>行ロック下で</b>検証する（設計書 §5.6・AC-11/AC-12/AC-25 の前段）。
     *
     * <p>状態を変えない読み取り専用の検証だが、{@code SELECT ... FOR UPDATE} を取るため
     * 外側で利用者行を保護した状態で、独立した書き込みトランザクションを実行する。
     * 期限切れだけは {@code EXPIRED} への確定を伴う（設計書 §5.3）。</p>
     *
     * <p>期限切れの {@code EXPIRED} 確定は、{@link HandoverExpiredException} を {@code noRollbackFor} に
     * 指定してロールバックされないようにしている（CMP-260909-0304）。</p>
     *
     * @return 検証済みスナップショット（支払い手段検証は tx の外で行うため本メソッドでは行わない）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED,
            noRollbackFor = HandoverExpiredException.class)
    AcceptValidation validateAcceptable(
            EntitlementScopeKind scopeKind, Long scopeId, UUID handoverRequestId, LockedActor actor) {

        Long operatorUserId = actor.id();
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);

        // ★IDOR: URL 由来の scope と行の scope が一致しなければ、存在自体を明かさず 404 で畳む
        //   （別スコープの ADMIN が他スコープの引継要求 ID を指定して承諾できてしまうのを防ぐ）。
        requireSameScope(handover, scopeKind, scopeId);

        // 認可は「行の scope と一致確認済みの引数 scope」に対して行う（AC-11）。
        billingOperationAuthorizer.requireCanManageForLockedActor(actor, scopeKind, scopeId);

        // ★承諾者の適格性（設計書 §5.6・§5.2・Codex検分1巡目 P1-2）。
        //   requireCanManage は「スコープの課金を管理できるか」しか見ない。設計書が承諾者として定めるのは
        //   一貫して「対象スコープの<b>他</b> ADMIN」（＝申請時に通知を送った引継先候補と同一集合）であり、
        //   これを検証しないと (1) 旧 payer 本人が自己承諾して支払担当が変わらないまま SWITCHING まで進む、
        //   (2) 候補として通知もされていない権限保持者（TEAM の DEPUTY_ADMIN 等）が承諾できる、
        //   という2つの穴が開く。候補集合は申請時と同じ resolver に一本化して判定する。
        requireEligibleAcceptor(handover, operatorUserId);

        Instant now = clock.instant();
        // 直接 EXPIRED に確定してよいのは Stripe に一切触れていない REQUESTED / REQUIRES_PAYMENT_METHOD のみ。
        // ACCEPTED 以降（SWITCHING 等）は Stripe 側に新サブスクが存在しうるため、ここで EXPIRED に化かさず
        // 状態検証（HANDOVER_NOT_ACCEPTABLE）へ進め、reconcileExpiredAcceptance の Stripe 照合に委ねる。
        boolean expirable = handover.getStatus() == PayerHandoverStatus.REQUESTED
                || handover.getStatus() == PayerHandoverStatus.REQUIRES_PAYMENT_METHOD;
        if (expirable && !handover.getExpiresAt().isAfter(now)) {
            handover.setStatus(PayerHandoverStatus.EXPIRED);
            handoverRequestRepository.save(handover);
            throw new HandoverExpiredException();
        }
        requireAcceptableStatus(handover, operatorUserId);

        // ★【承諾時にも旧期末の猶予を再検証する】（PR-4 Codex検分3巡目 P1-4）
        //   作成時の検証だけでは足りない。要求は14日間有効なので、作成時に31時間あった契約でも
        //   24時間後に承諾すれば残りは7時間しかなく、次の夜次処理より先に期末へ到達する。
        //   さらに expires_at しか見ないと【旧期末を過ぎていても14日以内なら承諾できて】しまい、
        //   期末後の cancel_at_period_end=false は終了済みサブスクを復旧できないため、
        //   「期末より前に FAILED として差し戻す」という安全条件が成立しない。
        //   承諾は Stripe に新サブスクを作る不可逆な一歩なので、その直前に必ず見る。
        BillingContractEntity contract = billingContractRepository.findByIdForUpdate(handover.getOldContractId())
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));
        requirePeriodEndHeadroom(contract, handoverRequestId);

        return new AcceptValidation(handover.getId(), handover.getScopeKind(), handover.getScopeId(),
                handover.getOldContractId(), handover.getStatus(), handover.getPspNewSubscriptionRef(),
                handover.getNewContractId(), quoteAcceptanceTerms(contract));
    }

    private AcceptanceTerms acceptanceTerms(BillingContractEntity contract, UUID handoverRequestId) {
        requirePeriodEndHeadroom(contract, handoverRequestId);
        AcceptanceTerms terms = quoteAcceptanceTerms(contract);
        if (terms == null) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
        return terms;
    }

    private AcceptanceTerms quoteAcceptanceTerms(BillingContractEntity contract) {
        Integer price = contract.getPriceJpySnapshot();
        Instant firstChargeAt = toInstant(contract.getCurrentPeriodEnd());
        // Stripe Checkout が要求する試用期間終了までの猶予も確認する。
        if (price == null || price <= 0 || firstChargeAt.isBefore(clock.instant().plus(Duration.ofHours(48)))) {
            return null;
        }
        return new AcceptanceTerms(contract.getId(), contract.getPspSubscriptionRef(), buildDisplayName(contract),
                price, firstChargeAt);
    }

    public record AcceptanceTerms(UUID oldContractId, String oldSubscriptionRef, String productName,
                                  int monthlyJpy, Instant firstChargeAt) { }

    /** 承認後の書込みで照合する、サーバー側で取得した引継ぎ内容。 */
    public record ApprovedAcceptance(UUID approvalId, PaymentApprovalStore.Binding binding, AcceptanceTerms terms,
                                     PaymentMethodService.SavedPaymentIdentity payer) { }

    /**
     * 引継要求の発行を対象スコープの他 ADMIN 全員へ通知する（設計書 §5.2・AC-9）。
     *
     * <p>{@code REQUIRED}（既定）で呼び出し元の業務トランザクションに参加する。イベントは
     * <b>業務 tx 内で publish し、配送は {@code AFTER_COMMIT} リスナーが行う</b>ため、
     * 要求行の作成がロールバックされれば通知も送られない（逆向きの不整合も生じない）。</p>
     */
    @Transactional
    public void publishHandoverRequested(UUID handoverRequestId, EntitlementScopeKind scopeKind,
            Long scopeId, List<Long> recipientUserIds, Long actorUserId) {
        eventPublisher.publishEvent(new BillingPayerHandoverNotificationEvent(
                BillingPayerHandoverNotificationKind.HANDOVER_REQUESTED,
                handoverRequestId, scopeKind, scopeId, recipientUserIds, actorUserId));
    }

    /**
     * 支払い手段未登録による差し戻し（設計書 §3.6 二段検証の1段目・AC-16/AC-19）。
     *
     * <p><b>旧契約には一切触れない</b>。この時点ではまだ旧サブスクへ {@code cancel_at_period_end} を
     * 設定していないため、旧契約は完全に無傷のまま維持される。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    void transitionToRequiresPaymentMethod(EntitlementScopeKind scopeKind, Long scopeId,
            UUID handoverRequestId, LockedActor actor, ApprovedAcceptance approval,
            PaymentMethodService.SavedPaymentIdentity currentPayer) {

        Long operatorUserId = actor.id();
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        requireSameScope(handover, scopeKind, scopeId);
        billingOperationAuthorizer.requireCurrentHandoverAdmin(
                actor, scopeKind, scopeId, handover.getOldPayerUserId());
        requireAcceptableStatus(handover, operatorUserId);
        if (approval != null) {
            BillingContractEntity contract = billingContractRepository.findByIdForUpdate(handover.getOldContractId())
                    .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));
            requireApproval(handover, contract, operatorUserId, approval, currentPayer);
        }
        handover.setStatus(PayerHandoverStatus.REQUIRES_PAYMENT_METHOD);
        handoverRequestRepository.save(handover);

        eventPublisher.publishEvent(new BillingPayerHandoverNotificationEvent(
                BillingPayerHandoverNotificationKind.PAYMENT_METHOD_REQUIRED,
                handover.getId(), handover.getScopeKind(), handover.getScopeId(),
                List.of(operatorUserId), operatorUserId));
    }

    /**
     * 承諾を {@code REQUESTED} へ巻き戻し、先行作成した {@code PENDING_HANDOVER} 契約を破棄する
     * （設計書 §3.6 遷移表・Codex検分1巡目 P1-3）。
     *
     * <p><b>解決する詰み</b>: 承諾は「先に {@code ACCEPTED}＋{@code PENDING_HANDOVER} を DB 確定 →
     * 後から Stripe の Checkout Session を作成」という順序で進む。Stripe 呼び出しが失敗すると
     * 状態は {@code ACCEPTED} のまま残るが、<b>再承諾の入口は {@code REQUESTED} と
     * {@code REQUIRES_PAYMENT_METHOD} しかない</b>ため、誰も再試行できず猶予期限まで放置され
     * {@code EXPIRED} になるまで詰む。同じ詰みは利用者が Checkout を放棄した場合
     * （{@code checkout.session.expired}）にも起きる。</p>
     *
     * <p><b>なぜ巻き戻して安全か</b>: この時点では<b>旧契約に一切触れていない</b>。旧サブスクへの
     * {@code cancel_at_period_end=true} は (a)引継確定条件（{@code checkout.session.completed}）と
     * 同時にしか設定されないため（§3.6 表(a)・R3-P1-3）、承諾確定前の巻き戻しは旧契約を無傷のまま残す。
     * 設計書が支払い手段なしの場合に「状態は {@code ACCEPTED} に留めず差し戻す」と定めているのと同じ原理である。</p>
     *
     * <p><b>pointer は触らない</b>: {@code PENDING_HANDOVER} 契約はそもそも pointer を持たず、同スロットの
     * pointer は<b>旧契約</b>のものである。{@code BillingContractService#abandonPendingContract} は
     * スロット単位で pointer を物理 DELETE するため、これを引継契約に適用すると
     * <b>旧契約の entitlement を巻き添えで剥がす</b>。本メソッドが別経路として存在する理由がこれである。</p>
     *
     * <p><b>冪等・webhook 逆順に安全</b>: {@code ACCEPTED} 以外は no-op。{@code checkout.session.completed} が
     * 先に届いて {@code SWITCHING} へ進んだ後に {@code expired} が遅れて届いても、確定済みの引継を
     * 巻き戻さない。</p>
     *
     * <p><b>過去の試行に属する巻き戻し要求は無視する</b>（Codex検分2巡目 P1-3）: 承諾 A が失敗して
     * 巻き戻り、別 ADMIN の承諾 B が成立した後に、<b>A の Checkout</b> の
     * {@code checkout.session.expired} が遅れて届くことがある。イベント元の契約 ID を照合せずに
     * 巻き戻すと、この遅着イベントが<b>進行中の承諾 B を壊す</b>。{@code expectedNewContractId} が
     * 与えられた場合は要求行の現在の {@code new_contract_id} と一致するときだけ巻き戻す。</p>
     *
     * @param handoverRequestId     対象の引継要求
     * @param expectedNewContractId 巻き戻しを許す新契約 ID。{@code null} なら照合しない
     *                              （呼び出し元自身がその承諾試行の実行者である場合に限り使う）
     * @param reason                ログに残す巻き戻し理由
     */
    @Transactional
    public void rollbackAcceptanceToRequested(
            UUID handoverRequestId, UUID expectedNewContractId, String reason) {
        BillingPayerHandoverRequestEntity handover =
                handoverRequestRepository.findByIdForUpdate(handoverRequestId).orElse(null);
        if (handover == null || handover.getStatus() != PayerHandoverStatus.ACCEPTED) {
            return;
        }
        if (expectedNewContractId != null
                && !expectedNewContractId.equals(handover.getNewContractId())) {
            // 過去の承諾試行に属する遅着イベント。現在進行中の承諾を巻き戻してはならない。
            log.info("柱③-B: 過去の承諾試行に属する巻き戻し要求を無視しました"
                    + " handoverRequestId={}, eventContractId={}, currentNewContractId={}, reason={}",
                    handoverRequestId, expectedNewContractId, handover.getNewContractId(), reason);
            return;
        }

        UUID newContractId = handover.getNewContractId();
        handover.setStatus(PayerHandoverStatus.REQUESTED);
        handover.setAcceptedAt(null);
        // 次の承諾者が別 ADMIN でも正しい payer で契約を作り直せるよう、承諾者と新契約の紐付けを外す。
        handover.setNewPayerUserId(null);
        handover.setNewContractId(null);
        handover.setCheckoutApprovalId(null);
        handover.setCheckoutApprovalSession(null);
        handover.setCheckoutApprovalTermsHash(null);
        handover.setCheckoutFirstReservedAt(null);
        handoverRequestRepository.save(handover);

        if (newContractId != null) {
            billingContractRepository.findByIdAndDeletedAtIsNull(newContractId).ifPresent(newContract -> {
                if (newContract.getStatus() == ContractStatus.PENDING_HANDOVER) {
                    newContract.setStatus(ContractStatus.CANCELLED);
                    newContract.setCancelledAt(LocalDateTime.now(clock));
                    billingContractRepository.save(newContract);
                }
            });
        }

        log.warn("柱③-B: 承諾を REQUESTED へ巻き戻しました（旧契約は無傷・再承諾可能）"
                + " handoverRequestId={}, discardedNewContractId={}, reason={}",
                handoverRequestId, newContractId, reason);
    }

    /**
     * 期限超過の未解決承諾の照合に必要な最小情報。
     *
     * @param handoverRequestId 引継要求 ID
     * @param newPayerUserId    記録済みの承諾者（この Customer だけが §3.2 の照合対象になり得る）
     * @param newContractId     先行作成済みの引継先契約
     */
    public record ReconcileTarget(UUID handoverRequestId, Long newPayerUserId, UUID newContractId) {
    }

    /**
     * 期限超過かつ未解決の {@code ACCEPTED} 行を読み出す（該当しなければ {@code null}）。
     *
     * <p>Stripe 照会は tx の外で行うため、ここでは照合に要る値だけを取り出して返す。</p>
     */
    @Transactional(readOnly = true)
    public ReconcileTarget loadExpiredUnresolvedAcceptance(UUID handoverRequestId, Instant now) {
        return handoverRequestRepository.findById(handoverRequestId)
                .filter(h -> h.getStatus() == PayerHandoverStatus.ACCEPTED)
                .filter(h -> h.getPspNewSubscriptionRef() == null)
                .filter(h -> !h.getExpiresAt().isAfter(now))
                .filter(h -> h.getNewPayerUserId() != null)
                .map(h -> new ReconcileTarget(h.getId(), h.getNewPayerUserId(), h.getNewContractId()))
                .orElse(null);
    }

    /**
     * 期限超過のまま未解決だった承諾を {@code EXPIRED} で終端化する（設計書 §5.3・Codex検分4巡目 P1）。
     *
     * <p>Stripe 照会で<b>新サブスクが存在しないことを確定させてから</b>呼ぶこと。存在するのに終端化すると
     * 課金される新サブスクを孤児として残してしまう。呼び出し側
     * （{@link BillingPayerHandoverService#reconcileExpiredAcceptance}）がその確認を担う。</p>
     *
     * <p>終端化により生成列 {@code open_old_contract_id} が NULL になり、同一旧契約への再要求
     * ブロックが解け、§5.4 により止められていた purge の期末解約フォールバックにも処理が渡る
     * （＝旧 payer の課金を止められる状態に戻る）。</p>
     *
     * <p><b>冪等</b>: {@code ACCEPTED} 以外、または期限未到来なら no-op。</p>
     *
     * @return 実際に終端化したなら {@code true}
     */
    @Transactional
    public boolean expireUnresolvedAcceptance(UUID handoverRequestId, Instant now) {
        BillingPayerHandoverRequestEntity handover =
                handoverRequestRepository.findByIdForUpdate(handoverRequestId).orElse(null);
        if (handover == null
                || handover.getStatus() != PayerHandoverStatus.ACCEPTED
                || handover.getPspNewSubscriptionRef() != null
                || handover.getExpiresAt().isAfter(now)) {
            return false;
        }

        UUID newContractId = handover.getNewContractId();
        handover.setStatus(PayerHandoverStatus.EXPIRED);
        handoverRequestRepository.save(handover);

        // 先行作成した PENDING_HANDOVER 契約は課金に至っていないので破棄する。
        // pointer は触らない（同スロットの pointer は旧契約のものであり、消すと旧の entitlement が飛ぶ）。
        if (newContractId != null) {
            billingContractRepository.findByIdAndDeletedAtIsNull(newContractId).ifPresent(newContract -> {
                if (newContract.getStatus() == ContractStatus.PENDING_HANDOVER) {
                    newContract.setStatus(ContractStatus.CANCELLED);
                    newContract.setCancelledAt(LocalDateTime.now(clock));
                    billingContractRepository.save(newContract);
                }
            });
        }

        log.warn("柱③-B: 期限超過のまま未解決だった承諾を EXPIRED で終端化しました"
                + "（Stripe 上に新サブスク不在を確認済み・purge の期末解約フォールバックへ渡る）"
                + " handoverRequestId={}, discardedNewContractId={}", handoverRequestId, newContractId);
        return true;
    }

    /**
     * {@code ACCEPTED} へ遷移し、引継先の {@code billing_contracts} 行を
     * <b>{@code PENDING_HANDOVER}</b> で先行作成する（設計書 §3.1・P0-4）。
     *
     * <p><b>pointer は作らない</b>。{@code active_contract_pointers.uk_acp_slot} はスロット単位 UNIQUE のため、
     * 新旧2契約が同時に pointer を持とうとすると衝突する。pointer の付け替えは切替TX
     * （{@link #executeSwitchTx}）でのみ、旧削除と新作成を同一トランザクションで行う。</p>
     *
     * <p>行ロックを取り直したうえで状態を再検証するため、{@link #validateAcceptable} との間に
     * 別 ADMIN の承諾が割り込んでも遷移が二重に成立することはない（AC-12）。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    AcceptTransition transitionToAccepted(EntitlementScopeKind scopeKind, Long scopeId,
            UUID handoverRequestId, LockedActor actor, ApprovedAcceptance approval,
            PaymentMethodService.SavedPaymentIdentity currentPayer) {

        Long operatorUserId = actor.id();
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        requireSameScope(handover, scopeKind, scopeId);
        // 承諾者の適格性は「実際に書き込む」本メソッドでも独立に検証する（public 入口ごとの二重防御）。
        // validateAcceptable を経ずに本メソッドだけを呼ばれても穴が開かないようにするため。
        billingOperationAuthorizer.requireCurrentHandoverAdmin(
                actor, scopeKind, scopeId, handover.getOldPayerUserId());
        requireAcceptableStatus(handover, operatorUserId);

        // ★【検証対象そのものを行ロックして読む】（PR-4 Codex検分5巡目 P1-3）
        //   handover 行だけをロックしても、検証するのは旧契約の期末・状態である。
        //   非ロックで読むと、旧契約を更新する別 TX と直列化されず、
        //   「検証してから確定するまでの間に値が変わる」窓が残る。
        BillingContractEntity oldContract = billingContractRepository
                .findByIdForUpdate(handover.getOldContractId())
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));

        // ★【確定する TX の中で、ロック下に猶予・期末を再検証する】（PR-4 Codex検分4巡目）
        //   validateAcceptable（tx1）の検証は入口の早期リターンにすぎない。その後に
        //   Stripe 照会を挟んで本メソッド（tx2）へ来るため、その間に境界時刻を跨いだり
        //   旧サブスクの期末が更新されたりすると、猶予不足のまま【新サブスク作成という
        //   不可逆な一歩】へ進んでしまう。第2〜3巡で繰り返した「CAS を取ってから外部呼び出し」と
        //   同じ原則であり、実際に書き込むこの TX が最後の防衛線である。
        requirePeriodEndHeadroom(oldContract, handover.getId());
        if (approval != null) requireApproval(handover, oldContract, operatorUserId, approval, currentPayer);

        Instant now = clock.instant();
        handover.setStatus(PayerHandoverStatus.ACCEPTED);
        handover.setAcceptedAt(now);
        handover.setNewPayerUserId(operatorUserId);

        // 既に新契約が作られていれば作り直さない（承諾の再試行・冪等）。
        UUID newContractId = handover.getNewContractId();
        if (newContractId == null) {
            BillingContractEntity newContract = BillingContractEntity.builder()
                    .scopeKind(oldContract.getScopeKind())
                    .scopeId(oldContract.getScopeId())
                    .organizationId(oldContract.getOrganizationId())
                    .contractKind(oldContract.getContractKind())
                    .planKey(oldContract.getPlanKey())
                    .featureKey(oldContract.getFeatureKey())
                    .status(ContractStatus.PENDING_HANDOVER)
                    .memberCountSnapshot(oldContract.getMemberCountSnapshot())
                    .bandNoSnapshot(oldContract.getBandNoSnapshot())
                    // 価格スナップショットは旧契約から引き継ぐ（引継は値上げではない）。
                    .priceJpySnapshot(oldContract.getPriceJpySnapshot())
                    .priceBandVersionId(oldContract.getPriceBandVersionId())
                    .contractedAt(LocalDateTime.ofInstant(now, clock.getZone()))
                    .createdBy(operatorUserId)
                    .payerUserId(operatorUserId)
                    .handoverRequestId(handover.getId())
                    .build();
            newContractId = billingContractRepository.save(newContract).getId();
            handover.setNewContractId(newContractId);
            if (approval != null) handover.setCheckoutFirstReservedAt(now);
        }
        if (approval != null) {
            handover.setCheckoutApprovalId(approval.approvalId());
            handover.setCheckoutApprovalSession(approval.binding().session());
            handover.setCheckoutApprovalTermsHash(approvalContents.hash(approval.binding().contents()));
        }
        handoverRequestRepository.save(handover);

        return new AcceptTransition(handover.getId(), newContractId, operatorUserId,
                oldContract.getId(), oldContract.getPriceJpySnapshot(),
                buildDisplayName(oldContract), toInstant(oldContract.getCurrentPeriodEnd()),
                handover.getPspNewSubscriptionRef(), handover.getCheckoutFirstReservedAt());
    }

    private void requireApproval(BillingPayerHandoverRequestEntity handover, BillingContractEntity contract,
                                 Long operatorUserId, ApprovedAcceptance approval,
                                 PaymentMethodService.SavedPaymentIdentity currentPayer) {
        if (!operatorUserId.toString().equals(approval.binding().user())
                || !handover.getId().toString().equals(approval.binding().purchaseKey())
                || !approval.terms().equals(acceptanceTerms(contract, handover.getId()))
                || (handover.getCheckoutApprovalTermsHash() != null
                    && !approvalContents.matches(approval.binding().contents(), handover.getCheckoutApprovalTermsHash()))
                || !Objects.equals(approval.payer(), currentPayer)) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        if (approval.approvalId().equals(handover.getCheckoutApprovalId())
                && approval.binding().session().equals(handover.getCheckoutApprovalSession())) {
            approvals.requireConsumed(approval.approvalId(), approval.binding());
        } else {
            approvals.consume(approval.approvalId(), approval.binding());
        }
    }

    /**
     * 新サブスク ID を永続化する（設計書 §3.2 一次防衛の要・AC-7/AC-25）。
     *
     * <p>Stripe API 成功後に別操作として書き込むため<b>原子性は成立しない</b>。
     * この間に落ちた場合は、次回リトライの回復経路（DB → List Subscriptions の順で照会）が回収する。</p>
     */
    @Transactional
    public void persistNewSubscriptionRef(UUID handoverRequestId, String newSubscriptionRef) {
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        if (handover.getPspNewSubscriptionRef() == null) {
            handover.setPspNewSubscriptionRef(newSubscriptionRef);
            handoverRequestRepository.save(handover);
        }
    }

    // ============================================================
    // (a) 引継確定（checkout.session.completed）— AC-6 / AC-31 / AC-30 1段目
    // ============================================================

    /**
     * {@code SWITCHING} へ遷移し、新サブスク ID を確定する（設計書 §3.6 (a)）。
     *
     * <p><b>冪等</b>: 既に {@code SWITCHING} 以降（または終端）なら {@code null} を返し、呼び出し側は
     * 旧サブスクへの再設定を行わない。</p>
     *
     * @return 後続の Stripe 操作に必要な参照（no-op のときは {@code null}）
     */
    @Transactional
    public CheckoutCompletion markSwitching(UUID handoverRequestId, String newSubscriptionRef) {
        BillingPayerHandoverRequestEntity handover =
                handoverRequestRepository.findByIdForUpdate(handoverRequestId).orElse(null);
        if (handover == null) {
            log.warn("柱③-B: 引継確定 webhook の対象が見つかりません handoverRequestId={}", handoverRequestId);
            return null;
        }
        if (handover.getStatus() != PayerHandoverStatus.ACCEPTED) {
            log.info("柱③-B: 引継確定 webhook は状態遷移させない（既に {} ）handoverRequestId={}",
                    handover.getStatus(), handoverRequestId);
            return null;
        }
        handover.setStatus(PayerHandoverStatus.SWITCHING);
        if (newSubscriptionRef != null) {
            handover.setPspNewSubscriptionRef(newSubscriptionRef);
        }
        handoverRequestRepository.save(handover);

        String oldSubscriptionRef = billingContractRepository
                .findByIdAndDeletedAtIsNull(handover.getOldContractId())
                .map(BillingContractEntity::getPspSubscriptionRef)
                .orElse(null);
        return new CheckoutCompletion(handover.getId(), oldSubscriptionRef,
                handover.getPspNewSubscriptionRef());
    }

    /**
     * 終端化済みの引継に対して遅着した {@code checkout.session.completed} が連れてきた
     * <b>孤児サブスク</b>を検出する（設計書 §3.6 遷移表・Codex検分5巡目 P1）。
     *
     * <p><b>塞ぐ穴</b>: 期限超過の照合（{@code reconcileExpiredAcceptance}）は「Stripe に不在」を
     * 確認してから {@code EXPIRED} へ終端化するが、その<b>照会と終端化の間に利用者が Checkout を
     * 完了させる</b>ことがある。この場合 Stripe には新サブスクが生成済みなのに要求は
     * {@code EXPIRED} になっており、遅れて届く {@code completed} webhook を単に no-op にすると、
     * <b>DB に記録されず解約もされないサブスクが課金だけ続ける</b>（孤児）。</p>
     *
     * <p><b>DB 側の直列化では原理的に防げない</b>: 行ロックで DB 操作を直列化しても、Stripe 側で
     * サブスクが生成された事実と webhook 到達の間の時間差は消せない。よって「起きてしまった後に
     * 金銭を守る補償」を最終防衛線として置く必要がある。設計書も同種の状況
     * （§3.6 2段目の {@code pending_setup_intent} 未解決・{@code customer.subscription.deleted}）で
     * <b>新 trial サブスクを {@code cancelImmediately} して無課金のまま取り消す</b>ことを定めており、
     * 本補償はその扱いと整合する（trial 中のため取り消せば課金は発生しない）。</p>
     *
     * <p><b>{@code EXPIRED} のみを対象にする理由</b>: {@code SWITCHING}/{@code PARTIALLY_COMPLETED}/
     * {@code COMPLETED} は新サブスクを正当に保有している状態であり取り消してはならない。
     * {@code FAILED} は §3.6 の失敗経路が既に新サブスクの取消を担っているため二重に取り消さない。
     * 孤児が生じ得るのは「不在を確認して終端化した」本経路＝{@code EXPIRED} だけである。</p>
     *
     * @return 取り消すべきサブスク参照。該当しなければ {@code null}
     */
    @Transactional(readOnly = true)
    public String detectOrphanNewSubscription(UUID handoverRequestId, String newSubscriptionRef) {
        if (newSubscriptionRef == null) {
            return null;
        }
        return handoverRequestRepository.findById(handoverRequestId)
                .filter(h -> h.getStatus() == PayerHandoverStatus.EXPIRED)
                .map(h -> newSubscriptionRef)
                .orElse(null);
    }

    /**
     * 旧サブスクへの {@code cancel_at_period_end=true} 設定が成功した時刻を永続化する
     * （設計書 §3.6.1(a)・R4-P1-2）。
     *
     * <p><b>Stripe API 呼び出しと本 DB 書き込みは原子的ではない</b>（外部システムは DB tx に巻き込めない）。
     * 「Stripe では成功したが本書き込み前にクラッシュ」した不整合は、夜次照合バッチ（PR-4）が
     * Stripe 実物と突合して補完する前提で設計している。</p>
     */
    @Transactional
    public void persistOldCancelScheduledAt(UUID handoverRequestId, Instant scheduledAt) {
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        handover.setOldCancelScheduledAt(scheduledAt);
        handoverRequestRepository.save(handover);
    }

    /**
     * 追加認証（SCA/3DS）要求の通知を発行する（設計書 §3.6・AC-30 の1段目）。
     *
     * <p><b>状態遷移は行わない</b>。旧サブスクの {@code cancel_at_period_end=true} は既に設定済みであり、
     * 引継自体は進行中扱いのままとする。</p>
     */
    @Transactional
    public void publishAdditionalAuthRequired(UUID handoverRequestId) {
        BillingPayerHandoverRequestEntity handover =
                handoverRequestRepository.findById(handoverRequestId).orElse(null);
        if (handover == null || handover.getNewPayerUserId() == null) {
            return;
        }
        eventPublisher.publishEvent(new BillingPayerHandoverNotificationEvent(
                BillingPayerHandoverNotificationKind.ADDITIONAL_AUTH_REQUIRED,
                handover.getId(), handover.getScopeKind(), handover.getScopeId(),
                List.of(handover.getNewPayerUserId()), handover.getNewPayerUserId()));
    }

    // ============================================================
    // (b) pointer 切替（旧期末到達）— AC-27 / AC-30 2段目 / AC-32 / AC-35
    // ============================================================

    /**
     * 切替の前提情報を読み出す（設計書 §3.6 (b)）。{@code SWITCHING} 以外は {@code null}。
     *
     * <p>{@code PARTIALLY_COMPLETED}（非終端・リトライ対象）も切替の再試行対象に含める。</p>
     */
    @Transactional(readOnly = true)
    public SwitchContext loadSwitchContext(UUID handoverRequestId) {
        BillingPayerHandoverRequestEntity handover =
                handoverRequestRepository.findById(handoverRequestId).orElse(null);
        if (handover == null) {
            return null;
        }
        if (handover.getStatus() != PayerHandoverStatus.SWITCHING
                && handover.getStatus() != PayerHandoverStatus.PARTIALLY_COMPLETED) {
            return null;
        }
        BillingContractEntity oldContract = billingContractRepository
                .findByIdAndDeletedAtIsNull(handover.getOldContractId()).orElse(null);
        if (oldContract == null) {
            return null;
        }
        return new SwitchContext(handover.getId(), oldContract.getPspSubscriptionRef(),
                handover.getPspNewSubscriptionRef(), toInstant(oldContract.getCurrentPeriodEnd()));
    }

    /**
     * 引継を {@code FAILED} で確定する（設計書 §3.6.1・AC-32・R5-P2）。
     *
     * <p>Stripe 側の差し戻し（新 trial サブスクの無課金取消・旧サブスクの
     * {@code cancel_at_period_end=false}）は呼び出し側が tx の外で済ませている。本メソッドは
     * その<b>対</b>として {@code old_cancel_scheduled_at} を NULL クリアする——クリアし忘れると、
     * 同一契約への再要求時に「予約済み」と誤認され夜次照合バッチの検出対象から外れる。</p>
     *
     * <p>あわせて新契約（{@code PENDING_HANDOVER}）を {@code CANCELLED} で無効化する。
     * 旧契約の pointer は無傷のため利用者影響は無い。</p>
     */
    @Transactional
    public boolean markFailedPendingCleanup(UUID handoverRequestId,
            List<PayerHandoverStatus> expectedStatuses,
            boolean revertOldCancelSchedule, boolean renotify) {
        return markFailedPendingCleanup(
                lockOrThrow(handoverRequestId), expectedStatuses, revertOldCancelSchedule, renotify);
    }

    private boolean markFailedPendingCleanup(BillingPayerHandoverRequestEntity handover,
            List<PayerHandoverStatus> expectedStatuses, boolean revertOldCancelSchedule, boolean renotify) {
        // ★【呼び出し元ごとの期待元状態を検証する真の CAS】（PR-4 Codex検分2巡目 P1-2）
        //   是正前は「終端でなければ何でも FAILED にする」であり、これは CAS ではない。
        //   呼び出し元ごとに期待する元状態は異なる:
        //     - 切替バッチの失敗補償 → SWITCHING / PARTIALLY_COMPLETED
        //     - RESUME→FAILED 確定   → MANUAL_INTERVENTION
        //   区別しないと、古いスナップショットを持つ切替 worker の遅れた失敗補償が、
        //   別 worker が倒した MANUAL_INTERVENTION を FAILED へ上書きでき（運用者の RESUME 待ちが消える）、
        //   逆に同時 RESUME の一方が SWITCHING へ戻した直後に他方の FAILED が成立してしまう。
        if (!expectedStatuses.contains(handover.getStatus())) {
            log.warn("柱③-B: 期待元状態と一致しないため FAILED 確定を行いません"
                            + " handoverRequestId={}, status={}, expected={}",
                    handover.getId(), handover.getStatus(), expectedStatuses);
            return false;
        }
        // ★【FAILED ではなく FAILING_CLEANUP（非終端）へ倒す】（PR-4 Codex検分4巡目）
        //   このメソッドは「失敗確定の権利を取る」段であり、Stripe の後始末（新サブスクの無課金取消・
        //   旧サブスクの cancel_at_period_end 差し戻し）はこの後に呼び出し側が行う。
        //   後始末は外部呼び出しなので DB トランザクションに巻き込めず、失敗しうる。
        //   ここで終端（FAILED）にしてしまうと、その瞬間に
        //     ① 生成列 open_old_contract_id が NULL になり UNIQUE 枠が空くため、
        //        【通常の作成入口も含めて】同一旧契約への次の要求を作れてしまう
        //        （＝旧試行のサブスクが Stripe に残ったまま新しい承諾が進み二重サブスクになり得る）
        //     ② 終端集合に入るため夜次バッチの回収対象から外れる
        //   という2つの穴が同時に開く。非終端に留めることで、UNIQUE による排他も
        //   夜次バッチによる回収も、既存の仕組みだけで自動的に成立する。
        //   新契約（PENDING_HANDOVER）の無効化も終端化と同じ TX（finalizeFailure）で行う。
        handover.setStatus(PayerHandoverStatus.FAILING_CLEANUP);
        // ★後始末の方針を永続化する（PR-4 Codex検分5巡目 P1-2）。
        //   夜次バッチが再試行するときにこれを読まないと、運用者が RESUME で
        //   「旧解約予約を戻さない・再要求しない」と決めた行に対して、既定で
        //   旧契約を継続へ戻し再要求まで作ってしまう（＝運用判断の上書き）。
        handover.setCleanupRevertOldCancel(revertOldCancelSchedule);
        handover.setCleanupRenotify(renotify);
        handoverRequestRepository.save(handover);
        return true;
    }

    /**
     * Stripe の後始末が完了したことを確認したうえで、<b>終端化と AC-20 の再要求を同一トランザクションで</b>
     * 確定する（PR-4 Codex検分4巡目）。
     *
     * <p><b>なぜ1つの TX なのか</b>: 終端化と再要求を別 TX に分けると、その間の停止や一時障害で
     * 「元要求は {@code FAILED}・再要求は無し」という状態が残り、<b>夜次バッチからも永久に見えない</b>
     * （終端は抽出対象外）。1つの TX にまとめれば、失敗しても {@code FAILING_CLEANUP} のまま残り、
     * 次回の夜次照合がそのまま拾い直す。</p>
     *
     * <p>再要求は<b>共通の作成要件</b>（{@link #validateRenewalEligibility}）を満たす場合にだけ作る。
     * 満たさない場合は再要求を作らずに終端化だけ行う——元要求は {@code FAILED} になって
     * 生成列の枠が空くため、§5.4 により purge の期末解約フォールバックへ処理が渡る
     * （設計書が「誰も承諾しなかった場合」に定める既存の出口そのもの）。</p>
     *
     * @param renotify AC-20 の再要求・再通知を行うか（{@code RESUME→FAILED} など運用者の判断で
     *                 終わらせる経路では {@code false}）
     * @return 終端化したなら {@code true}（対象外なら {@code false}）
     */
    @Transactional
    public boolean finalizeFailure(UUID handoverRequestId, boolean renotify) {
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        if (handover.getStatus() != PayerHandoverStatus.FAILING_CLEANUP
                || handover.getCleanupRevertApprovalId() != null) {
            return false;
        }
        closeFailedHandover(handover);
        if (renotify) {
            createRenewalRequest(handover);
        }
        return true;
    }

    /** 別の承認世代を見ていた実行者は、手動の後始末を終端化できない。 */
    @Transactional
    public boolean finalizeApprovedReversion(UUID handoverId, UUID approvalId) {
        var handover = lockOrThrow(handoverId);
        if (!approvalId.equals(handover.getCleanupRevertApprovalId())) {
            return false;
        }
        if (handover.getStatus() == PayerHandoverStatus.FAILED) {
            return true;
        }
        if (handover.getStatus() != PayerHandoverStatus.FAILING_CLEANUP
                || Boolean.FALSE.equals(handover.getCleanupRevertDispatched())
                || !matchesRevertContractForUpdate(handover)) {
            return false;
        }
        closeFailedHandover(handover);
        return true;
    }

    private void closeFailedHandover(BillingPayerHandoverRequestEntity handover) {
        handover.setStatus(PayerHandoverStatus.FAILED);
        // 差し戻しと対で old_cancel_scheduled_at を NULL クリアする（§3.6.1 R5-P2）。
        handover.setOldCancelScheduledAt(null);
        // ★終端化を先に flush する。生成列 open_old_contract_id は終端状態で NULL になるため、
        //   これを確定させてからでないと下の再要求の INSERT が uk_bphr_open_old_contract に弾かれる。
        handoverRequestRepository.saveAndFlush(handover);

        // 先行作成した PENDING_HANDOVER 契約を無効化する（旧契約の pointer は無傷）。
        if (handover.getNewContractId() != null) {
            billingContractRepository.findByIdAndDeletedAtIsNull(handover.getNewContractId())
                    .filter(c -> c.getStatus() == ContractStatus.PENDING_HANDOVER)
                    .ifPresent(c -> {
                        c.setStatus(ContractStatus.CANCELLED);
                        c.setCancelledAt(LocalDateTime.ofInstant(clock.instant(), clock.getZone()));
                        billingContractRepository.save(c);
                    });
        }
    }

    /**
     * AC-20 の再要求を作って他の候補 ADMIN へ通知する（{@link #finalizeFailure} と同一 TX）。
     *
     * <p>作成要件は通常の作成入口と同じものを {@link #validateRenewalEligibility} で検証する。
     * <b>「旧 payer が退会申請中か」は要件にしない</b>——通常の {@code requestHandover} が
     * 退会を要件にしていない以上、これを課すと<b>対話 API から始めた正当な引継</b>で
     * 追加認証が失敗したときに、他 ADMIN が居ても再要求が作られなくなる（4巡目の指摘）。</p>
     */
    private void createRenewalRequest(BillingPayerHandoverRequestEntity handover) {
        List<Long> others = validateRenewalEligibility(handover);
        if (others.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        BillingPayerHandoverRequestEntity renewed = BillingPayerHandoverRequestEntity.builder()
                .oldContractId(handover.getOldContractId())
                .scopeKind(handover.getScopeKind())
                .scopeId(handover.getScopeId())
                .oldPayerUserId(handover.getOldPayerUserId())
                .status(PayerHandoverStatus.REQUESTED)
                .requestedAt(now)
                .expiresAt(now.plus(BillingPayerHandoverService.ACCEPTANCE_GRACE))
                .build();
        UUID renewedId;
        try {
            renewedId = handoverRequestRepository.saveAndFlush(renewed).getId();
        } catch (DataIntegrityViolationException e) {
            // 既に別経路が同じ旧契約への進行中要求を作っていた（生成列 + UNIQUE が物理拒否）。
            log.warn("柱③-B: 再試行用の新しい引継要求は既に存在するため作成しません oldContractId={}",
                    handover.getOldContractId(), e);
            return;
        }
        eventPublisher.publishEvent(new BillingPayerHandoverNotificationEvent(
                BillingPayerHandoverNotificationKind.HANDOVER_REQUESTED,
                renewedId, handover.getScopeKind(), handover.getScopeId(),
                others, handover.getOldPayerUserId()));
        log.warn("柱③-B: 承諾可能な新しい要求を作って他 ADMIN へ再通知しました"
                        + " failedHandoverRequestId={}, renewedHandoverRequestId={}, 再通知先={}",
                handover.getId(), renewedId, others.size());
    }

    /**
     * 再要求を作ってよいかを、<b>通常の作成入口と同じ要件</b>で検証する（4巡目の指摘）。
     *
     * <p>検証するのは「旧契約が今も引継可能か（PSP 紐付あり・{@code PAST_DUE} でない・
     * <b>旧期末まで認証期限＋期末手前の余裕が残っているか</b>）」と「引継先候補が居るか」。
     * 猶予が足りない要求を作っても、承諾された後に次の夜次処理より先に期末へ到達して
     * 同じ穴を再生産するだけである。</p>
     *
     * @return 通知すべき候補 ADMIN（作成してはならない場合は空リスト）
     */
    private List<Long> validateRenewalEligibility(BillingPayerHandoverRequestEntity handover) {
        BillingContractEntity oldContract = billingContractRepository
                .findByIdAndDeletedAtIsNull(handover.getOldContractId()).orElse(null);
        if (oldContract == null
                || oldContract.getPspSubscriptionRef() == null
                || oldContract.getCurrentPeriodEnd() == null
                || oldContract.getStatus() == ContractStatus.PAST_DUE) {
            log.info("柱③-B: 旧契約が引継可能な状態でないため再要求を作成しません handoverRequestId={}",
                    handover.getId());
            return List.of();
        }
        Instant oldPeriodEnd = toInstant(oldContract.getCurrentPeriodEnd());
        if (oldPeriodEnd.isBefore(clock.instant()
                .plus(BillingPayerHandoverService.PENDING_SETUP_INTENT_DEADLINE)
                .plus(BillingPayerHandoverService.PERIOD_END_SAFETY_MARGIN))) {
            log.warn("柱③-B: 旧期末までの猶予が不足しているため再要求を作成しません"
                            + "（purge の期末解約フォールバックへ渡る）handoverRequestId={}, oldPeriodEnd={}",
                    handover.getId(), oldPeriodEnd);
            return List.of();
        }
        List<Long> others = candidateResolver
                .candidateAdminUserIds(handover.getScopeKind(), handover.getScopeId(),
                        handover.getOldPayerUserId())
                .stream()
                .filter(id -> !id.equals(handover.getNewPayerUserId()))
                .toList();
        if (others.isEmpty()) {
            log.info("柱③-B: 他の引継先候補が居ないため再要求・再通知は行いません handoverRequestId={}",
                    handover.getId());
        }
        return others;
    }

    /** 後始末を再試行するために必要な参照を読み出す（{@code FAILED} かつ後始末未了の行のみ）。 */
    @Transactional(readOnly = true)
    public FailureCleanupTarget loadFailureCleanupTarget(UUID handoverRequestId) {
        BillingPayerHandoverRequestEntity handover =
                handoverRequestRepository.findById(handoverRequestId).orElse(null);
        if (handover == null || handover.getStatus() != PayerHandoverStatus.FAILING_CLEANUP) {
            return null;
        }
        String oldSubscriptionRef = billingContractRepository
                .findByIdAndDeletedAtIsNull(handover.getOldContractId())
                .map(BillingContractEntity::getPspSubscriptionRef)
                .orElse(null);
        // null は既定（差し戻す・再通知する）。V207 以前に作られた行との互換。
        boolean revert = !Boolean.FALSE.equals(handover.getCleanupRevertOldCancel());
        boolean renotify = !Boolean.FALSE.equals(handover.getCleanupRenotify());
        return new FailureCleanupTarget(handover.getId(),
                revert ? oldSubscriptionRef : null,
                handover.getPspNewSubscriptionRef(), revert, renotify, handover.getCleanupRevertApprovalId());
    }

    /**
     * 新サブスクの {@code pending_setup_intent} が解決済みであることを記録する
     * （PR-4 Codex検分3巡目 P1-3・V205）。
     *
     * <p>以後この行は {@code SWITCHING} 滞留の抽出対象から外れる。認証完了は Stripe 側で
     * 一度成立すると覆らないため、確認済みの行を毎晩拾い直す意味は無く、拾い続けると
     * 実行件数の上限を埋めて<b>認証未解決の行を飢餓させる</b>。</p>
     */
    @Transactional
    public void markSetupIntentVerified(UUID handoverRequestId) {
        handoverRequestRepository.findByIdForUpdate(handoverRequestId).ifPresent(handover -> {
            if (handover.getSetupIntentVerifiedAt() == null) {
                handover.setSetupIntentVerifiedAt(clock.instant());
                handoverRequestRepository.save(handover);
            }
        });
    }

    /**
     * {@code MANUAL_INTERVENTION} へ倒す（設計書 §3.6.2・AC-35・R5-P1-1/2）。
     *
     * <p><b>非終端</b>のため {@code open_old_contract_id} は値を保持し続け、同一契約への新規引継要求は
     * 運用者の {@code RESUME} まで物理的にブロックされる（人手対応中の二重進行を防ぐ意図的な設計）。</p>
     */
    /**
     * 退会取消により {@code REQUESTED} を {@code FAILED} へ終端化する
     * （設計書 §4.2 遷移表「{@code REQUESTED → FAILED}（退会取消時）」・Codex 検分1巡目 P1-3）。
     *
     * <p>終端化しないと {@code REQUESTED} 行が残り続け、生成列 {@code open_old_contract_id} と
     * {@code uk_bphr_open_old_contract} が<b>同一契約への次の引継要求をブロックし続ける</b>
     * （猶予14日が切れて {@code EXPIRED} になるまで塞がる）。</p>
     *
     * <p>{@code REQUIRES_NEW}: 呼び出し元は {@code AFTER_COMMIT} リスナーであり、また1件の失敗で
     * 他の要求の終端化を巻き添えにしないため、要求ごとに独立したトランザクションで確定させる。</p>
     *
     * <p>{@code ACCEPTED} 以降は対象にしない。承諾済みの引継は新 payer 側で既に支払い手段の検証や
     * 新サブスク作成が進んでおり、退会取消だけを根拠に機械的に巻き戻すと Stripe 側と乖離する
     * （設計書 §3.6 の状態機械に従い、通常の期限・切替判定に委ねる）。</p>
     *
     * @return 実際に {@code FAILED} へ倒したら true（既に状態が変わっていたら false）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean failRequestedOnWithdrawalCancelled(UUID handoverRequestId, Long oldPayerUserId) {
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        if (handover.getStatus() != PayerHandoverStatus.REQUESTED
                || !oldPayerUserId.equals(handover.getOldPayerUserId())) {
            return false;
        }

        // 【要】作成側と同じく、行ロックを保持したまま処理時点の真値を確かめる（Codex 検分3巡目 P1-4）。
        // これが無いと「取消 → 再退会 → 新しい世代の REQUESTED を作成 → 旧世代の取消イベントが到着」で、
        // 古いイベントが【新しい退会の引継要求】を FAILED にしてしまう。退会申請中なら何もしない。
        // 【ロック版必須】非ロック読み取りだと「取消済みを読む → 再退会が commit」と競合し、
        //   新しい世代の REQUESTED を取りこぼして終端化してしまう（Codex 検分5巡目 P1-1）。
        if (withdrawalStateQueryService.lockAndFindPendingWithdrawalAttempt(oldPayerUserId)
                .isPresent()) {
            log.info("柱③-B: 処理時点で再び退会申請中のため引継要求を終端化しません "
                    + "handoverRequestId={}, oldPayerUserId={}", handoverRequestId, oldPayerUserId);
            return false;
        }

        handover.setStatus(PayerHandoverStatus.FAILED);
        handoverRequestRepository.save(handover);
        return true;
    }

    @Transactional
    public boolean markManualIntervention(UUID handoverRequestId) {
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        // ★期待元状態つき CAS（P1-4）。終端（COMPLETED/FAILED/EXPIRED）や
        //   既に MANUAL_INTERVENTION の行を再び倒して通知を二重に飛ばさない。
        if (handover.getStatus() != PayerHandoverStatus.SWITCHING
                && handover.getStatus() != PayerHandoverStatus.PARTIALLY_COMPLETED) {
            log.warn("柱③-B: MANUAL_INTERVENTION へ倒せる状態ではないため状態を変更しません"
                    + " handoverRequestId={}, status={}", handoverRequestId, handover.getStatus());
            return false;
        }
        handover.setStatus(PayerHandoverStatus.MANUAL_INTERVENTION);
        handoverRequestRepository.save(handover);

        // §3.6.2「アラート先」: ADMIN（当該スコープの管理者）と運用チームの双方へ即時通知する。
        // 運用チーム向けは既存の運用アラート基盤（ERROR ログ集約）へ、ADMIN 向けは通知基盤へ流す。
        // 通知は publish のみ（配送は AFTER_COMMIT リスナー）。この状態は非終端であり、
        // 誰も気づかなければ引継が永久に止まったまま旧契約への課金が続くため、黙って倒してはならない。
        List<Long> recipients = candidateResolver.candidateAdminUserIds(
                handover.getScopeKind(), handover.getScopeId(), handover.getOldPayerUserId());
        if (!recipients.isEmpty()) {
            eventPublisher.publishEvent(new BillingPayerHandoverNotificationEvent(
                    BillingPayerHandoverNotificationKind.MANUAL_INTERVENTION_REQUIRED,
                    handover.getId(), handover.getScopeKind(), handover.getScopeId(),
                    recipients, handover.getNewPayerUserId()));
        }
        log.error("柱③-B: 引継を MANUAL_INTERVENTION へ倒しました（運用者の RESUME 待ち）"
                        + " handoverRequestId={}, scope={}/{}, oldContractId={}, 通知先ADMIN数={}",
                handover.getId(), handover.getScopeKind(), handover.getScopeId(),
                handover.getOldContractId(), recipients.size());
        return true;
    }

    // ============================================================
    // 夜次照合（AC-34）と RESUME（AC-37）— PR-4
    // ============================================================

    /**
     * {@code cancel_at_period_end} の設定が確認できていない行の照合対象を読み出す
     * （設計書 §3.6.1(a)・AC-34）。対象外なら {@code null}。
     *
     * <p>旧サブスク参照が引けない行は照合しようがないため対象外とする（別途 ERROR ログで上申済み）。</p>
     */
    @Transactional(readOnly = true)
    public CancelScheduleTarget loadCancelScheduleTarget(UUID handoverRequestId) {
        BillingPayerHandoverRequestEntity handover =
                handoverRequestRepository.findById(handoverRequestId).orElse(null);
        if (handover == null || handover.getOldCancelScheduledAt() != null) {
            return null;
        }
        if (handover.getStatus() != PayerHandoverStatus.SWITCHING
                && handover.getStatus() != PayerHandoverStatus.PARTIALLY_COMPLETED) {
            return null;
        }
        BillingContractEntity oldContract = billingContractRepository
                .findByIdAndDeletedAtIsNull(handover.getOldContractId()).orElse(null);
        if (oldContract == null || oldContract.getPspSubscriptionRef() == null) {
            return null;
        }
        return new CancelScheduleTarget(handover.getId(), oldContract.getPspSubscriptionRef(),
                handover.getAcceptedAt());
    }

    /**
     * {@code SWITCHING} のまま滞留している引継の照合対象を読み出す
     * （設計書 §5.5 ④・AC-20・PR-4 Codex検分1巡目 P1-6）。対象外なら {@code null}。
     *
     * <p><b>なぜ旧期末を待ってはいけないか</b>: {@code pending_setup_intent}（SCA/3DS 未完了）の
     * 最終確定を旧期末到達時まで先送りすると、その時点で旧サブスクは既に
     * {@code cancel_at_period_end=true} で終了しており、{@code FAILED} に倒して差し戻しても
     * <b>旧契約の継続を復旧できない</b>。設計書が「一定時間（既定24時間）認証未完了なら
     * {@code FAILED} とし他 ADMIN へ再通知」と定めるのは、期末より前に決着させるためである。</p>
     */
    @Transactional(readOnly = true)
    public StalledSwitchingTarget loadStalledSwitchingTarget(UUID handoverRequestId) {
        BillingPayerHandoverRequestEntity handover =
                handoverRequestRepository.findById(handoverRequestId).orElse(null);
        if (handover == null
                || handover.getStatus() != PayerHandoverStatus.SWITCHING
                || handover.getPspNewSubscriptionRef() == null) {
            return null;
        }
        String oldSubscriptionRef = billingContractRepository
                .findByIdAndDeletedAtIsNull(handover.getOldContractId())
                .map(BillingContractEntity::getPspSubscriptionRef)
                .orElse(null);
        return new StalledSwitchingTarget(handover.getId(), oldSubscriptionRef,
                handover.getPspNewSubscriptionRef(), handover.getAcceptedAt(),
                handover.getNewPayerUserId());
    }

    /**
     * 追加認証が期限内に完了しなかった引継の<b>失敗確定の権利を取る</b>
     * （設計書 §5.5 ④・AC-20・PR-4 Codex検分3巡目 P1-1/P1-2）。
     *
     * <p>Stripe の後始末と再通知は本メソッドの<b>後</b>で行う（{@link #finalizeFailure}）。
     *
     * <p>再通知は「複数 ADMIN がいる場合のみ再トライ」という設計書の定めに対応する。
     * 終端化により生成列 {@code open_old_contract_id} が NULL になるため、
     * 通知を受けた別 ADMIN は<b>新しい引継要求を作れる状態に戻っている</b>
     * （終端化しないまま通知だけ送っても、UNIQUE 制約が次の要求を塞いだままで意味がない）。</p>
     *
     * @return 実際に終端化＋再通知したなら {@code true}
     */
    @Transactional
    public boolean failStalledSwitchingAndRenotify(UUID handoverRequestId) {
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        // 期待元状態つき CAS（2巡目 P1-2）。
        if (handover.getStatus() != PayerHandoverStatus.SWITCHING) {
            return false;
        }
        // ★終端化ではなく FAILING_CLEANUP（非終端）を取る（4巡目）。
        //   Stripe の後始末が成功したことを確認してから finalizeFailure で終端化する。
        handover.setStatus(PayerHandoverStatus.FAILING_CLEANUP);
        // この経路の方針は「旧を継続へ差し戻し、他 ADMIN へ再通知する」（AC-20）。
        handover.setCleanupRevertOldCancel(true);
        handover.setCleanupRenotify(true);
        handoverRequestRepository.saveAndFlush(handover);
        log.warn("柱③-B: 追加認証が期限内に完了しなかったため失敗確定の権利を取りました"
                + "（Stripe の後始末と再要求は後続）handoverRequestId={}", handoverRequestId);
        return true;
    }



    /**
     * 猶予期限を過ぎたまま誰にも承諾されていない引継要求を {@code EXPIRED} で終端化する
     * （設計書 §5.3・§5.5 ⑤・AC-21・PR-4）。
     *
     * <p>Stripe には一切触れていない状態（{@code psp_new_subscription_ref IS NULL} かつ
     * {@code REQUESTED}／{@code REQUIRES_PAYMENT_METHOD}）だけを対象にするため、
     * 照合なしで安全に終端化できる。終端化により生成列 {@code open_old_contract_id} が NULL になり、
     * §5.4 で止められていた purge の期末解約フォールバックへ処理が渡る（＝旧 payer の課金を止められる）。</p>
     *
     * <p><b>冪等・レース安全</b>: 行ロックを取り直してから状態と期限を<b>再検証</b>する。
     * 抽出と終端化の間に承諾が成立していれば no-op で終わる（承諾を横から潰さない）。</p>
     *
     * @return 実際に終端化したなら {@code true}
     */
    @Transactional
    public boolean expireOverdueUnaccepted(UUID handoverRequestId, Instant now) {
        BillingPayerHandoverRequestEntity handover =
                handoverRequestRepository.findByIdForUpdate(handoverRequestId).orElse(null);
        if (handover == null
                || handover.getPspNewSubscriptionRef() != null
                || handover.getExpiresAt().isAfter(now)) {
            return false;
        }
        if (handover.getStatus() != PayerHandoverStatus.REQUESTED
                && handover.getStatus() != PayerHandoverStatus.REQUIRES_PAYMENT_METHOD) {
            return false;
        }
        handover.setStatus(PayerHandoverStatus.EXPIRED);
        handoverRequestRepository.save(handover);
        log.warn("柱③-B: 猶予期限を過ぎても承諾されなかった引継要求を EXPIRED で終端化しました"
                        + "（purge の期末解約フォールバックへ渡る）handoverRequestId={}, oldContractId={}",
                handoverRequestId, handover.getOldContractId());
        return true;
    }

    /**
     * {@code RESUME} の前提を<b>行ロック下で</b>検証し、Stripe 操作に必要な参照を返す
     * （設計書 §3.6.2・AC-37）。
     *
     * <p>認可は承諾 API と同じ二層（HTTP 層の {@code @PreAuthorize} ＋ ここでの
     * {@code requireCanManage}）。スコープ越境は存在自体を明かさず 404 で畳む。</p>
     *
     * @throws BusinessException {@code HANDOVER_NOT_FOUND}（不存在・越境）/
     *                           {@code HANDOVER_NOT_RESUMABLE}（{@code MANUAL_INTERVENTION} 以外）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    ResumeContext loadResumeContext(EntitlementScopeKind scopeKind, Long scopeId,
            UUID handoverRequestId, LockedActor actor) {

        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        requireSameScope(handover, scopeKind, scopeId);
        billingOperationAuthorizer.requireCanManageForLockedActor(actor, scopeKind, scopeId);

        // ★RESUME は MANUAL_INTERVENTION 専用の出口である（§3.6.2 遷移表）。
        //   他状態から呼べると、正常に進行中の引継を人手で SWITCHING/FAILED へ飛ばせてしまう。
        if (handover.getStatus() != PayerHandoverStatus.MANUAL_INTERVENTION) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_RESUMABLE);
        }

        String oldSubscriptionRef = billingContractRepository
                .findByIdAndDeletedAtIsNull(handover.getOldContractId())
                .map(BillingContractEntity::getPspSubscriptionRef)
                .orElse(null);
        return new ResumeContext(handover.getId(), oldSubscriptionRef,
                handover.getPspNewSubscriptionRef());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    void resumeToSwitching(EntitlementScopeKind kind, Long scopeId, UUID id, LockedActor actor) {
        var handover = lockOrThrow(id);
        requireSameScope(handover, kind, scopeId);
        billingOperationAuthorizer.requireCanManageForLockedActor(actor, kind, scopeId);
        resumeToSwitching(handover);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    boolean reserveManualFailure(EntitlementScopeKind kind, Long scopeId, UUID id, LockedActor actor) {
        var handover = lockOrThrow(id);
        requireSameScope(handover, kind, scopeId);
        billingOperationAuthorizer.requireCanManageForLockedActor(actor, kind, scopeId);
        return markFailedPendingCleanup(handover, List.of(PayerHandoverStatus.MANUAL_INTERVENTION), false, false);
    }

    /** 承認画面の見積用。確定時は予約側で権限とこのスナップショットをロック下に再照合する。 */
    // レプリカの遅延と先行SELECTのスナップショットで廃止済み権限を読み戻さない。DMLは行わない。
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RevertContext loadRevertContext(EntitlementScopeKind kind, Long scopeId, UUID handoverId,
                                          Long actorId) {
        var handover = handoverRequestRepository.findById(handoverId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));
        requireSameScope(handover, kind, scopeId);
        billingOperationAuthorizer.requireCanPreviewHandoverReversion(actorId, kind, scopeId);
        boolean replacing = requireRevertableStatus(handover);
        var old = billingContractRepository.findByIdAndDeletedAtIsNull(handover.getOldContractId())
                .orElseThrow(BillingHandoverRevertApproval::required);
        return revertContext(handover, old, replacing);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    ResumeContext reserveApprovedReversion(EntitlementScopeKind kind, Long scopeId, UUID handoverId,
                                           LockedActor actor, BillingHandoverRevertApproval approval) {
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverId);
        RevertContext current = requireRevertContext(handover, kind, scopeId, actor);
        if (!actor.id().equals(approval.actor().userId()) || !current.equals(approval.context()) || approval.id() == null
                || !current.subscriptionRef().equals(approval.quote().subscriptionId())
                || !current.customerRef().equals(approval.quote().customerId())) {
            throw BillingHandoverRevertApproval.required();
        }
        approvals.consume(approval.id(), approval.binding(kind, scopeId, handoverId));
        handover.setStatus(PayerHandoverStatus.FAILING_CLEANUP);
        handover.setCleanupRevertOldCancel(true);
        handover.setCleanupRenotify(false);
        handover.setCleanupRevertApprovalId(approval.id());
        handover.setCleanupRevertApproverUserId(approval.actor().userId());
        handover.setCleanupRevertSubscriptionRef(current.subscriptionRef());
        handover.setCleanupRevertCustomerRef(current.customerRef());
        handover.setCleanupRevertDispatched(false);
        handover.setCleanupRevertReapprovalRequired(false);
        handover.setCleanupRevertNextChargeAt(approval.nextChargeAt());
        handover.setCleanupRevertQuoteHash(approvalContents.hash(
                BillingHandoverRevertApproval.quoteContents(approval.quote(), approval.nextChargeAt())));
        handoverRequestRepository.save(handover);
        return new ResumeContext(handoverId, current.subscriptionRef(), handover.getPspNewSubscriptionRef());
    }

    private RevertContext requireRevertContext(BillingPayerHandoverRequestEntity handover,
                                               EntitlementScopeKind kind, Long scopeId, LockedActor actor) {
        requireSameScope(handover, kind, scopeId);
        billingOperationAuthorizer.requireCanManageForLockedActor(actor, kind, scopeId);
        boolean replacing = requireRevertableStatus(handover);
        var old = billingContractRepository.findByIdForUpdate(handover.getOldContractId())
                .filter(contract -> contract.getDeletedAt() == null)
                .orElseThrow(BillingHandoverRevertApproval::required);
        return revertContext(handover, old, replacing);
    }

    private boolean requireRevertableStatus(BillingPayerHandoverRequestEntity handover) {
        boolean replacing = handover.getStatus() == PayerHandoverStatus.FAILING_CLEANUP
                && handover.getCleanupRevertApprovalId() != null
                && Boolean.TRUE.equals(handover.getCleanupRevertOldCancel())
                && Boolean.FALSE.equals(handover.getCleanupRenotify())
                && Boolean.FALSE.equals(handover.getCleanupRevertDispatched())
                && Boolean.TRUE.equals(handover.getCleanupRevertReapprovalRequired());
        if (handover.getStatus() != PayerHandoverStatus.MANUAL_INTERVENTION && !replacing) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_RESUMABLE);
        }
        return replacing;
    }

    private RevertContext revertContext(BillingPayerHandoverRequestEntity handover,
                                        BillingContractEntity old, boolean replacing) {
        if (old.getPspSubscriptionRef() == null || old.getPspCustomerRef() == null
                || (replacing && (!old.getPspSubscriptionRef().equals(handover.getCleanupRevertSubscriptionRef())
                    || !old.getPspCustomerRef().equals(handover.getCleanupRevertCustomerRef())))) {
            throw BillingHandoverRevertApproval.required();
        }
        return new RevertContext(old.getId(), old.getVersion(), old.getPspSubscriptionRef(),
                old.getPspCustomerRef(), handover.getUpdatedAt(), handover.getCleanupRevertApprovalId());
    }

    /** 認可の前に対象外の scope を隠す。本照合は確定側で行ロック後にも行う。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    void requireHandoverScope(EntitlementScopeKind kind, Long scopeId, UUID handoverId) {
        var handover = handoverRequestRepository.findById(handoverId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));
        requireSameScope(handover, kind, scopeId);
    }

    /** ロックすべき承認者の先読み。確定側で同じ世代と承認者を再確認する。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Optional<PendingReversion> loadPendingReversion(UUID handoverId, UUID approvalId) {
        return handoverRequestRepository.findById(handoverId)
                .filter(handover -> isUnsentReversion(handover, approvalId))
                .map(handover -> new PendingReversion(handover.getCleanupRevertApproverUserId()));
    }

    record PendingReversion(Long approver) { }
    enum RevertAdvance { UNCHANGED, REAPPROVAL_REQUIRED, DISPATCH_RESERVED }

    /** Stripe に送る権利と、条件変動で再承認を待つ遷移は同じ未送信世代を競う。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    RevertAdvance advanceUnsentReversion(UUID handoverId, UUID approvalId, Long expectedApprover, LockedActor actor) {
        var handover = lockOrThrow(handoverId);
        if (!isUnsentReversion(handover, approvalId)
                || !Objects.equals(expectedApprover, handover.getCleanupRevertApproverUserId())) {
            return RevertAdvance.UNCHANGED;
        }
        boolean awaitingApproval = actor == null
                || !actor.id().equals(expectedApprover)
                || !billingOperationAuthorizer.canManageForLockedActor(
                        actor, handover.getScopeKind(), handover.getScopeId());
        if (!awaitingApproval && !matchesRevertContractForUpdate(handover)) {
            return RevertAdvance.UNCHANGED;
        }
        handover.setCleanupRevertReapprovalRequired(awaitingApproval);
        handover.setCleanupRevertDispatched(!awaitingApproval);
        handover.setCleanupRevertApproverUserId(null);
        handoverRequestRepository.save(handover);
        return awaitingApproval ? RevertAdvance.REAPPROVAL_REQUIRED : RevertAdvance.DISPATCH_RESERVED;
    }

    static boolean isUnsentReversion(BillingPayerHandoverRequestEntity handover, UUID approvalId) {
        return handover.getStatus() == PayerHandoverStatus.FAILING_CLEANUP
                && approvalId.equals(handover.getCleanupRevertApprovalId())
                && Boolean.FALSE.equals(handover.getCleanupRevertDispatched())
                && !Boolean.TRUE.equals(handover.getCleanupRevertReapprovalRequired());
    }

    /** AFTER_COMMIT の退会処理から呼ぶ。未送信の承認は再承認待ちにし、承認者との参照を消す。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void purgeRevertApprover(Long userId) {
        handoverRequestRepository.clearRevertApprover(userId, PayerHandoverStatus.FAILING_CLEANUP, clock.instant());
    }

    private boolean matchesRevertContractForUpdate(BillingPayerHandoverRequestEntity handover) {
        return billingContractRepository.findByIdForUpdate(handover.getOldContractId())
                .filter(old -> Objects.equals(old.getPspSubscriptionRef(), handover.getCleanupRevertSubscriptionRef()))
                .filter(old -> Objects.equals(old.getPspCustomerRef(), handover.getCleanupRevertCustomerRef()))
                .isPresent();
    }

    @Transactional(readOnly = true)
    public Optional<RevertIntent> loadRevertIntent(UUID handoverId) {
        return handoverRequestRepository.findById(handoverId)
                .filter(handover -> handover.getCleanupRevertApprovalId() != null)
                .map(handover -> new RevertIntent(handover.getCleanupRevertApprovalId(),
                        handover.getCleanupRevertSubscriptionRef(), handover.getCleanupRevertCustomerRef(),
                        handover.getCleanupRevertQuoteHash(), handover.getCleanupRevertDispatched(),
                        Boolean.TRUE.equals(handover.getCleanupRevertReapprovalRequired()),
                        approvedRevertPeriodEnd(handover)));
    }

    private Instant approvedRevertPeriodEnd(BillingPayerHandoverRequestEntity handover) {
        if (handover.getCleanupRevertNextChargeAt() != null) {
            return handover.getCleanupRevertNextChargeAt();
        }
        // 移行前の送信結果の照合には、同じ契約に保持中の期末を使う。
        return billingContractRepository.findByIdAndDeletedAtIsNull(handover.getOldContractId())
                .map(BillingContractEntity::getCurrentPeriodEnd)
                .map(this::toInstant)
                .orElse(null);
    }

    public record RevertContext(UUID contractId, Long contractVersion, String subscriptionRef,
                                String customerRef, Instant handoverUpdatedAt, UUID previousApprovalId) { }

    public record RevertIntent(UUID approvalId, String subscriptionRef, String customerRef, String quoteHash,
                               Boolean dispatched, boolean requiresReapproval, Instant nextChargeAt) { }

    /**
     * {@code RESUME → 切替再試行}: {@code MANUAL_INTERVENTION} から {@code SWITCHING} へ戻す
     * （設計書 §3.6.2 出口(i)・AC-37）。
     *
     * <p>戻したあとの再評価は切替バッチが行う（本メソッドは切替TXを実行しない）。運用者が
     * Stripe 側の実データを解消済みであれば、次回の切替バッチが実行前チェックを通して切り替える。</p>
     */
    private void resumeToSwitching(BillingPayerHandoverRequestEntity handover) {
        if (handover.getStatus() != PayerHandoverStatus.MANUAL_INTERVENTION) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_RESUMABLE);
        }
        handover.setStatus(PayerHandoverStatus.SWITCHING);
        handoverRequestRepository.save(handover);
        log.info("柱③-B: 運用者の RESUME により引継を SWITCHING へ戻しました handoverRequestId={}",
                handover.getId());
    }

    /**
     * ローカル切替TX（設計書 §3.1・§3.6 (b)・AC-6/AC-27）。
     *
     * <p><b>Stripe API 呼び出しを一切含まない</b>。Stripe 側は承諾確定（{@code checkout.session.completed}）
     * の時点で {@code cancel_at_period_end=true} が設定済みであり確定しているため、ここで行うのは
     * ローカル DB 操作だけである。</p>
     *
     * <p><b>旧 pointer の物理 DELETE と新 pointer の INSERT を同一トランザクションで行う</b>ことが、
     * entitlement 空白ゼロ・二重付与ゼロの根拠である（DB トランザクションの原子性のみに依存する）。
     * <b>分割してはならない。</b></p>
     */
    @Transactional
    public boolean executeSwitchTx(UUID handoverRequestId) {
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);

        // ★【行ロック取得後の状態再検証】（PR-4 Codex検分1巡目 P1-4）
        //   loadSwitchContext 〜 Stripe 照会の間は行ロックを保持していない（外部 API を
        //   ロック保持中の tx に抱えない設計の裏返し）。したがって、ここへ到達した時点で
        //   別経路が既に切替を完了している可能性がある。状態を見ずに pointer を INSERT すると
        //   uk_acp_slot 違反となり、呼び出し側の失敗補償が
        //   【COMPLETED（終端）を PARTIALLY_COMPLETED（非終端）へ引き戻す】。
        //   終端に達した引継が再試行対象へ戻り、以後のバッチが同じ対象を延々と拾い続ける。
        //   ShedLock は lockAtMostFor 超過や webhook 等の他経路との競合に対する fencing にはならない。
        if (handover.getStatus() == PayerHandoverStatus.COMPLETED) {
            log.info("柱③-B: 既に切替完了済みのため冪等 no-op とします handoverRequestId={}", handoverRequestId);
            return false;
        }
        if (handover.getStatus() != PayerHandoverStatus.SWITCHING
                && handover.getStatus() != PayerHandoverStatus.PARTIALLY_COMPLETED) {
            log.warn("柱③-B: 切替可能な状態ではないため切替TXを実行しません handoverRequestId={}, status={}",
                    handoverRequestId, handover.getStatus());
            return false;
        }

        BillingContractEntity oldContract = billingContractRepository
                .findByIdAndDeletedAtIsNull(handover.getOldContractId())
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));
        BillingContractEntity newContract = billingContractRepository
                .findByIdAndDeletedAtIsNull(handover.getNewContractId())
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));

        String slotAddonKey = oldContract.getContractKind() == ContractKind.ADDON
                ? oldContract.getFeatureKey() : "";

        // ① 旧 pointer を物理 DELETE（contract_id 一致条件つき。切替後に届く旧 webhook が
        //    新 pointer を消してしまう P0-3 の穴を、削除側でも同じ条件に揃える）。
        activeContractPointerRepository.hardDeleteBySlotAndContractId(
                oldContract.getScopeKind(), oldContract.getScopeId(),
                oldContract.getContractKind(), slotAddonKey, oldContract.getId());

        // ② 新 pointer を INSERT（①と同一トランザクション。ここを分けると entitlement に空白が生じる）。
        activeContractPointerRepository.saveAndFlush(ActiveContractPointerEntity.builder()
                .scopeKind(newContract.getScopeKind())
                .scopeId(newContract.getScopeId())
                .contractKind(newContract.getContractKind())
                .addonFeatureKey(slotAddonKey)
                .contractId(newContract.getId())
                .organizationId(newContract.getOrganizationId())
                .build());

        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), clock.getZone());
        oldContract.setStatus(ContractStatus.CANCELLED);
        oldContract.setCancelledAt(now);
        billingContractRepository.save(oldContract);

        newContract.setStatus(ContractStatus.ACTIVE);
        newContract.setPspSubscriptionRef(handover.getPspNewSubscriptionRef());
        billingContractRepository.save(newContract);

        handover.setStatus(PayerHandoverStatus.COMPLETED);
        handover.setCompletedAt(clock.instant());
        handoverRequestRepository.save(handover);
        return true;
    }

    /**
     * ローカル切替TX の DB 書き込みだけが失敗した状態（設計書 §3.5 再定義）。
     *
     * <p><b>非終端</b>であり夜次バッチのリトライ対象。Stripe 側は既に確定済み（旧は期末で終わる）なので、
     * リトライは「pointer 付替え＋状態遷移」という冪等な操作の再実行で足りる。
     * <b>終端扱いにしてはならない</b>（リトライ経路から外れて宙ぶらりんになる）。</p>
     */
    @Transactional
    public boolean markPartiallyCompleted(UUID handoverRequestId) {
        BillingPayerHandoverRequestEntity handover = lockOrThrow(handoverRequestId);
        // ★期待元状態つき CAS（P1-4）: 失敗補償が【終端状態を上書きしない】ことを構造的に保証する。
        //   並行実行の一方が COMPLETED にした後に、もう一方の失敗補償がここへ来る経路が実在する。
        if (handover.getStatus() != PayerHandoverStatus.SWITCHING
                && handover.getStatus() != PayerHandoverStatus.PARTIALLY_COMPLETED) {
            log.warn("柱③-B: PARTIALLY_COMPLETED へ倒せる状態ではないため状態を変更しません"
                    + " handoverRequestId={}, status={}", handoverRequestId, handover.getStatus());
            return false;
        }
        handover.setStatus(PayerHandoverStatus.PARTIALLY_COMPLETED);
        handoverRequestRepository.save(handover);
        return true;
    }

    // ============================================================
    // 内部ヘルパ
    // ============================================================

    /**
     * 旧期末までの猶予が残っていることを要求する（PR-4 Codex検分3巡目 P1-4・4巡目）。
     *
     * <p>要求は14日間有効なので、作成時の検証だけでは足りない（作成時に31時間あった契約でも
     * 24時間後に承諾すれば残り7時間）。{@code expires_at} しか見ないと<b>旧期末を過ぎていても
     * 承諾できて</b>しまい、期末後の {@code cancel_at_period_end=false} は終了済みサブスクを
     * 復旧できないため「期末より前に {@code FAILED} として差し戻す」という安全条件が成立しない。</p>
     */
    private void requirePeriodEndHeadroom(BillingContractEntity oldContract, UUID handoverRequestId) {
        if (oldContract.getCurrentPeriodEnd() == null
                || oldContract.getPspSubscriptionRef() == null
                || oldContract.getStatus() == ContractStatus.PAST_DUE) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
        Instant oldPeriodEnd = toInstant(oldContract.getCurrentPeriodEnd());
        Instant deadline = clock.instant()
                .plus(BillingPayerHandoverService.PENDING_SETUP_INTENT_DEADLINE)
                .plus(BillingPayerHandoverService.PERIOD_END_SAFETY_MARGIN);
        if (oldPeriodEnd.isBefore(deadline)) {
            log.info("柱③-B: 旧期末までの猶予が不足しているため承諾を拒否します"
                            + " handoverRequestId={}, oldPeriodEnd={}, 必要={}",
                    handoverRequestId, oldPeriodEnd, deadline);
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
    }

    private BillingPayerHandoverRequestEntity lockOrThrow(UUID handoverRequestId) {
        return handoverRequestRepository.findByIdForUpdate(handoverRequestId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));
    }

    /** スコープ越境は存在自体を明かさず 404 で畳む（既存 {@code loadContractInScope} と同流儀）。 */
    private void requireSameScope(
            BillingPayerHandoverRequestEntity handover, EntitlementScopeKind scopeKind, Long scopeId) {
        if (handover.getScopeKind() != scopeKind || !handover.getScopeId().equals(scopeId)) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND);
        }
    }

    /**
     * 承諾者が「対象スコープの<b>他</b> ADMIN」であることを要求する（設計書 §5.6・Codex検分1巡目 P1-2）。
     *
     * <p>判定は申請時に通知先を決めたのと同一の {@link BillingPayerHandoverCandidateResolver} に委ね、
     * 「通知を受け取る者」と「承諾できる者」が常に同じ集合であることを保証する。
     * スコープの一致と管理権限は呼び出し側で検証済みであり、契約の存在は既に相手に見えているため、
     * ここは 404 で畳まず 403（{@code HANDOVER_NOT_ELIGIBLE_ACCEPTOR}）を返す。</p>
     */
    /**
     * 承諾を受け付けてよい状態かを検証する（設計書 §3.6・Codex検分3巡目 P1）。
     *
     * <p>通常の入口は {@code REQUESTED}（新規・巻き戻し後）と {@code REQUIRES_PAYMENT_METHOD}（差し戻し後）。
     * これに加えて<b>{@code ACCEPTED} は「記録済みの承諾者本人」だけが再試行できる</b>。</p>
     *
     * <p><b>なぜ本人限定の再試行が必要か</b>: 承諾後の Stripe List Subscriptions 照会（§3.2 の回復照合）が
     * 失敗すると、「その承諾者の Customer に新サブスクが既に在るか」が<b>不明</b>なまま残る。この曖昧な状態で
     * {@code REQUESTED} へ巻き戻して別 ADMIN B に承諾させると、B の承諾で走る回復照合は
     * §3.2（R3-P0）の定めどおり {@code customer={B の Customer}} に絞って走査するため
     * <b>A の Customer にあるサブスクを原理的に発見できず</b>、二重サブスク＝二重課金になる
     * （Idempotency-Key も customer が変わればパラメータ不一致で効かない）。
     * よって曖昧な間は承諾者を A に固定し、A 本人の再試行でのみ同じ Customer を照会させて回収する。</p>
     *
     * <p><b>状態機械は増やしていない</b>: 新しい状態も新しい遷移も追加せず、既存 {@code ACCEPTED} への
     * 再入を承諾者本人に限って許すだけである。{@code transitionToAccepted} は元から
     * 「既に新契約が作られていれば作り直さない」冪等実装であり、この再入を前提にしている。
     * A が戻らなければ猶予期限で {@code EXPIRED} となり §5.3 の purge fallback に渡る
     * （設計書が「誰も承諾しなかった場合」に定める既存の挙動と同じ）。</p>
     */
    private void requireAcceptableStatus(
            BillingPayerHandoverRequestEntity handover, Long operatorUserId) {
        PayerHandoverStatus status = handover.getStatus();
        if (status == PayerHandoverStatus.REQUESTED
                || status == PayerHandoverStatus.REQUIRES_PAYMENT_METHOD) {
            return;
        }
        if (status == PayerHandoverStatus.ACCEPTED
                && operatorUserId != null
                && operatorUserId.equals(handover.getNewPayerUserId())) {
            // Stripe 上の作成有無が曖昧なまま残った承諾の、本人による再試行。
            return;
        }
        throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_ACCEPTABLE);
    }

    private void requireEligibleAcceptor(
            BillingPayerHandoverRequestEntity handover, Long operatorUserId) {
        if (!candidateResolver.isEligibleAcceptor(
                handover.getScopeKind(), handover.getScopeId(),
                handover.getOldPayerUserId(), operatorUserId)) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR);
        }
    }

    /**
     * {@code billing_contracts} の壁時計（{@link LocalDateTime}）を {@link Instant} へ変換する。
     *
     * <p>既存 {@code BillingContractService#cancelPaidAtPeriodEnd} の
     * {@code LocalDateTime.ofInstant(instant, clock.getZone())} と<b>対称</b>な逆変換であり、
     * 同じ {@code Clock} の zone を用いるため往復で値が変わらない（AC-5 の unix 秒一致の根拠）。</p>
     */
    private Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.atZone(clock.getZone()).toInstant();
    }

    private String buildDisplayName(BillingContractEntity contract) {
        return contract.getContractKind() == ContractKind.PLAN
                ? "Mannschaft プラン: " + contract.getPlanKey()
                : "Mannschaft 機能: " + contract.getFeatureKey();
    }

    // ============================================================
    // 戻り値レコード（Entity を外へ漏らさない）
    // ============================================================

    /** 承諾可否の検証結果（{@link #validateAcceptable}）。 */
    public record AcceptValidation(
            UUID handoverRequestId, EntitlementScopeKind scopeKind, Long scopeId,
            UUID oldContractId, PayerHandoverStatus status,
            String existingNewSubscriptionRef, UUID existingNewContractId, AcceptanceTerms quotedTerms) {
        public AcceptanceTerms requireQuotedTerms() {
            if (quotedTerms == null) {
                throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
            }
            return quotedTerms;
        }
    }

    /** {@code ACCEPTED} 遷移の結果（{@link #transitionToAccepted}）。 */
    public record AcceptTransition(
            UUID handoverRequestId, UUID newContractId, Long newPayerUserId, UUID oldContractId,
            Integer priceJpy, String displayName, Instant oldPeriodEnd, String existingNewSubscriptionRef,
            Instant checkoutFirstReservedAt) {
        public AcceptTransition(UUID handoverRequestId, UUID newContractId, Long newPayerUserId, UUID oldContractId,
                Integer priceJpy, String displayName, Instant oldPeriodEnd, String existingNewSubscriptionRef) {
            this(handoverRequestId, newContractId, newPayerUserId, oldContractId, priceJpy, displayName,
                    oldPeriodEnd, existingNewSubscriptionRef, null);
        }
    }

    /** 引継確定（{@code checkout.session.completed}）の結果（{@link #markSwitching}）。 */
    public record CheckoutCompletion(
            UUID handoverRequestId, String oldSubscriptionRef, String newSubscriptionRef) {
    }

    /** {@code cancel_at_period_end} 照合の対象（{@link #loadCancelScheduleTarget}・AC-34）。 */
    public record CancelScheduleTarget(
            UUID handoverRequestId, String oldSubscriptionRef, Instant acceptedAt) {
    }

    /**
     * {@code SWITCHING} 滞留の照合対象（{@link #loadStalledSwitchingTarget}・AC-20・P1-6）。
     *
     * @param acceptedAt 承諾確定時刻（{@code pending_setup_intent} 猶予の起点）
     */
    public record StalledSwitchingTarget(UUID handoverRequestId, String oldSubscriptionRef,
            String newSubscriptionRef, Instant acceptedAt, Long newPayerUserId) {
    }

    /**
     * 失敗確定後に Stripe の後始末を再試行するための参照（{@link #loadFailureCleanupTarget}）。
     *
     * @param revertOldCancelSchedule 旧サブスクの期末解約予約を差し戻すか（運用者の判断・PR-4 5巡目 P1-2）
     * @param renotify                AC-20 の再要求・再通知を行うか
     */
    public record FailureCleanupTarget(
            UUID handoverRequestId, String oldSubscriptionRef, String newSubscriptionRef,
            boolean revertOldCancelSchedule, boolean renotify, UUID revertApprovalId) {
    }

    /** {@code RESUME} の前提情報（{@link #loadResumeContext}・AC-37）。 */
    public record ResumeContext(
            UUID handoverRequestId, String oldSubscriptionRef, String newSubscriptionRef) {
    }

    /** 切替の前提情報（{@link #loadSwitchContext}）。 */
    public record SwitchContext(
            UUID handoverRequestId, String oldSubscriptionRef, String newSubscriptionRef, Instant oldPeriodEnd) {
    }
}
