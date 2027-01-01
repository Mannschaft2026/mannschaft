package com.mannschaft.app.common.architecture.fixtures.moneyauthz;

/**
 * fixture（CMP-261012-2337）: 認可クラスではない部品（語尾が認可の名前でない）が、中で認可クラスを呼ぶ。
 *
 * <p>Controller がこれを呼ぶと、Wave4 の深さ 2 の BFS は認可ありと判定する。一方、新しい番人の β1 は
 * 「別のクラスにある認可」を局所の認可として数えない（陣立て書 AC-6(b)）。</p>
 */
public class MoneyDelegatingVerifier {

    private final MoneyFixtureAccessGuard guard = new MoneyFixtureAccessGuard();

    /** 中で認可クラスを呼ぶ。 */
    public void verify(Long scopeId) {
        guard.check(scopeId);
    }
}
