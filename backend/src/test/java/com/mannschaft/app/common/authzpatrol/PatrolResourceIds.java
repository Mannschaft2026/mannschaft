package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.Tenant;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlSpec;

import java.util.Optional;

/**
 * 組（shard）ごとに作った実在資源（戦役 CMP-261216-0851 第2段、資源隊 → 主体隊への受け渡し口。契約表 §6.3）。
 * {@code createResources} の中で作り、以後は読むだけ。
 *
 * <p>契約表の案との違い: 保持者（チーム・組織・本人）の別を {@link Holder} で指定する。テナント B の資源は
 * {@code id(kind, holder, Tenant.B)}（{@link #idOfTenantB} はその短縮）。主体隊と資源隊の合流（統合隊）で {@link Tenant#B} に寄せた。</p>
 *
 * <p>{@link #valueFor} は {@code spec.resource()}（資源変数のテナント。既定はスコープと同じ {@code spec.tenant()}）に従う:
 * {@link Tenant#A}・{@link Tenant#C} は A の実在資源、{@link Tenant#B} は B の実在資源、{@link Tenant#MISSING} は不在の値。
 * スコープの存在秘匿の比較側（{@code UrlSpec.missingScope()}）はスコープだけ不在・資源は A の実在資源。子資源の検査（AC-12・AC-13）は {@code RealUrls#childUrl} が子の変数だけ別テナントで引く。</p>
 */
interface PatrolResourceIds {

    /** 資源の持ち主の種類。チーム配下・組織配下・個人（作成者本人）。 */
    enum Holder {TEAM, ORG, USER}

    /**
     * 種別・保持者の、テナント A（既定）の実在資源の ID（数値は String に、UUID・slug・トークンもそのまま）。
     * {@link Tenant#MISSING} は存在しない値（存在秘匿の比較用）、{@link Tenant#C} は A の資源（スコープだけが別テナント）、
     * {@link Tenant#B} は別テナント B の資源。
     * 作っていない種別は empty。
     */
    Optional<String> id(PatrolResourceKind kind, Holder holder, Tenant tenant);

    /** テナント B（別テナント）の実在資源の ID（{@code id(kind, holder, Tenant.B)} と同じ）。 */
    default Optional<String> idOfTenantB(PatrolResourceKind kind, Holder holder) {
        return id(kind, holder, Tenant.B);
    }

    /** 資源の作成者（作成者本人の経路の主体を選ぶため）。テナント A。作っていなければ -1。 */
    long authorOf(PatrolResourceKind kind, Holder holder);

    /** パス変数・クエリ引数の値（{@code RealUrls#value} が呼ぶ）。資源変数でない、または作っていない種別なら empty。 */
    Optional<String> valueFor(PatrolRow row, String varName, String prevSegment, UrlSpec spec);

    /**
     * 書き込みで消費される資源（削除・状態遷移）の作り直しの口。状態の復元は {@code PatrolStateGuard} が持つので、
     * 資源隊は「同じ種別の新しい実在の ID」を返す。作れなければ empty。
     */
    Optional<String> freshId(PatrolResourceKind kind, Holder holder);
}
