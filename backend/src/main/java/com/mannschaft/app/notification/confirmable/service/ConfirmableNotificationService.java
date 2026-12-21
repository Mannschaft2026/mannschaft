package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationCreateRequest;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationSendAcceptedResponse;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableRecipientPreviewRequest;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableRecipientPreviewResponse;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableTargetSpec;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationDeliveryStatus;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationSettingsEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationTargetEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableTargetType;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.event.ConfirmableNotificationCreatedEvent;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationDraftRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationTargetRepository;
import com.mannschaft.app.notification.credit.service.NotificationCreditService;
import com.mannschaft.app.notification.fanout.NotificationFanoutJobService;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/**
 * F04.9 確認通知コアサービス（ファサード）。
 *
 * <p>確認通知の送信・確認・キャンセル・詳細取得などの業務ロジックを提供する公開エントリポイント。
 * 実装はリファクタリング第9弾で以下の 3 クラスに分割されており、本クラスはファサードとして
 * 既存呼び出し元（Controller / 他ドメイン Service）の public シグネチャを完全に維持する。</p>
 *
 * <ul>
 *   <li>本クラス: 送信処理（{@code send}）— 通知作成・受信者バッチ登録・課金・イベント発行</li>
 *   <li>{@link ConfirmableNotificationConfirmService}: 確認・キャンセル・リマインド再送</li>
 *   <li>{@link ConfirmableNotificationQueryService}: 詳細・一覧の参照（読込専用）</li>
 * </ul>
 *
 * <p><b>リマインド分数の3段フォールバック解決ロジック</b>:
 * <ol>
 *   <li>通知個別設定（引数の firstReminderMinutes）</li>
 *   <li>スコープ設定（settings.getDefaultFirstReminderMinutes()）</li>
 *   <li>システムデフォルト（1回目: 180分 / 2回目: 120分）</li>
 * </ol>
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ConfirmableNotificationService {

    /** リマインド分数のシステムデフォルト値（1回目） */
    private static final int DEFAULT_FIRST_REMINDER_MINUTES = 180;

    /** リマインド分数のシステムデフォルト値（2回目） */
    private static final int DEFAULT_SECOND_REMINDER_MINUTES = 120;

    private final ConfirmableNotificationRepository notificationRepository;
    private final ConfirmableNotificationRecipientRepository recipientRepository;
    private final ConfirmableNotificationSettingsService settingsService;
    private final UserRepository userRepository;
    private final NotificationHelper notificationHelper;
    private final ApplicationEventPublisher eventPublisher;
    /** F09.13 通知クレジット消費（確認通知は課金対象） */
    private final NotificationCreditService notificationCreditService;

    /** リファクタリング第9弾で分離された確認系処理（委譲先） */
    private final ConfirmableNotificationConfirmService confirmService;

    /** リファクタリング第9弾で分離された参照系処理（委譲先） */
    private final ConfirmableNotificationQueryService queryService;

    // -------------------------------------------------------------------------
    // CMP-260920-1040: 確認通知「宛先指定」非同期送信経路（軍議第8版確定稿 §3.3）
    // -------------------------------------------------------------------------

    /** 送信時点の宛先ターゲットを凍結保存するリポジトリ（§3.1）。 */
    private final ConfirmableNotificationTargetRepository targetRepository;
    /** 甲隊担当（骨格・出陣で実装）: ターゲットが送信スコープの配下かを検証する（AC-12〜14）。 */
    private final ConfirmableTargetAuthorizationValidator targetAuthorizationValidator;
    /** 甲隊担当（骨格・出陣で実装）: 宛先入力（targets/recipientGroupId/空配列）の意味を検証する（AC-8〜11）。 */
    private final ConfirmableTargetSelectionValidator targetSelectionValidator;
    /** 甲隊担当: 宛先グループを送信スコープに対して解決する（AC-7・AC-15）。 */
    private final ConfirmableRecipientGroupService recipientGroupService;
    /** 甲隊担当: 宛先の見込み件数プレビュー（AC-20・AC-35）。 */
    private final ConfirmableRecipientPreviewService recipientPreviewService;
    /** チャンク処理は乙隊担当（ワーカー隊）。enqueue のみ本サービス（送信API側）が同一TXで行う（AC-22）。 */
    private final NotificationFanoutJobService fanoutJobService;
    /** CMP-261126-1558: 送信成功時に送信元の下書きを同一トランザクションで削除する。 */
    private final ConfirmableNotificationDraftRepository draftRepository;
    /**
     * CI是正（CMP-260920-1040）: 引数なし {@code LocalDateTime.now()} は番人違反のため注入する
     * （docs/architecture/datetime_policy_utc_instant_vs_wallclock.md。既存 now() 群と同じゾーン基準）。
     */
    @Qualifier("wallClock")
    private final Clock clock;

    /** CMP-261002-1559: 同期 send / 非同期 fan-out 共通の「500人ずつ多値 INSERT」部品。 */
    private final ConfirmableRecipientBulkWriter bulkWriter;
    /** CMP-261002-1559: 一括 INSERT した通知のコミット後 WebSocket / Push 一括配信。 */
    private final NotificationDispatchService dispatchService;

    /** {@link com.mannschaft.app.notification.confirmable.service.ConfirmableFanoutChunkSink#NOTIFICATION_TYPE}
     * と一致させる文字列（クラス参照はワーカー隊の担当パッケージに置かれるため、循環依存を避けここでは
     * リテラルで持つ。値がずれると番人的に fan-out ワーカーが本通知種別を処理できなくなる）。 */
    private static final String CONFIRMABLE_FANOUT_NOTIFICATION_TYPE = "CONFIRMABLE_NOTIFICATION_FANOUT";

    /** fan-out ジョブの {@code scope_type}（{@code ConfirmableTargetsFanoutRecipientSource#scopeType()} と一致）。 */
    private static final String CONFIRMABLE_TARGETS_SCOPE_TYPE = "CONFIRMABLE_TARGETS";

    /** fan-out ジョブの {@code source_type}（{@code ConfirmableFanoutChunkSink} の private SOURCE_TYPE と一致させる値。
     * CMP-260920-1040是正: これまで未設定（null）だったため source_id と併せてここで明示する）。 */
    private static final String CONFIRMABLE_FANOUT_SOURCE_TYPE = "CONFIRMABLE_NOTIFICATION";

    /**
     * CMP-260920-1040: 確認通知「宛先指定」の非同期送信（軍議第8版確定稿 §3.3・AC-16・17・19・20・22・26・28・36・52）。
     *
     * <p>1トランザクション内で「本体の INSERT（QUEUED）→ targets の INSERT → fanout ジョブの INSERT」を
     * 行い、202 Accepted 相当の応答を返す（受信者行は作らない・AC-19）。認可・宛先解決は甲隊担当の
     * {@link ConfirmableTargetAuthorizationValidator}・{@link ConfirmableTargetSelectionValidator}・
     * {@link ConfirmableRecipientGroupService#resolveForSend} を、現在のシグネチャのまま呼ぶ。</p>
     *
     * @param scopeType       送信スコープ種別
     * @param scopeId         送信スコープID
     * @param request         送信リクエスト（targets/recipientGroupId・題名・本文等）
     * @param createdByUserId 送信者ユーザーID
     * @return 送信API応答（id・deliveryStatus・estimatedRecipientCount）
     */
    @Transactional
    public ConfirmableNotificationSendAcceptedResponse sendAsync(
            ScopeType scopeType, Long scopeId, ConfirmableNotificationCreateRequest request, Long createdByUserId) {

        // AC-52: 確認期限が受付の時点で既に過去なら400（何も作らない）。
        LocalDateTime deadlineAt = request.getDeadlineAtAsJst();
        if (deadlineAt != null && deadlineAt.isBefore(LocalDateTime.now(clock))) {
            throw new BusinessException(ConfirmableNotificationErrorCode.DEADLINE_IN_PAST);
        }

        // AC-8〜11: 宛先入力（targets/recipientGroupId/空配列/recipientUserIds無視）の意味を解決する。
        // 甲隊担当のバリデータが返す Resolution を以降の唯一の判定材料とする（二重の解決ロジックを持たない）。
        ConfirmableTargetSelectionValidator.Resolution resolution = targetSelectionValidator.resolve(
                request.getTargets(), request.getRecipientGroupId(), request.getRecipientUserIds());

        // 宛先の解決: グループ経由 → 直接指定 → 既定（配下すべて）の優先順位（AC-7・AC-8）。
        List<ConfirmableTargetSpec> effectiveTargets;
        if (resolution.isGroup()) {
            // AC-7・AC-15: グループの解決は送信の時点で行う。存在しない/他スコープ/削除済みは404（RECIPIENT_GROUP_NOT_FOUND）。
            effectiveTargets = recipientGroupService.resolveForSend(scopeType, scopeId, resolution.recipientGroupId());
        } else if (!resolution.isDefault()) {
            // AC-12〜14: 直接指定はここで403判定（TARGET_OUT_OF_SCOPE）。
            targetAuthorizationValidator.validateForSend(scopeType, scopeId, resolution.targets());
            effectiveTargets = resolution.targets();
        } else {
            // AC-8・AC-1・AC-6: 省略時は既定（自スコープ配下すべて）。
            ConfirmableTargetType defaultType = scopeType == ScopeType.ORGANIZATION
                    ? ConfirmableTargetType.ORGANIZATION
                    : ConfirmableTargetType.TEAM;
            effectiveTargets = List.of(new ConfirmableTargetSpec(defaultType, scopeId));
        }

        // AC-20: 見込みが0件なら RECIPIENTS_EMPTY（409）で何も作らない。
        // AC-36: 判定順序は 400（宛先入力）→403（越境）→404（グループ不在）→409（RECIPIENTS_EMPTY）
        // →CREDIT_INSUFFICIENT の順で固定する（是正: 課金チェックを宛先0件チェックより後に回す。
        // 従来は課金チェックが先に走り、猶予超過スコープではRECIPIENTS_EMPTYシナリオも
        // CREDIT_INSUFFICIENTに化けてAC-36のstatus:errorCode相互差異が壊れていた）。
        ConfirmableRecipientPreviewRequest previewRequest = new ConfirmableRecipientPreviewRequest(
                resolution.isGroup() ? null : effectiveTargets,
                resolution.recipientGroupId());
        ConfirmableRecipientPreviewResponse preview =
                recipientPreviewService.preview(scopeType, scopeId, createdByUserId, previewRequest);
        if (preview.getEstimatedRecipientCount() <= 0) {
            throw new BusinessException(ConfirmableNotificationErrorCode.RECIPIENTS_EMPTY);
        }

        // AC-26: 受付の時点で既に猶予超過なら CREDIT_INSUFFICIENT を返し、何も作らない（消費はしない）。
        if (scopeType == ScopeType.ORGANIZATION) {
            checkCreditNotAlreadyExceeded(scopeId);
        }

        ConfirmableNotificationSettingsEntity settings = settingsService.getOrCreate(scopeType, scopeId);
        UnconfirmedVisibility resolvedVisibility = request.getUnconfirmedVisibility() != null
                ? request.getUnconfirmedVisibility()
                : (settings.getDefaultUnconfirmedVisibility() != null
                        ? settings.getDefaultUnconfirmedVisibility()
                        : UnconfirmedVisibility.CREATOR_AND_ADMIN);

        // AC-22: 本体・targets・fanoutジョブを同一トランザクションで作る（内部メソッドに委譲）。
        ConfirmableNotificationEntity notification = createQueuedNotificationWithTargetsAndJob(
                scopeType, scopeId, request.getTitle(), request.getBody(), request.getPriority(),
                deadlineAt, request.getActionUrl(), request.getTemplateId(), resolvedVisibility,
                createdByUserId, effectiveTargets);
        // 同じ受付TXで本体の個別値を確定し、配信ワーカーは確定後の本体から各回の既定値を解決する。
        notification.recordReminderOverrides(request.getFirstReminderMinutes(), request.getSecondReminderMinutes());

        // CMP-261126-1558: 下書きからの送信なら、送信者本人・送信スコープの下書きだけを同一TXで削除する。
        // 一致しない（他人・別スコープ・存在しない）場合は何も消えず、黙って何もしない。
        // ここまでに例外が出てロールバックした場合は削除も巻き戻り、下書きは残る。
        if (request.getDraftId() != null) {
            draftRepository.deleteByIdAndScopeTypeAndScopeIdAndUserId(
                    request.getDraftId(), scopeType, scopeId, createdByUserId);
        }

        return ConfirmableNotificationSendAcceptedResponse.builder()
                .id(notification.getId())
                .deliveryStatus(notification.getDeliveryStatus())
                .estimatedRecipientCount(preview.getEstimatedRecipientCount())
                .build();
    }

    /**
     * CMP-260920-1040 AC-22: 本体（QUEUED）・targets・fanoutジョブの enqueue を<b>同一トランザクション</b>で行う。
     *
     * <p>targets の INSERT が失敗すれば本体・ジョブも残らない（enqueue は
     * {@link NotificationFanoutJobService#enqueueInCurrentTransaction} で {@code Propagation.MANDATORY}
     * のため、必ずこのメソッドの TX に相乗りする）。パッケージプライベートなのは、認可・宛先解決を経由しない
     * 直接のトランザクション境界テスト（AC-22 の試練IT）から呼び出せるようにするため。</p>
     */
    @Transactional
    ConfirmableNotificationEntity createQueuedNotificationWithTargetsAndJob(
            ScopeType scopeType, Long scopeId, String title, String body,
            ConfirmableNotificationPriority priority, LocalDateTime deadlineAt, String actionUrl,
            Long templateId, UnconfirmedVisibility unconfirmedVisibility, Long createdByUserId,
            List<ConfirmableTargetSpec> targets) {

        UserEntity createdByUser = userRepository.findById(createdByUserId).orElse(null);

        ConfirmableNotificationEntity notification = ConfirmableNotificationEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .title(title)
                .body(body)
                .priority(priority != null ? priority : ConfirmableNotificationPriority.NORMAL)
                .deadlineAt(deadlineAt)
                .actionUrl(actionUrl)
                .templateId(templateId)
                .unconfirmedVisibility(unconfirmedVisibility != null
                        ? unconfirmedVisibility : UnconfirmedVisibility.CREATOR_AND_ADMIN)
                .createdBy(createdByUser)
                .senderAlertPending(true)
                .deliveryStatus(ConfirmableNotificationDeliveryStatus.QUEUED)
                .totalRecipientCount(0)
                .build();
        notification = notificationRepository.save(notification);
        // targets の INSERT で notification.id を使うため、ここで確定させる（後続の失敗時は丸ごとロールバック）。
        notificationRepository.flush();

        List<ConfirmableNotificationTargetEntity> targetEntities = new ArrayList<>(targets.size());
        for (ConfirmableTargetSpec target : targets) {
            targetEntities.add(ConfirmableNotificationTargetEntity.builder()
                    .confirmableNotificationId(notification.getId())
                    .targetType(target.getType())
                    .targetId(target.getId())
                    .build());
        }
        targetRepository.saveAll(targetEntities);
        // AC-22: ここで DB 制約違反等が起きれば、本メソッドのTXがロールバックされ、
        // 直前に flush 済みの本体行も、まだ確定していないジョブ行も残らない。
        targetRepository.flush();

        UUID idempotencyKey = UUID.nameUUIDFromBytes(
                ("confirmable-notification-" + notification.getId()).getBytes(StandardCharsets.UTF_8));
        fanoutJobService.enqueueInCurrentTransaction(
                CONFIRMABLE_TARGETS_SCOPE_TYPE,
                String.valueOf(notification.getId()),
                CONFIRMABLE_FANOUT_NOTIFICATION_TYPE,
                idempotencyKey,
                scopeType == ScopeType.ORGANIZATION ? scopeId : null,
                toNotificationPriority(notification.getPriority()),
                createdByUserId,
                CONFIRMABLE_FANOUT_SOURCE_TYPE,
                notification.getId());

        log.info("確認通知（宛先指定）非同期送信を受け付け: notificationId={}, scopeType={}, scopeId={}, targetCount={}",
                notification.getId(), scopeType, scopeId, targets.size());

        return notification;
    }

    /**
     * AC-26: 受付の時点で既に猶予期間（72時間）を超過している組織なら CREDIT_INSUFFICIENT を投げる。
     * 消費は一切行わない読み取り専用チェック（実際の消費・猶予開始判定はワーカーのチャンク処理が担う）。
     * 判定は {@link NotificationCreditService#isSendBlocked} に委譲する（猶予期間の定数・残高参照は
     * notification.credit ドメインの一次情報源に一本化し、複製しない）。
     */
    private void checkCreditNotAlreadyExceeded(Long organizationId) {
        if (notificationCreditService.isSendBlocked(organizationId)) {
            throw new BusinessException(ConfirmableNotificationErrorCode.CREDIT_INSUFFICIENT);
        }
    }


    /**
     * 確認通知を送信する。
     *
     * <p>受信者ごとに確認トークン（UUID）を付与し、リマインド分数を3段フォールバックで解決してから
     * {@code confirmable_notification_recipients} へ 500 人ずつの多値 INSERT で書き込む
     * （{@link ConfirmableRecipientBulkWriter}。受信者数に上限は無く、SQL 文数は人数でなくチャンク数に比例する。CMP-261002-1559）。
     * 最後に {@link ConfirmableNotificationCreatedEvent} を発行してF04.3通知基盤に引き渡す。</p>
     *
     * <p><b>F04.9 Phase D（未確認者一覧の可視化）</b>:
     * {@code unconfirmedVisibility} が NULL の場合、スコープ設定の
     * {@code defaultUnconfirmedVisibility} を採用する（2段フォールバック）。
     * 解決された値はエンティティにスナップショットされ、後の設定変更による影響を受けない。</p>
     *
     * <p><b>通知クレジット（F09.13）</b>: 同期 {@code send} / {@code sendFromSource} は
     * 自動・システム通知専用の経路であり、F09.13 のカウント対象表に従い<b>課金しない</b>
     * （組織スコープでも {@code NotificationCreditService#consume} を呼ばない。CMP-260930-1932）。
     * 手動送信の課金は {@link #sendAsync} → {@code ConfirmableFanoutChunkSink} 経路で行う。
     * 将来、同期経路で課金が必要な呼び出し元が現れた場合は、{@code NotificationHelper#notifyAll}
     * の {@code isBillable} オーバーロードと同型の「既定は課金しない・明示で有効化」の
     * オーバーロードを追加すること（フラグを既定 true にしてはならない）。</p>
     *
     * @param scopeType          スコープ種別
     * @param scopeId            スコープID
     * @param title              通知タイトル
     * @param body               通知本文（任意）
     * @param priority           優先度
     * @param deadlineAt         確認期限（任意）
     * @param firstReminderMinutes  個別1回目リマインド設定（任意）
     * @param secondReminderMinutes 個別2回目リマインド設定（任意）
     * @param actionUrl          アクションURL（任意）
     * @param templateId         使用テンプレートID（任意）
     * @param unconfirmedVisibility 未確認者リスト公開範囲（任意）。NULL時はスコープ設定の default を使用
     * @param createdByUserId    作成者ユーザーID
     * @param recipientUserIds   受信者ユーザーIDリスト（上限なし。500人ずつ多値 INSERT する）
     * @return 作成された確認通知エンティティ
     */
    /**
     * 旧シグネチャ互換のオーバーロード。{@code unconfirmedVisibility} を省略する呼び出し向け。
     * F04.9 Phase D 導入前の呼び出し元（CommitteeDistributionService 等）の互換性のため。
     * 内部で {@code unconfirmedVisibility=null} を渡し、スコープ設定の default に解決させる。
     */
    @Transactional
    public ConfirmableNotificationEntity send(
            ScopeType scopeType,
            Long scopeId,
            String title,
            String body,
            ConfirmableNotificationPriority priority,
            LocalDateTime deadlineAt,
            Integer firstReminderMinutes,
            Integer secondReminderMinutes,
            String actionUrl,
            Long templateId,
            Long createdByUserId,
            List<Long> recipientUserIds) {
        return send(scopeType, scopeId, title, body, priority, deadlineAt,
                firstReminderMinutes, secondReminderMinutes, actionUrl, templateId,
                null, createdByUserId, recipientUserIds);
    }

    @Transactional
    public ConfirmableNotificationEntity send(
            ScopeType scopeType,
            Long scopeId,
            String title,
            String body,
            ConfirmableNotificationPriority priority,
            LocalDateTime deadlineAt,
            Integer firstReminderMinutes,
            Integer secondReminderMinutes,
            String actionUrl,
            Long templateId,
            UnconfirmedVisibility unconfirmedVisibility,
            Long createdByUserId,
            List<Long> recipientUserIds) {
        return send(scopeType, scopeId, title, body, priority, deadlineAt,
                firstReminderMinutes, secondReminderMinutes, actionUrl, templateId,
                unconfirmedVisibility, null, null, createdByUserId, recipientUserIds);
    }

    /**
     * F22.1 市: 発生元（{@code source_type}/{@code source_id}）を明示して確認通知を送信する
     * オーバーロード（01_data_model §5 / 02_api_design §6.1）。
     *
     * <p>市の最終認証では {@code sourceType="MARKET_FINALIZE"}, {@code sourceId=recruitment_listings.id}
     * を渡す。確認応答後のリスナ（{@code MarketFinalizeConfirmedListener}）が source で札を引いて
     * {@code FULL→COMPLETED} 遷移を行う。</p>
     *
     * @param sourceType 発生元種別（例: {@code MARKET_FINALIZE}）
     * @param sourceId   発生元レコードID（例: 札ID）
     * @return 作成された確認通知エンティティ
     */
    @Transactional
    public ConfirmableNotificationEntity sendFromSource(
            String sourceType,
            Long sourceId,
            ScopeType scopeType,
            Long scopeId,
            String title,
            String body,
            ConfirmableNotificationPriority priority,
            LocalDateTime deadlineAt,
            String actionUrl,
            Long createdByUserId,
            List<Long> recipientUserIds) {
        return send(scopeType, scopeId, title, body, priority, deadlineAt,
                null, null, actionUrl, null, null, sourceType, sourceId,
                createdByUserId, recipientUserIds);
    }

    @Transactional
    public ConfirmableNotificationEntity send(
            ScopeType scopeType,
            Long scopeId,
            String title,
            String body,
            ConfirmableNotificationPriority priority,
            LocalDateTime deadlineAt,
            Integer firstReminderMinutes,
            Integer secondReminderMinutes,
            String actionUrl,
            Long templateId,
            UnconfirmedVisibility unconfirmedVisibility,
            String sourceType,
            Long sourceId,
            Long createdByUserId,
            List<Long> recipientUserIds) {

        // CMP-261002-1559: 受信者数の上限は設けない（500人ずつ多値 INSERT する）。空だけ拒否する。
        if (recipientUserIds == null || recipientUserIds.isEmpty()) {
            throw new BusinessException(ConfirmableNotificationErrorCode.SEND_FAILED);
        }
        // AC-28: 同じIDを2度渡しても uq_cnr_notification_user 違反で500にならないよう、
        // 保存・課金・通知のいずれも一意化した後のリストで行う（挿入順を保つため LinkedHashSet）。
        List<Long> uniqueRecipientUserIds = new ArrayList<>(new LinkedHashSet<>(recipientUserIds));

        // スコープ設定を取得（存在しない場合はデフォルト値で作成）
        ConfirmableNotificationSettingsEntity settings =
                settingsService.getOrCreate(scopeType, scopeId);

        // -----------------------------------------------------------------------
        // リマインド分数の3段フォールバック解決
        // 1. 通知個別設定（引数の firstReminderMinutes）
        // 2. スコープ設定（settings.getDefaultFirstReminderMinutes()）
        // 3. システムデフォルト（1回目: 180分 / 2回目: 120分）
        // -----------------------------------------------------------------------
        int resolvedFirstReminder = firstReminderMinutes != null ? firstReminderMinutes
                : (settings.getDefaultFirstReminderMinutes() != null
                        ? settings.getDefaultFirstReminderMinutes()
                        : DEFAULT_FIRST_REMINDER_MINUTES);
        int resolvedSecondReminder = secondReminderMinutes != null ? secondReminderMinutes
                : (settings.getDefaultSecondReminderMinutes() != null
                        ? settings.getDefaultSecondReminderMinutes()
                        : DEFAULT_SECOND_REMINDER_MINUTES);

        // -----------------------------------------------------------------------
        // 未確認者リスト公開範囲の2段フォールバック解決（F04.9 Phase D）
        // 1. リクエスト引数（unconfirmedVisibility）
        // 2. スコープ設定（settings.getDefaultUnconfirmedVisibility()）— 未設定時 CREATOR_AND_ADMIN
        // -----------------------------------------------------------------------
        UnconfirmedVisibility resolvedVisibility = unconfirmedVisibility != null
                ? unconfirmedVisibility
                : (settings.getDefaultUnconfirmedVisibility() != null
                        ? settings.getDefaultUnconfirmedVisibility()
                        : UnconfirmedVisibility.CREATOR_AND_ADMIN);

        // 作成者エンティティの取得
        UserEntity createdByUser = userRepository.findById(createdByUserId).orElse(null);

        // 確認通知エンティティ作成
        ConfirmableNotificationEntity.ConfirmableNotificationEntityBuilder builder =
                ConfirmableNotificationEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .title(title)
                .body(body)
                .priority(priority != null ? priority : ConfirmableNotificationPriority.NORMAL)
                .deadlineAt(deadlineAt)
                .firstReminderMinutes(firstReminderMinutes)
                .secondReminderMinutes(secondReminderMinutes)
                .actionUrl(actionUrl)
                .templateId(templateId)
                .unconfirmedVisibility(resolvedVisibility)
                .createdBy(createdByUser)
                .senderAlertPending(true)
                // AC-28: 一意化後の件数で初期化する（同期経路。§10.1 unconfirmed_count は
                // ロックした親の行の値だけで完了判定に使うため、送信時点で総数と同じ値に揃える）。
                .totalRecipientCount(uniqueRecipientUserIds.size())
                .unconfirmedCount(uniqueRecipientUserIds.size())
                .deliveryStatus(ConfirmableNotificationDeliveryStatus.DELIVERED);

        // F22.1 市: 発生元（source_type/source_id）が指定された場合のみ上書きする。
        // 未指定時は @Builder.Default の 'EMERGENCY_CLOSURE' / null を維持（既存呼び出し互換）。
        if (sourceType != null) {
            builder.sourceType(sourceType);
        }
        if (sourceId != null) {
            builder.sourceId(sourceId);
        }

        ConfirmableNotificationEntity notification = builder.build();
        ConfirmableNotificationEntity savedNotification = notificationRepository.save(notification);

        // CMP-261002-1559: 受信者行・アプリ内通知は 500 人ずつ多値 INSERT する（共通部品）。
        // 受信者・notifications の主キーは IDENTITY のため saveAll は 1 人 1 INSERT になり、受信者数に
        // 比例した SQL が発行されてしまう。発行文数をチャンク数に比例させる。
        // 親は今作ったばかりで受信者行は 0 件なので「既存受信者の除外」は不要（再発火は uq_cn_once_per_source が
        // 親の INSERT で拒否する）。全チャンクは呼び出し元と同一の 1 トランザクションで、途中失敗は全体ロールバック
        // （部分コミットすると親が残り uq_cn_once_per_source で再送不能になるため）。
        String appNotificationType = "RECRUITMENT_PENALTY".equals(sourceType)
                ? "RECRUITMENT_PENALTY_APPLIED" : "CONFIRMABLE_NOTIFICATION";
        List<NotificationEntity> createdAppNotifications = new ArrayList<>(uniqueRecipientUserIds.size());
        for (int from = 0; from < uniqueRecipientUserIds.size(); from += ConfirmableRecipientBulkWriter.CHUNK_SIZE) {
            int to = Math.min(from + ConfirmableRecipientBulkWriter.CHUNK_SIZE, uniqueRecipientUserIds.size());
            List<Long> chunk = uniqueRecipientUserIds.subList(from, to);
            bulkWriter.insertRecipients(savedNotification.getId(), chunk, resolvedFirstReminder, resolvedSecondReminder);
            createdAppNotifications.addAll(
                    bulkWriter.insertAppNotifications(savedNotification, chunk, appNotificationType));
        }

        log.info("確認通知送信: notificationId={}, scopeType={}, scopeId={}, recipientCount={}",
                savedNotification.getId(), scopeType, scopeId, uniqueRecipientUserIds.size());

        // F09.13 カウント対象表: 同期 send/sendFromSource は自動・システム通知（自動キャンセル・
        // ペナルティ・最終認証・委員会配信・支払督促等）専用の経路であり、通知クレジットを消費しない
        // （CMP-260930-1932）。手動送信の課金は sendAsync → ConfirmableFanoutChunkSink で行う。

        // F04.3 通知基盤: WebSocket / Push の配信はコミット後に採番 id 付きで一括投入する
        // （1 件ずつの dispatch は受信者数に比例した SQL を発行するため使わない）。
        dispatchAfterCommit(createdAppNotifications);

        // ConfirmableNotificationCreatedEvent を発行
        eventPublisher.publishEvent(new ConfirmableNotificationCreatedEvent(
                savedNotification.getId(),
                scopeType,
                scopeId,
                uniqueRecipientUserIds));

        return savedNotification;
    }

    /**
     * 認証済みユーザーがアプリ内から確認通知を確認する。
     *
     * <p>実装は {@link ConfirmableNotificationConfirmService#confirm(Long, Long)} に委譲。</p>
     *
     * @param notificationId 確認通知ID
     * @param userId         確認するユーザーID
     */
    @Transactional
    public void confirm(Long notificationId, Long userId) {
        confirmService.confirm(notificationId, userId);
    }

    /**
     * トークンURL経由で確認通知を確認する（認証不要）。
     *
     * <p>実装は {@link ConfirmableNotificationConfirmService#confirmByToken(String)} に委譲。</p>
     *
     * @param confirmToken 確認トークン（UUID文字列）
     */
    @Transactional
    public void confirmByToken(String confirmToken) {
        confirmService.confirmByToken(confirmToken);
    }

    /**
     * 確認通知をキャンセルする（ADMIN操作）。
     *
     * <p>実装は {@link ConfirmableNotificationConfirmService#cancel(Long, Long)} に委譲。</p>
     *
     * @param notificationId    確認通知ID
     * @param cancelledByUserId キャンセル実行者のユーザーID
     */
    @Transactional
    public void cancel(Long notificationId, Long cancelledByUserId) {
        confirmService.cancel(notificationId, cancelledByUserId);
    }

    /**
     * 手動リマインドを再送する（ADMIN操作）。
     *
     * <p>ACTIVE 状態の通知に対して、未確認の受信者全員にリマインドを再送する。
     * 実装は {@link ConfirmableNotificationConfirmService#resendReminder(Long)} に委譲。</p>
     *
     * @param notificationId 確認通知ID
     */
    @Transactional
    public void resendReminder(Long notificationId) {
        confirmService.resendReminder(notificationId);
    }

    /**
     * 確認通知の詳細を取得する。
     *
     * <p>実装は {@link ConfirmableNotificationQueryService#getDetail(Long)} に委譲。</p>
     *
     * @param notificationId 確認通知ID
     * @return 確認通知エンティティ
     */
    @Transactional(readOnly = true)
    public ConfirmableNotificationEntity getDetail(Long notificationId) {
        return queryService.getDetail(notificationId);
    }

    /**
     * 確認通知の受信者一覧を取得する（ADMIN+ 用・全件）。
     *
     * <p>呼び出し側で ADMIN+ 権限チェック済みであること。
     * F04.9 Phase D の MEMBER 視点アクセスは
     * {@link #getRecipientsForMember(Long, Long)} を使用すること。
     * 実装は {@link ConfirmableNotificationQueryService#getRecipients(Long)} に委譲。</p>
     *
     * @param notificationId 確認通知ID
     * @return 受信者レスポンスリスト（除外者・確認済みも含む全件・退会者は withdrawn=true。CMP-260920-1040是正）
     */
    @Transactional(readOnly = true)
    public List<com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationRecipientResponse>
            getRecipients(Long notificationId) {
        return queryService.getRecipients(notificationId);
    }

    /**
     * MEMBER 視点で確認通知の未確認者一覧を取得する（F04.9 Phase D）。
     *
     * <p>実装は {@link ConfirmableNotificationQueryService#getRecipientsForMember(Long, Long)} に委譲。
     * CMP-260920-1040是正: ネイティブ投影から直接 DTO を組み立てて返すため、退会者を含んでも
     * 500 化しない（表示名・アバターURLはNULL、withdrawn=trueの行として返る）。</p>
     *
     * @param notificationId  確認通知ID
     * @param requesterUserId リクエスト元ユーザーID
     * @return 未確認・非除外の受信者レスポンスリスト（確認状態はマスク済み）
     */
    @Transactional(readOnly = true)
    public List<com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationRecipientResponse>
            getRecipientsForMember(Long notificationId, Long requesterUserId) {
        return queryService.getRecipientsForMember(notificationId, requesterUserId);
    }

    /**
     * スコープ内の確認通知一覧を取得する（作成日時降順）。
     *
     * <p>実装は {@link ConfirmableNotificationQueryService#listByScope(ScopeType, Long)} に委譲。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return 確認通知エンティティリスト
     */
    @Transactional(readOnly = true)
    public List<ConfirmableNotificationEntity> listByScope(ScopeType scopeType, Long scopeId) {
        return queryService.listByScope(scopeType, scopeId);
    }

    /**
     * ユーザーの未確認通知一覧を取得する（受信者視点）。
     *
     * <p>実装は {@link ConfirmableNotificationQueryService#listPending(Long)} に委譲。</p>
     *
     * @param userId ユーザーID
     * @return 未確認受信者エンティティリスト
     */
    @Transactional(readOnly = true)
    public List<ConfirmableNotificationRecipientEntity> listPending(Long userId) {
        return queryService.listPending(userId);
    }

    // =========================================================================
    // プライベートヘルパーメソッド（send 内部で使用）
    // =========================================================================

    /**
     * 作成済みのアプリ内通知を、コミット成立後に {@link NotificationDispatchService#dispatchBatch} で
     * 500 件ずつ一括配信する。ロールバック時は配信しない（DB に無い通知だけが外部へ届くのを防ぐ）。
     * 配信の投入失敗は DB 通知を残したまま ERROR を記録し、コミット済みの業務を失敗させない。
     */
    private void dispatchAfterCommit(List<NotificationEntity> notifications) {
        if (notifications.isEmpty()) {
            return;
        }
        Runnable dispatch = () -> {
            for (int from = 0; from < notifications.size(); from += ConfirmableRecipientBulkWriter.CHUNK_SIZE) {
                int to = Math.min(from + ConfirmableRecipientBulkWriter.CHUNK_SIZE, notifications.size());
                try {
                    dispatchService.dispatchBatch(notifications.subList(from, to));
                } catch (RuntimeException e) {
                    log.error("確認通知のリアルタイム配信投入に失敗（DB通知は作成済み）: from={}, to={}", from, to, e);
                }
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatch.run();
                }
            });
        } else {
            dispatch.run();
        }
    }

    /**
     * 確認通知の優先度を F04.3 通知基盤の優先度に変換する。
     */
    private NotificationPriority toNotificationPriority(ConfirmableNotificationPriority priority) {
        return switch (priority) {
            case URGENT -> NotificationPriority.URGENT;
            case HIGH -> NotificationPriority.HIGH;
            case NORMAL -> NotificationPriority.NORMAL;
        };
    }
}
