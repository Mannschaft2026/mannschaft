package com.mannschaft.app.payment.repository;

import com.mannschaft.app.common.repository.AbstractTenantAwareRepository;
import com.mannschaft.app.payment.MembershipSubscriptionStatus;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 会員継続課金リポジトリ（membership_subscriptions）。
 *
 * <p>テナント（organization_id）スコープのため {@link AbstractTenantAwareRepository} を継承する
 * （CLAUDE.md 原則7）。払い手視点の一覧・チーム（受領主体）視点の一覧・Webhook の subscription 引き当てを提供する。</p>
 *
 * <p>設計書: docs/features/F08.9_membership_billing_paywall/01_data_model.md §2.1 / 02_api_design.md §4</p>
 */
public interface MembershipSubscriptionRepository
        extends AbstractTenantAwareRepository<MembershipSubscriptionEntity, UUID> {

    /**
     * ID で引く（論理削除を除外）。解約/スキップ/再開で使用する。
     */
    Optional<MembershipSubscriptionEntity> findByIdAndDeletedAtIsNull(UUID id);

    /**
     * Stripe Subscription ID で引く（論理削除を除外）。Webhook（invoice.* / subscription.deleted）の引き当て。
     */
    Optional<MembershipSubscriptionEntity> findByStripeSubscriptionIdAndDeletedAtIsNull(String stripeSubscriptionId);

    /**
     * Stripe Subscription ID の会費契約があるか（論理削除を除外）。エンティティを読み込まない所有判定
     * （CMP-261203-2043・{@code customer.subscription.updated} の振り分け）。同じトランザクションで後から行ロックを
     * 取って更新する経路の前にエンティティを読み込むと、永続化コンテキストの古い状態が行ロック後も返り lost update になる。
     */
    boolean existsByStripeSubscriptionIdAndDeletedAtIsNull(String stripeSubscriptionId);

    /**
     * Stripe Subscription ID の会費契約の利用者解約の意図だけを読む（論理削除を除外・エンティティを読み込まない）。
     * {@code customer.subscription.updated} が Stripe を読み直す<b>前</b>に意図を控え、行ロックの後で世代を照合する
     * ために使う（CMP-261203-2043）。意図が無ければ空。
     *
     * <p>JPQL 本体には注記を書かない（HQL パース事故回避・コメントは本 Javadoc に集約する）。</p>
     */
    @Query("SELECT s.userCancelIntentId FROM MembershipSubscriptionEntity s "
            + "WHERE s.stripeSubscriptionId = :stripeSubscriptionId AND s.deletedAt IS NULL")
    Optional<UUID> findUserCancelIntentIdByStripeSubscriptionId(
            @Param("stripeSubscriptionId") String stripeSubscriptionId);

    /**
     * 渡した契約 ID のうち、利用者解約の意図が残るものの ID を返す（日次整合が意図の無い契約で Stripe・DB を
     * 読まないための絞り込み・CMP-261203-2043）。
     *
     * <p>JPQL 本体には注記を書かない（HQL パース事故回避・コメントは本 Javadoc に集約する）。</p>
     */
    @Query("SELECT s.id FROM MembershipSubscriptionEntity s "
            + "WHERE s.id IN :ids AND s.userCancelIntentId IS NOT NULL AND s.deletedAt IS NULL")
    List<UUID> findIdsWithUserCancelIntent(@Param("ids") Collection<UUID> ids);

    /**
     * Stripe Subscription ID で引き、行を {@code PESSIMISTIC_WRITE} ロックして取得する（Webhook の read-then-write 直列化）。
     *
     * <p>継続課金 Webhook（{@code invoice.paid} の状態遷移＋current_period 更新／{@code invoice.payment_failed}／
     * {@code subscription.deleted}）は「subscription を read → status 書き換え」を行う。同一 subscription への
     * 並行/再送イベントが AUTHORIZED 状態を同時に読むと二重遷移しうるため、行ロックで直列化する（設計書 02 §4.2・
     * EscrowWebhookService の流儀）。論理削除を除外する。
     *
     * <p>JPQL 本体には注記を書かない（HQL パース事故回避・コメントは本 Javadoc に集約する）。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM MembershipSubscriptionEntity s "
            + "WHERE s.stripeSubscriptionId = :stripeSubscriptionId AND s.deletedAt IS NULL")
    Optional<MembershipSubscriptionEntity> findByStripeSubscriptionIdForUpdate(
            @Param("stripeSubscriptionId") String stripeSubscriptionId);

    /**
     * ID で引き、行を {@code PESSIMISTIC_WRITE} ロックして取得する（初回 charge CAPTURED 経由の PENDING→ACTIVE 直列化）。
     *
     * <p>初回単発 charge の CAPTURED（{@code EscrowCapturedEvent} 経由）と、稀に先着しうる次サイクル
     * {@code invoice.paid} が同一 subscription を同時に PENDING で読むと二重 ACTIVE 化しうるため行ロックで直列化する。
     * 論理削除を除外する。</p>
     *
     * <p>JPQL 本体には注記を書かない（HQL パース事故回避・コメントは本 Javadoc に集約する）。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM MembershipSubscriptionEntity s WHERE s.id = :id AND s.deletedAt IS NULL")
    Optional<MembershipSubscriptionEntity> findByIdForUpdate(@Param("id") UUID id);

    /** 解約受付が先行した場合は再開による状態変更をしない。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE MembershipSubscriptionEntity s SET s.skipUntil = NULL "
            + "WHERE s.id = :id AND s.deletedAt IS NULL AND s.status = com.mannschaft.app.payment.MembershipSubscriptionStatus.ACTIVE "
            + "AND s.cancelAtPeriodEnd = false AND s.userCancelIntentId IS NULL "
            + "AND s.eligibilityCancelIntentId IS NULL AND s.skipUntil = :expectedSkip")
    int clearSkipIfResumeAllowed(@Param("id") UUID id, @Param("expectedSkip") java.time.LocalDate expectedSkip);

    /** ロック後に評価する未完了の集金再開意図。 */
    @Query(value = "SELECT COUNT(*) > 0 FROM membership_approval_attempts WHERE operation = 'RESUME' "
            + "AND item_id = :itemId AND beneficiary_id = :beneficiaryId "
            + "AND stage IN ('RESERVED','CONSUMING','AUTHORIZED','STARTED','UNCERTAIN')", nativeQuery = true)
    boolean hasOpenResume(@Param("itemId") Long itemId, @Param("beneficiaryId") Long beneficiaryId);

    /**
     * 払い手視点の継続課金一覧（指定状態・idx_ms_payer で引く）。
     * 「自分が払い手の継続課金一覧」API の本体。
     */
    List<MembershipSubscriptionEntity> findByPayerUserIdAndStatusInAndDeletedAtIsNullOrderByCreatedAtDesc(
            Long payerUserId, Collection<MembershipSubscriptionStatus> statuses);

    /**
     * 柱③-B PR-3: 払い手退会の一括期末解約の<b>対象 ID だけ</b>を引く（{@code idx_ms_payer}）。
     *
     * <p>エンティティごと読まないのは意図的である。一括処理は「ID 抽出 → 1契約ずつ独立トランザクション」
     * の形を採り、<b>実体の読み取りと行ロックは各トランザクションの中でやり直す</b>
     * （Codex 検分1巡目 P1-2）。ここでロックを取らないのは、抽出だけのために全対象行を
     * 長時間ロックしないためであり、代わりに各トランザクションが
     * {@link #findByIdForUpdate} でロックし直して状態を再検証する。</p>
     *
     * <p>第二ソートキー {@code s.id} を必ず付ける。{@code created_at} は同一マイクロ秒に
     * なりうるため、これが無いと処理順が未定義になり「先行契約が commit された後に後続が失敗する」
     * といった順序依存の検証が非決定になる（Codex 検分3巡目 P2）。主キーは UUIDv7 で時系列に
     * 単調増加するため、第二キーとして挿入順と一致する。</p>
     */
    @Query("SELECT s.id FROM MembershipSubscriptionEntity s "
            + "WHERE s.payerUserId = :payerUserId AND s.status IN :statuses AND s.deletedAt IS NULL "
            + "ORDER BY s.createdAt DESC, s.id DESC")
    List<UUID> findIdsByPayerUserIdAndStatusIn(@Param("payerUserId") Long payerUserId,
            @Param("statuses") Collection<MembershipSubscriptionStatus> statuses);

    /** 受益者退会の対象 ID を抽出し、取消トランザクション内で状態を再検証する。 */
    @Query("SELECT s.id FROM MembershipSubscriptionEntity s "
            + "WHERE s.beneficiaryUserId = :beneficiaryUserId AND s.status IN :statuses "
            + "AND s.deletedAt IS NULL ORDER BY s.createdAt ASC, s.id ASC")
    List<UUID> findIdsByBeneficiaryUserIdAndStatusIn(@Param("beneficiaryUserId") Long beneficiaryUserId,
            @Param("statuses") Collection<MembershipSubscriptionStatus> statuses);

    /**
     * 柱③-B PR-3: 退会申請中の払い手のうち、<b>まだ期末解約が予約されていない</b>継続課金 ID を引く
     * （PR-4 の照合バッチの本体・Codex 検分2巡目 P1-2）。
     *
     * <p>作業行（{@code membership_payer_withdrawal_cancellations}）を走査する経路では、行が
     * <b>そもそも作られなかった</b>ケース——退会本体の commit 後・非同期タスク開始前の停止、
     * {@code event-pool} の投入拒否——を永久に拾えない。退会状態そのものを起点にすれば、
     * 行の有無に関係なく「やり残した解約」を再構築できる。</p>
     */
    @Query("SELECT s.id FROM MembershipSubscriptionEntity s "
            + "WHERE s.payerUserId IN :payerUserIds AND s.status IN :statuses "
            + "AND s.deletedAt IS NULL AND s.cancelAtPeriodEnd = false "
            + "ORDER BY s.createdAt ASC, s.id ASC")
    List<UUID> findUnscheduledIdsByPayerUserIdIn(@Param("payerUserIds") Collection<Long> payerUserIds,
            @Param("statuses") Collection<MembershipSubscriptionStatus> statuses);

    /**
     * 払い手視点の継続課金一覧（全状態・idx_ms_payer で引く）。
     */
    List<MembershipSubscriptionEntity> findByPayerUserIdAndDeletedAtIsNullOrderByCreatedAtDesc(Long payerUserId);

    /**
     * 受益者視点の継続課金一覧（idx_ms_beneficiary で引く）。受益者の有効サブスク確認に使用する。
     */
    List<MembershipSubscriptionEntity> findByBeneficiaryUserIdAndDeletedAtIsNullOrderByCreatedAtDesc(
            Long beneficiaryUserId);

    /**
     * 受益者×項目に、終端でない（指定状態の）継続課金が存在するか（subscribe の二重加入防止・冪等）。
     *
     * <p>{@code statuses=[PENDING, ACTIVE, PAST_DUE]} で呼び、既に有効/移行中のサブスクがあれば
     * {@code SUBSCRIPTION_ALREADY_EXISTS}（409）で拒否する。CANCELLED/EXPIRED の終端行は対象外（再加入可）。</p>
     */
    boolean existsByBeneficiaryUserIdAndPaymentItemIdAndStatusInAndDeletedAtIsNull(
            Long beneficiaryUserId, Long paymentItemId, Collection<MembershipSubscriptionStatus> statuses);

    /**
     * 受領主体（チーム/組織）の継続課金一覧（指定状態・idx_ms_org / scope で引く）。
     * 管理者向けのチーム/組織継続課金一覧 API の本体。
     */
    List<MembershipSubscriptionEntity> findByScopeKindAndScopeIdAndStatusInAndDeletedAtIsNullOrderByCreatedAtDesc(
            com.mannschaft.app.payment.connect.ScopeKind scopeKind, Long scopeId,
            Collection<MembershipSubscriptionStatus> statuses);

    /**
     * 受領主体（チーム/組織）の継続課金一覧（全状態）。
     */
    List<MembershipSubscriptionEntity> findByScopeKindAndScopeIdAndDeletedAtIsNullOrderByCreatedAtDesc(
            com.mannschaft.app.payment.connect.ScopeKind scopeKind, Long scopeId);

    /**
     * 受益者の ACTIVE/PAST_DUE 契約の ID（適格喪失の再判定・CMP-261203-1520）。期末解約の予約済みも含める
     * （払い手退会由来の予約は由来の上書き対象になるため、予約の有無で絞らず Runner が判定する）。
     */
    @Query("SELECT s.id FROM MembershipSubscriptionEntity s "
            + "WHERE s.beneficiaryUserId = :beneficiaryUserId AND s.status IN :statuses AND s.deletedAt IS NULL "
            + "ORDER BY s.id ASC")
    List<UUID> findEligibilityCandidateIdsByBeneficiary(@Param("beneficiaryUserId") Long beneficiaryUserId,
            @Param("statuses") Collection<MembershipSubscriptionStatus> statuses);

    /**
     * 複数の受益者の ACTIVE/PAST_DUE 契約と期末（CMP-261124-0159: 非公開化の一括退出の再判定。期末が近い契約から
     * 処理するため期末を添えて返す）。
     */
    @Query("SELECT new com.mannschaft.app.payment.repository.MembershipEligibilityCandidate(s.id, s.currentPeriodEnd) "
            + "FROM MembershipSubscriptionEntity s "
            + "WHERE s.beneficiaryUserId IN :beneficiaryUserIds AND s.status IN :statuses AND s.deletedAt IS NULL "
            + "ORDER BY s.currentPeriodEnd ASC, s.id ASC")
    List<MembershipEligibilityCandidate> findEligibilityCandidatesByBeneficiaries(
            @Param("beneficiaryUserIds") Collection<Long> beneficiaryUserIds,
            @Param("statuses") Collection<MembershipSubscriptionStatus> statuses);

    /** スコープ（TEAM/ORG）の ACTIVE/PAST_DUE 契約の ID（適格喪失の再判定・CMP-261203-1520）。 */
    @Query("SELECT s.id FROM MembershipSubscriptionEntity s "
            + "WHERE s.scopeKind = :scopeKind AND s.scopeId = :scopeId AND s.status IN :statuses "
            + "AND s.deletedAt IS NULL ORDER BY s.id ASC")
    List<UUID> findEligibilityCandidateIdsByScope(
            @Param("scopeKind") com.mannschaft.app.payment.connect.ScopeKind scopeKind,
            @Param("scopeId") Long scopeId,
            @Param("statuses") Collection<MembershipSubscriptionStatus> statuses);

    /**
     * 日次整合バッチの<b>予約中</b>の契約（期末解約が予約済み、または発行の意図が残っている）の ID を、
     * {@code afterId < id <= upToId} のキーセットで引く（CMP-261203-1520 再検分 SF-A）。
     *
     * <p>予約中の契約は件数の上限と無関係に毎回すべて Stripe の実状態と突き合わせる（翌日までに収束させる）ため、
     * 未予約の走査（{@link #findUnreservedReconcileCandidateIdsAfter}）とは別に引く。
     * 利用者の期末解約の意図（{@code user_cancel_intent_id}・CMP-261203-2043）が残る契約もここに含める
     * （Stripe が予約中なら USER で確定し、予約していないまま期限を過ぎた意図は消す）。</p>
     */
    @Query("SELECT s.id FROM MembershipSubscriptionEntity s "
            + "WHERE s.id > :afterId AND s.id <= :upToId AND s.status IN :statuses AND s.deletedAt IS NULL "
            + "AND (s.cancelAtPeriodEnd = true OR s.eligibilityCancelIntentId IS NOT NULL "
            + "OR s.userCancelIntentId IS NOT NULL) "
            + "ORDER BY s.id ASC")
    List<UUID> findReservedReconcileCandidateIds(@Param("afterId") UUID afterId, @Param("upToId") UUID upToId,
            @Param("statuses") Collection<MembershipSubscriptionStatus> statuses,
            org.springframework.data.domain.Pageable pageable);

    /**
     * 日次整合バッチの<b>未予約</b>の契約（期末解約が未予約で、適格喪失・利用者解約のどちらの発行の意図も無い）の ID を
     * {@code id > :afterId} のキーセットで引く（CMP-261203-1520・利用者解約の意図は CMP-261203-2043）。適格を再判定する対象で、件数の上限とカーソルはこの走査にだけ使う。
     * {@code afterId} に最小値（全ゼロ UUID）を渡すと先頭から読む。
     */
    @Query("SELECT s.id FROM MembershipSubscriptionEntity s "
            + "WHERE s.id > :afterId AND s.status IN :statuses AND s.deletedAt IS NULL "
            + "AND (s.cancelAtPeriodEnd IS NULL OR s.cancelAtPeriodEnd = false) "
            + "AND s.eligibilityCancelIntentId IS NULL AND s.userCancelIntentId IS NULL "
            + "ORDER BY s.id ASC")
    List<UUID> findUnreservedReconcileCandidateIdsAfter(@Param("afterId") UUID afterId,
            @Param("statuses") Collection<MembershipSubscriptionStatus> statuses,
            org.springframework.data.domain.Pageable pageable);

    /** 受益者×項目の期末解約予約済み契約（期末日を 409 の文言へ載せるため。複数あれば最新）。 */
    List<MembershipSubscriptionEntity>
            findByBeneficiaryUserIdAndPaymentItemIdAndStatusInAndCancelAtPeriodEndTrueAndDeletedAtIsNullOrderByCreatedAtDesc(
            Long beneficiaryUserId, Long paymentItemId, Collection<MembershipSubscriptionStatus> statuses);
}
