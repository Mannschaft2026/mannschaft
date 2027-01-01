package com.mannschaft.moneyauthzfixture.web;

import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureAccessGuard;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.IntentionallyPublic;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.moneyauthzfixture.client.EntryChargeFacade;
import com.mannschaft.moneyauthzfixture.pay.EntryTargetService;
import java.util.function.LongSupplier;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * fixture: β1（Controller の EP が、認可なしの金銭メソッドを局所の認可なしに直接呼ぶ）の陽性・陰性（陣立て書 §2.4・AC-6(c)(d)）。
 */
@RestController
@RequestMapping("/money-fixture/entry")
public class EntryJudgementController {

    private final MoneyFixtureAccessGuard guard = new MoneyFixtureAccessGuard();
    private final EntryTargetService target = new EntryTargetService();
    private final EntryChargeFacade facade = new EntryChargeFacade();

    /** 局所の認可が無い → β1 違反。 */
    @GetMapping("/plain")
    public long plain(Long id) {
        return target.charge(id);
    }

    /** EP 本体で認可クラスを直接呼ぶ → 違反にしない。 */
    @GetMapping("/guarded")
    public long guardedInBody(Long id) {
        guard.check(id);
        return target.charge(id);
    }

    /** {@code @PreAuthorize} → 違反にしない。 */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/pre-authorized")
    public long preAuthorized(Long id) {
        return target.charge(id);
    }

    /** 監査済みマーカー {@code @AuthorizedInService} → 違反にしない。 */
    @AuthorizedInService
    @GetMapping("/in-service")
    public long markedAuthorizedInService(Long id) {
        return target.charge(id);
    }

    /** 監査済みマーカー {@code @AuthorizedByPathConfig} → 違反にしない。 */
    @AuthorizedByPathConfig("検体: SecurityConfig のパス単位の認可")
    @GetMapping("/path-config")
    public long markedAuthorizedByPathConfig(Long id) {
        return target.charge(id);
    }

    /** 監査済みマーカー {@code @IntentionallyPublic} → 違反にしない。 */
    @IntentionallyPublic("検体: 意図的に公開")
    @GetMapping("/public")
    public long markedIntentionallyPublic(Long id) {
        return target.charge(id);
    }

    /** 監査済みマーカー {@code @SelfScopedEndpoint}（メソッドに付く）→ 違反にしない。 */
    @SelfScopedEndpoint("検体: 認証主体に束縛")
    @GetMapping("/self-scoped")
    public long markedSelfScoped(Long id) {
        return target.charge(id);
    }

    /** EP 本体のラムダの中で認可クラスを呼ぶ → 違反にしない。 */
    @GetMapping("/lambda-guarded")
    public long guardedInsideLambda(Long id) {
        Runnable check = () -> guard.check(id);
        check.run();
        return target.charge(id);
    }

    /** ラムダの中から金銭メソッドを呼ぶ。ラムダは名前の部分の EP に帰属し、局所の認可が無い → β1 違反（キーは EP の署名）。 */
    @GetMapping("/lambda-call")
    public long callsInsideLambda(Long id) {
        LongSupplier call = () -> target.charge(id);
        return call.getAsLong();
    }

    /** 同じクラスの helper を深さ 3（EP → helperOne → helperTwo → helperThree が認可クラスを呼ぶ）で認可 → 違反にしない。 */
    @GetMapping("/helper-depth-three")
    public long helperAuthorizedAtDepthThree(Long id) {
        helperOne(id);
        return target.charge(id);
    }

    private void helperOne(Long id) {
        helperTwo(id);
    }

    private void helperTwo(Long id) {
        helperThree(id);
    }

    private void helperThree(Long id) {
        guard.check(id);
    }

    /** 同じクラスの helper を深さ 4 でしか認可に届かない → β1 違反。 */
    @GetMapping("/helper-depth-four")
    public long helperAuthorizedOnlyAtDepthFour(Long id) {
        relayOne(id);
        return target.charge(id);
    }

    private void relayOne(Long id) {
        relayTwo(id);
    }

    private void relayTwo(Long id) {
        relayThree(id);
    }

    private void relayThree(Long id) {
        relayFour(id);
    }

    private void relayFour(Long id) {
        guard.check(id);
    }

    /** 自分で認可している金銭メソッドを呼ぶ → 違反にしない。 */
    @GetMapping("/authorized-target")
    public long callsSelfAuthorizedTarget(Long id) {
        return target.authorizedCharge(id);
    }

    /** 認可する部品（Facade）を経由し、金銭メソッドを直接は呼ばない → 違反にしない。 */
    @GetMapping("/facade")
    public long viaFacade(Long id) {
        return facade.charge(id);
    }
}
