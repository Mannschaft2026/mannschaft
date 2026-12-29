package com.mannschaft.moneyauthzfixture.web;

import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureAccessGuard;
import com.mannschaft.moneyauthzfixture.pay.EntryTargetService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * fixture: β1 の対象の境界（陣立て書 AC-6(d) の 4 種のうち 3 種。残る 1 種は {@code client.StandaloneMappingHolder}）。
 *
 * <ul>
 *   <li>{@link #hiddenMapping} — Controller 自身の、public でない Mapping メソッド（上流に EP が無い）→ 帰属できない → 違反</li>
 *   <li>{@link Nested#nestedMapping} — Controller の中の、Controller 注釈の無い入れ子クラスの Mapping メソッド → 帰属できない → 違反</li>
 *   <li>{@link #viaHelper} — Mapping でない helper。逆に辿ると正規の EP（{@link #guardedHelperEntry}・{@link #openHelperEntry}）に届き、
 *       その EP の局所の認可で判定される</li>
 * </ul>
 */
@RestController
@RequestMapping("/money-fixture/attribution")
public class AttributionBoundaryController {

    private final MoneyFixtureAccessGuard guard = new MoneyFixtureAccessGuard();
    private final EntryTargetService target = new EntryTargetService();

    /** public でない Mapping メソッド。正規の EP ではなく、呼び出す EP も無い。 */
    @GetMapping("/hidden")
    long hiddenMapping(Long id) {
        return target.charge(id);
    }

    /** helper 経由・EP 本体で認可 → 違反にしない。 */
    @GetMapping("/guarded-helper")
    public long guardedHelperEntry(Long id) {
        guard.check(id);
        return viaHelper(id);
    }

    /** helper 経由・局所の認可なし → β1 違反（キーは EP の署名）。 */
    @GetMapping("/open-helper")
    public long openHelperEntry(Long id) {
        return viaHelper(id);
    }

    private long viaHelper(Long id) {
        return target.charge(id);
    }

    /** Controller 注釈の無い入れ子クラス。トップレベルが Controller なので β1 の対象だが、正規の EP は持たない。 */
    public static class Nested {

        private final EntryTargetService nestedTarget = new EntryTargetService();

        @GetMapping("/nested")
        public long nestedMapping(Long id) {
            return nestedTarget.charge(id);
        }
    }
}
