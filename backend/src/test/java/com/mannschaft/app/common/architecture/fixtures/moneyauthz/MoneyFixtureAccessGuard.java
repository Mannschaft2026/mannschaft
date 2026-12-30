package com.mannschaft.app.common.architecture.fixtures.moneyauthz;

/**
 * fixture（CMP-261012-2337）: Wave4 の集合に入る認可クラス（語尾 {@code *AccessGuard}）。
 *
 * <p>Spring の Bean にしない（注釈を付けない）。金銭系の番人の自己試験 {@code MoneyServiceAuthzEntryConditionTest} だけが使う。</p>
 */
public class MoneyFixtureAccessGuard {

    /** 認可の検査（中身は無い。呼び出しの形だけが検体）。 */
    public void check(Long scopeId) {
        if (scopeId == null) {
            throw new IllegalArgumentException("scopeId");
        }
    }
}
