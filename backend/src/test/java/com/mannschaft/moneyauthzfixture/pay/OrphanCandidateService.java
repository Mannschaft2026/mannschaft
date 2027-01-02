package com.mannschaft.moneyauthzfixture.pay;

import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureAccessGuard;
import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureLedgerAccessPolicy;
import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureLedgerAuthorizer;
import com.mannschaft.app.common.security.AuthorizedInService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

/**
 * fixture（M-A）: γ（本番に呼び出し元が無い、認可なしの金銭メソッド）の陽性・陰性と、自己認可の BFS の境界。
 *
 * <p>どのメソッドにも、このクラスの外からの呼び出しは無い。</p>
 */
@Service
public class OrphanCandidateService {

    private final MoneyFixtureAccessGuard guard = new MoneyFixtureAccessGuard();
    private final MoneyFixtureLedgerAccessPolicy policy = new MoneyFixtureLedgerAccessPolicy();
    private final MoneyFixtureLedgerAuthorizer authorizer = new MoneyFixtureLedgerAuthorizer();

    /** (a) 2149 型: 認可が無く、ID だけを受け取り、呼び出し元が 1 つも無い → γ 違反。 */
    public void deleteRate(Long rateId) {
        if (rateId == null) {
            throw new IllegalArgumentException("rateId");
        }
    }

    /** {@code @PreAuthorize} 付き → 呼び出し元が無くても違反にしない。 */
    @PreAuthorize("hasRole('ADMIN')")
    public void preAuthorized(Long id) {
        sameClassOnly(id);
    }

    /** {@code @AuthorizedInService} 付き → 違反にしない。 */
    @AuthorizedInService
    public void authorizedInService(Long id) {
        sameClassOnly(id);
    }

    /** 同じクラスの中からだけ呼ばれる → 外部の呼び出し元が無いので γ 違反。 */
    public void sameClassOnly(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("id");
        }
    }

    /** (d) 自己認可: 深さ 2（自分 → stepOne → stepTwo が認可クラスを呼ぶ）で届く → 認可あり。 */
    public void selfAuthorizedAtDepthTwo(Long id) {
        stepOne(id);
    }

    private void stepOne(Long id) {
        stepTwo(id);
    }

    private void stepTwo(Long id) {
        guard.check(id);
    }

    /** (d) 自己認可: 深さ 3（自分 → hopOne → hopTwo → hopThree が認可クラスを呼ぶ）でしか届かない → 認可なし → γ 違反。 */
    public void selfAuthorizedOnlyAtDepthThree(Long id) {
        hopOne(id);
    }

    private void hopOne(Long id) {
        hopTwo(id);
    }

    private void hopTwo(Long id) {
        hopThree(id);
    }

    private void hopThree(Long id) {
        guard.check(id);
    }

    /** ラムダの中で認可クラスを呼ぶ → 認可あり。 */
    public void authorizedInsideLambda(Long id) {
        Runnable check = () -> guard.check(id);
        check.run();
    }

    /** {@code *AccessPolicy} を呼ぶ → 新しい番人の集合では認可あり。 */
    public void authorizedByAccessPolicy(Long id) {
        policy.require(id);
    }

    /** {@code *Authorizer} を呼ぶ → 新しい番人の集合では認可あり。 */
    public void authorizedByAuthorizer(Long id) {
        authorizer.authorize(id);
    }
}
