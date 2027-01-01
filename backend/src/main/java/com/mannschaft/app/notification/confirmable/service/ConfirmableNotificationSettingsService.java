package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationSettingsResponse;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationSettingsEntity;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationSettingsRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * F04.9 確認通知設定サービス。
 *
 * <p>スコープ（チーム・組織）ごとのリマインド設定・アラート閾値を管理する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ConfirmableNotificationSettingsService {

    private final ConfirmableNotificationSettingsRepository settingsRepository;

    /**
     * スコープの確認通知設定を取得する。存在しない場合はデフォルト値でレコードを作成して返す。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return 確認通知設定エンティティ（既存または新規作成）
     */
    /**
     * 設定を読み取り専用で取得する。未設定なら既定値の（保存しない）Entity を返す。
     *
     * <p>GET 経路で既定値の行を INSERT しない（読み取り専用トランザクションでの失敗や、同時取得での
     * 一意制約違反を作らない）。行の作成は {@link #update} が {@link #getOrCreate} で行う。</p>
     */
    public ConfirmableNotificationSettingsResponse findOrDefault(ScopeType scopeType, Long scopeId) {
        ConfirmableNotificationSettingsEntity settings = settingsRepository
                .findByScopeTypeAndScopeId(scopeType, scopeId)
                .orElseGet(() -> ConfirmableNotificationSettingsEntity.builder()
                        .scopeType(scopeType)
                        .scopeId(scopeId)
                        .build());
        return ConfirmableNotificationSettingsResponse.builder()
                .defaultFirstReminderMinutes(settings.getDefaultFirstReminderMinutes())
                .defaultSecondReminderMinutes(settings.getDefaultSecondReminderMinutes())
                .senderAlertThresholdPercent(settings.getSenderAlertThresholdPercent())
                .defaultUnconfirmedVisibility(settings.getDefaultUnconfirmedVisibility())
                .build();
    }

    @Transactional
    public ConfirmableNotificationSettingsEntity getOrCreate(ScopeType scopeType, Long scopeId) {
        return settingsRepository.findByScopeTypeAndScopeId(scopeType, scopeId)
                .orElseGet(() -> {
                    // 設定が存在しない場合はデフォルト値でレコードを新規作成
                    ConfirmableNotificationSettingsEntity defaultSettings =
                            ConfirmableNotificationSettingsEntity.builder()
                                    .scopeType(scopeType)
                                    .scopeId(scopeId)
                                    // defaultFirstReminderMinutes: NULL = リマインドなし（デフォルト）
                                    // defaultSecondReminderMinutes: NULL = リマインドなし（デフォルト）
                                    // senderAlertThresholdPercent: 80%（Entity の @Builder.Default で設定済み）
                                    .build();
                    // F10.9 サポート閲覧中は、未作成の既定行を DB に作らず既定値の一時オブジェクトで応答する。
                    if (SupportAccessContextHolder.isActive()) {
                        return defaultSettings;
                    }
                    ConfirmableNotificationSettingsEntity saved = settingsRepository.save(defaultSettings);
                    log.info("確認通知設定を新規作成: scopeType={}, scopeId={}", scopeType, scopeId);
                    return saved;
                });
    }

    /**
     * スコープの確認通知設定を更新する。
     *
     * @param scopeType                     スコープ種別
     * @param scopeId                       スコープID
     * @param firstReminderMinutes          1回目リマインド送信タイミング（分）。NULL でリマインドなし
     * @param secondReminderMinutes         2回目リマインド送信タイミング（分）。NULL でリマインドなし
     * @param senderAlertThresholdPercent   送信者アラート閾値（確認率%）
     * @param defaultUnconfirmedVisibility  デフォルト未確認者リスト公開範囲。
     *                                       NULL の場合は CREATOR_AND_ADMIN（既存挙動）を採用する
     * @return 更新後の確認通知設定エンティティ
     */
    @Transactional
    public ConfirmableNotificationSettingsEntity update(
            ScopeType scopeType,
            Long scopeId,
            Integer firstReminderMinutes,
            Integer secondReminderMinutes,
            Integer senderAlertThresholdPercent,
            UnconfirmedVisibility defaultUnconfirmedVisibility) {

        // 設定が存在しない場合はデフォルト値で作成してから更新する
        ConfirmableNotificationSettingsEntity settings = getOrCreate(scopeType, scopeId);

        ConfirmableNotificationSettingsEntity updated = settings.toBuilder()
                .defaultFirstReminderMinutes(firstReminderMinutes)
                .defaultSecondReminderMinutes(secondReminderMinutes)
                .senderAlertThresholdPercent(
                        senderAlertThresholdPercent != null ? senderAlertThresholdPercent : 80)
                .defaultUnconfirmedVisibility(
                        defaultUnconfirmedVisibility != null
                                ? defaultUnconfirmedVisibility
                                : UnconfirmedVisibility.CREATOR_AND_ADMIN)
                .build();

        ConfirmableNotificationSettingsEntity saved = settingsRepository.save(updated);
        log.info("確認通知設定を更新: scopeType={}, scopeId={}, firstReminder={}, secondReminder={}, alertThreshold={}, defaultVisibility={}",
                scopeType, scopeId, firstReminderMinutes, secondReminderMinutes, senderAlertThresholdPercent, defaultUnconfirmedVisibility);
        return saved;
    }
}
