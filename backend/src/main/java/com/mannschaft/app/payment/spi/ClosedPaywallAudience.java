package com.mannschaft.app.payment.spi;

import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.common.visibility.UserScopeRoleSnapshot;

import java.util.Objects;

/**
 * 決済無効（範囲外の閉鎖中）に、有料会員限定（visibility=CUSTOM）のコンテンツを「無料扱い」で見せてよい閲覧者の判定
 * （戦役 CMP-261201-2347 陣 A3-2・マスター裁可 2026-12-06）。
 *
 * <h2>なぜ要るか</h2>
 * <p>閉鎖中の {@code PaymentGateService} は誰に対しても「閲覧可・支払い不要」を返す。CUSTOM の可否はその結果だけで
 * 決まっていたため、閉鎖中は他テナント・非所属のログイン利用者にも本文が見えていた（検分【高】）。
 * 裁可は「閉鎖中の無料扱いは所属者だけ」＝決済が開いていれば購入できた受益者に限り、非所属・他テナントには存在を伏せる（404）。</p>
 *
 * <h2>判定</h2>
 * <p>購入できる受益者の既定判定（{@code PaymentBeneficiaryEligibilityGate} の「受益者は会員のみ」ON）と同じく、
 * 所有スコープの MEMBER 以上（純 SUPPORTER・ロールなしは除く）。組織コンテンツは配下チームの MEMBER 以上も含める
 * （{@code isInOrgDistributionAudience} 相当。スナップショットに配下の所属が載っていなければ含めない＝fail-closed）。
 * 判定材料は可視性判定が組み立て済みの {@link UserScopeRoleSnapshot} だけで、DB を引かない
 * （可視性判定は各ドメインの {@code @Transactional} 入口の中で走るため、他ドメインの Repository へ届かせない。D-3T）。</p>
 *
 * <p>既定と違う設定（「会員のみ」OFF のスコープで応援者も購入できる）は閉鎖中は反映しない。閉鎖中に見せる範囲を
 * 狭める側（fail-closed）にずれるだけで、漏洩側にはずれない（殿判断・許容）。</p>
 *
 * <p><b>作成者本人は常に可</b>（個人ブログを含む。殿判断 2026-12-07）。個人コンテンツ（所有スコープなし）には
 * 「所属者」が無いため、閉鎖中は作成者本人（と SYSTEM_ADMIN）以外には見せない。SYSTEM_ADMIN はスナップショットの
 * 規則どおり常に可。</p>
 */
public final class ClosedPaywallAudience {

    private ClosedPaywallAudience() {
    }

    /**
     * 閉鎖中の CUSTOM コンテンツを無料扱いで見せてよいか。
     *
     * @param snapshot     閲覧者のスコープロール（null は不可）
     * @param viewerUserId 閲覧者（null は未認証＝不可）
     * @param authorUserId コンテンツの作成者（閲覧者と一致すれば可）
     * @param scopeType 所有スコープ種別（{@code TEAM} / {@code ORGANIZATION}。null は個人コンテンツ）
     * @param scopeId   所有スコープ ID
     * @return 作成者本人、または所有スコープの MEMBER 以上（組織は配下チームの MEMBER 以上を含む）なら true
     */
    public static boolean canViewFree(UserScopeRoleSnapshot snapshot, Long viewerUserId, Long authorUserId,
                                      String scopeType, Long scopeId) {
        if (viewerUserId == null) {
            return false;
        }
        if (Objects.equals(viewerUserId, authorUserId)) {
            return true;
        }
        if (snapshot == null) {
            return false;
        }
        if (snapshot.isSystemAdmin()) {
            return true;
        }
        if (scopeType == null || scopeId == null) {
            return false;
        }
        ScopeKey scope = new ScopeKey(scopeType, scopeId);
        return snapshot.hasRoleOrAbove(scope, "MEMBER")
                || ("ORGANIZATION".equals(scopeType) && snapshot.hasDescendantRoleOrAbove(scope, "MEMBER"));
    }
}
