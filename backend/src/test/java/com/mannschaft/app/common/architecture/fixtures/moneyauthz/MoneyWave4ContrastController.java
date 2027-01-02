package com.mannschaft.app.common.architecture.fixtures.moneyauthz;

import com.mannschaft.moneyauthzfixture.pay.EntryTargetService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * fixture（CMP-261012-2337）: Wave4 と新しい金銭系の番人とで判定が分かれる EP（陣立て書 AC-6(b)(h)）。
 *
 * <p>Wave4 の BFS は {@code com.mannschaft.app} の中しか展開しないため、この Controller と委譲先だけはこのパッケージに置く
 * （残りの検体は Spring の部品走査が届かない {@code com.mannschaft.moneyauthzfixture} に置く）。
 * {@code @RestController} なので {@code @SpringBootTest} の部品走査に拾われるが、パスを固有にし、依存はすべて自前で作るので
 * 文脈の起動を壊さない（先例: {@code fixtures.UnauthorizedController}）。</p>
 */
@RestController
@RequestMapping("/fixtures/money-authz/wave4-contrast")
public class MoneyWave4ContrastController {

    private final MoneyDelegatingVerifier verifier = new MoneyDelegatingVerifier();
    private final MoneyFixtureLedgerAccessPolicy policy = new MoneyFixtureLedgerAccessPolicy();
    private final MoneyFixtureLedgerAuthorizer authorizer = new MoneyFixtureLedgerAuthorizer();
    private final EntryTargetService target = new EntryTargetService();

    /** (b) 別のクラス経由で認可に届いた後、認可なしの金銭メソッドを直接呼ぶ。Wave4 は合格、β1 は違反。 */
    @GetMapping("/delegated")
    public long viaDelegatedAuthorization(Long id) {
        verifier.verify(id);
        return target.charge(id);
    }

    /** (h) {@code *AccessPolicy} を直接呼ぶ。Wave4 は不合格のまま、新しい番人は局所の認可として扱う。 */
    @GetMapping("/policy")
    public long viaAccessPolicy(Long id) {
        policy.require(id);
        return target.charge(id);
    }

    /** (h) {@code *Authorizer} を直接呼ぶ。Wave4 は不合格のまま、新しい番人は局所の認可として扱う。 */
    @GetMapping("/authorizer")
    public long viaAuthorizer(Long id) {
        authorizer.authorize(id);
        return target.charge(id);
    }
}
