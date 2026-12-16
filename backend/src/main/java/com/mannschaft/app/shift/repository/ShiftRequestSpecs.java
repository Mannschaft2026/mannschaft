package com.mannschaft.app.shift.repository;

import com.mannschaft.app.shift.ShiftRequestInputSource;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import org.springframework.data.jpa.domain.Specification;

/**
 * シフト希望の JPA Specification。代理入力集計汚染防止のため、
 * リポジトリ操作は必ずこのクラス経由で行う。
 *
 * <p>入力者の軸は 2 つある（CMP-261204-2259）。F14.1 の代理入力（{@code isProxyInput}）と、
 * シフト管理者による管理者入力（{@code inputSource = ADMIN}）。自動割当は両者を区別せず全件を使う
 * （本 Specification は使わない）。統計で本人だけの入力を数えるときは {@link #byPersonOnly()} を使う。</p>
 */
public class ShiftRequestSpecs {

    private ShiftRequestSpecs() {}

    /** 本人入力のみ（代理入力と管理者入力を除外）。統計・集計に使用する。 */
    public static Specification<ShiftRequestEntity> byPersonOnly() {
        return (root, query, cb) -> cb.and(
                cb.isFalse(root.get("isProxyInput")),
                cb.equal(root.get("inputSource"), ShiftRequestInputSource.SELF));
    }

    /** シフト管理者が入力した希望のみ（CMP-261204-2259）。統計で本人入力と区別するために使う。 */
    public static Specification<ShiftRequestEntity> byAdminInputOnly() {
        return (root, query, cb) -> cb.equal(root.get("inputSource"), ShiftRequestInputSource.ADMIN);
    }

    /** 代理入力・管理者入力を含む全件。監査・管理画面用。 */
    public static Specification<ShiftRequestEntity> includingProxy() {
        return (root, query, cb) -> cb.conjunction();
    }
}
