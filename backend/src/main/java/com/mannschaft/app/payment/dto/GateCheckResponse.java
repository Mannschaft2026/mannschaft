package com.mannschaft.app.payment.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/**
 * F08.9 P4: ペイウォール判定レスポンス（設計書 F08.9 02 §6 / 03_security §4）。
 *
 * <p>閲覧者本人（受益者キー＝viewer 自身）の支払い状態のみで判定した結果を返す。
 * 他人の支払いで解錠されることはない（受益者キー判定・03_security §4）。</p>
 *
 * <ul>
 *   <li>{@code accessible} — コンテンツに紐づく全ゲートの payment_item を viewer が支払い済みなら true。
 *       1つでも未充足、または判定不能（fail-safe）なら false。</li>
 *   <li>{@code titleHidden} — いずれかのゲートが {@code is_title_hidden=true} の場合 true（存在ごと秘匿・404 相当）。</li>
 *   <li>{@code requiredItems} — 未払い者へ購入導線を出すための要求項目一覧。
 *       ただし {@code titleHidden=true} のときは存在秘匿のため空配列にする（名称・金額も露出させない）。</li>
 * </ul>
 */
@Getter
@RequiredArgsConstructor
public class GateCheckResponse {

    private final boolean accessible;
    private final boolean titleHidden;
    private final List<RequiredItem> requiredItems;

    /**
     * ペイウォール解錠に必要な支払い項目（購入導線用）。
     *
     * <p>{@code satisfied} は viewer 自身がこの項目を支払い済みかどうか。</p>
     *
     * <p>{@code payable} は viewer 本人が<b>受益者として</b>この項目を購入（加入）できるか
     * （{@link com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate#isBeneficiaryEligible} と同判定。
     * CMP-261203-1523）。true の項目にだけ FE は購入ボタンを出す。判定前・判定不能は false（fail-closed）で、
     * 購入経路の認可（加入時の 404 PAYMENT_001）は従来どおり別に効く＝本フラグは導線の出し分けで、認可ではない。</p>
     */
    @Getter
    @RequiredArgsConstructor
    public static class RequiredItem {
        private final Long paymentItemId;
        private final String name;
        private final BigDecimal faceAmount;
        private final boolean satisfied;
        private final boolean payable;

        /** {@code payable} を判定していない生成元（{@code PaymentGateService}）用。payable=false（fail-closed）。 */
        public RequiredItem(Long paymentItemId, String name, BigDecimal faceAmount, boolean satisfied) {
            this(paymentItemId, name, faceAmount, satisfied, false);
        }

        /** 同じ項目の {@code payable} だけを差し替えた複製を返す。 */
        public RequiredItem withPayable(boolean newPayable) {
            return new RequiredItem(paymentItemId, name, faceAmount, satisfied, newPayable);
        }
    }
}
