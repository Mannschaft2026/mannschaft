package com.mannschaft.app.common.architecture.fixtures.moneyauthz;

/**
 * fixture（CMP-261012-2337）: 語尾が {@code *Authorizer} の認可クラス。
 *
 * <p>新しい金銭系の番人だけが認可として扱い、Wave4 は扱わない（陣立て書 AC-6(h)）。</p>
 */
public class MoneyFixtureLedgerAuthorizer {

    /** 認可の検査（中身は無い）。 */
    public void authorize(Long scopeId) {
        if (scopeId == null) {
            throw new IllegalArgumentException("scopeId");
        }
    }
}
