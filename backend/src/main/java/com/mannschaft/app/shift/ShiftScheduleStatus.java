package com.mannschaft.app.shift;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * シフトスケジュールのステータス区分。
 *
 * <p><b>遷移表（CMP-260910-1812）</b>: 状態遷移の許否はこの enum の {@link #canTransitionTo} だけが決める。
 * 手動遷移 API（{@code ShiftScheduleService#transitionStatus}）も、エンティティの遷移メソッド
 * （{@code ShiftScheduleEntity#startCollecting} / {@code startAdjusting} / {@code publish} / {@code archive}）も、
 * 自動アーカイブバッチもこの表を通る。表は設計書
 * {@code docs/features/F03.5_shift/03_business_logic.md}「ステータス遷移表」と、FE の
 * {@code frontend/app/utils/shiftStatusTransition.ts} と一致させる。</p>
 *
 * <ul>
 *   <li>前進: DRAFT → COLLECTING → ADJUSTING → PUBLISHED → ARCHIVED（1段ずつ。飛び越しは不可）</li>
 *   <li>後戻り: PUBLISHED → ADJUSTING（公開取消）と ADJUSTING → COLLECTING（希望収集への差し戻し）の2つだけを許す
 *       （2026-12-04 マスター判断）。差し戻しは組みかけの割当・提出済みの希望・提出期限を変えない。
 *       PUBLISHED → COLLECTING のような大きな後戻りも、COLLECTING → DRAFT 等その他の後戻りも不可</li>
 *   <li>アーカイブ解除: ARCHIVED → PUBLISHED だけを許す（CMP-261203-1211 PR-2・マスター裁定）。表の上は許可だが、
 *       実行できるのは専用の解除（{@code ShiftScheduleEntity#unarchive}・{@code POST .../unarchive}）だけで、汎用の遷移 API と
 *       {@code ShiftScheduleEntity#publish} は ARCHIVED を拒否する（期間終了から {@link ShiftArchivePolicy#ARCHIVE_AFTER_DAYS} 日以内・
 *       公開履歴ありの検査を迂回させないため）。ARCHIVED からそれ以外へは移れない。同じ状態への再遷移も不可</li>
 * </ul>
 */
public enum ShiftScheduleStatus {

    /** 下書き */
    DRAFT,

    /** 希望収集中 */
    COLLECTING,

    /** 調整中 */
    ADJUSTING,

    /** 公開済み */
    PUBLISHED,

    /** アーカイブ済み */
    ARCHIVED;

    /** 許可される遷移（遷移元 → 遷移先の集合）。ここに無い組はすべて拒否する。 */
    private static final Map<ShiftScheduleStatus, Set<ShiftScheduleStatus>> ALLOWED_TRANSITIONS;

    static {
        Map<ShiftScheduleStatus, Set<ShiftScheduleStatus>> map = new EnumMap<>(ShiftScheduleStatus.class);
        map.put(DRAFT, EnumSet.of(COLLECTING));
        map.put(COLLECTING, EnumSet.of(ADJUSTING));
        map.put(ADJUSTING, EnumSet.of(PUBLISHED, COLLECTING));
        map.put(PUBLISHED, EnumSet.of(ADJUSTING, ARCHIVED));
        map.put(ARCHIVED, EnumSet.of(PUBLISHED));
        ALLOWED_TRANSITIONS = map;
    }

    /**
     * この状態から指定の状態へ遷移してよいかを判定する。
     *
     * @param target 遷移先（{@code null} は不可）
     * @return 遷移表で許可されていれば true
     */
    public boolean canTransitionTo(ShiftScheduleStatus target) {
        return target != null && ALLOWED_TRANSITIONS.get(this).contains(target);
    }

    /**
     * この状態から遷移できる状態の一覧を返す（変更不可）。
     *
     * @return 遷移先の集合
     */
    public Set<ShiftScheduleStatus> allowedTransitions() {
        return Collections.unmodifiableSet(ALLOWED_TRANSITIONS.get(this));
    }
}
