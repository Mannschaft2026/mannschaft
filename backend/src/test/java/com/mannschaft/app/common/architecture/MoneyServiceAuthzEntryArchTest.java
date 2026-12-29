package com.mannschaft.app.common.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.lang.ArchRule;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【雛形・試練 CMP-261012-2337】金銭系 Service の public メソッドが認可を経ずに呼べないかを見張る番人の<b>公開 API だけ</b>。
 *
 * <p><b>このファイルは試練（先に赤になる試験）をコンパイルさせるための雛形であり、番人本体ではない。</b>
 * 判定処理はすべて {@link UnsupportedOperationException} を投げ、本番の表（{@link #RULES}）は空にしてある。
 * 出陣①が、このクラスを {@code @AnalyzeClasses}＋{@code @ArchTag(ArchUnitTestTag.ARCHUNIT)} の番人に作り替え、
 * {@code @ArchTest} の {@code FreezingArchRule.freeze(rule(RULES))} と、登録簿 22 件・除外表 15 件・判定処理を入れる。
 * 下のメソッドの名前・引数・戻り値は自己試験（{@code MoneyServiceAuthzEntryConditionTest}・
 * {@code MoneyServiceAuthzRegistryTest}）が使う契約なので、変えるときは試験も合わせて直すこと。</p>
 *
 * <h2>契約（陣立て書 第3.1版 §2・AC-1〜AC-6）</h2>
 * <ul>
 *   <li>金銭系 Service = M-A（{@link Rules#coreMoneyPackages()} の各パッケージとその下位にある {@code @Service} の具象クラス）
 *       ∪ M-B（{@link Rules#moneyEntities()} の {@code @Entity} を型引数に持つ Repository を、フィールドに持つ {@code @Service}）。</li>
 *   <li>対象メソッド = {@code AuthzTxFacadeRegistryArchTest.effectivePublicMethods} から、上位の interface で宣言された
 *       static メソッドを除いたもの。</li>
 *   <li>認可なし = メソッドかクラスに {@code @PreAuthorize}・{@code @AuthorizedInService} が無く、
 *       {@link Rules#appRootPackage()} の中を深さ 2 まで（ラムダを含めて）辿っても {@link #isAuthorizationClass} に届かないもの。</li>
 *   <li>凍結キー（1 違反 1 行・自然順・重複なし。行番号・helper の経路・ラムダの番号は含めない。引数型は参照型が
 *       {@link JavaClass#getName()}（入れ子は {@code $}）、プリミティブ型は Java の型名）:
 *     <ul>
 *       <li>γ: {@code <宣言クラス>.<名前>(<引数型, ...>) [MONEY-ORPHAN] is a money service method without authorization and without production callers}</li>
 *       <li>β1: {@code <Controller>.<EP>(<引数型, ...>) [MONEY-ENTRY] directly calls unauthorized money service method <宣言クラス>.<名前>(<引数型, ...>) without local authorization}
 *           （EP に帰属できない呼び出しも、この形式で呼び出し元を先頭に書いて違反にする）</li>
 *     </ul></li>
 * </ul>
 */
final class MoneyServiceAuthzEntryArchTest {

    /** 凍結ストアの照合キー（{@code stored.rules} のルール説明）。AC-5 で固定。 */
    static final String RULE_DESCRIPTION =
        "money service methods must not be callable without authorization (CMP-261012-2337)";

    /** γ（本番に呼び出し元が無い認可なしの金銭メソッド）の行の印。 */
    static final String ORPHAN_TAG = "[MONEY-ORPHAN]";

    /** β1（Controller が認可なしの金銭メソッドを局所の認可なしに直接呼ぶ）の行の印。 */
    static final String ENTRY_TAG = "[MONEY-ENTRY]";

    /** 金銭系 Service の種別。 */
    enum MoneyKind {
        /** 金銭の中核パッケージの下にある {@code @Service}。 */
        M_A,
        /** 登録簿の Entity の Repository をフィールドに持つ {@code @Service}。 */
        M_B
    }

    /**
     * 番人の入力一式（本番の表と、自己試験の fixture の表を同じ判定に通すため）。
     *
     * @param appRootPackage    認可の BFS で展開するアプリのルートパッケージ（本番は {@code com.mannschaft.app}）
     * @param coreMoneyPackages M-A のパッケージ（本番は payment・billing・receipt・budget・shiftbudget の 5 つ）
     * @param moneyEntities     登録簿（M-A の外にある金銭の {@code @Entity} の FQN）
     * @param excludedEntities  除外表（金額らしい列を持つが金銭系にしない {@code @Entity} の FQN → 理由）
     */
    record Rules(
            String appRootPackage,
            Set<String> coreMoneyPackages,
            Set<String> moneyEntities,
            Map<String, String> excludedEntities) {
    }

    /** 本番の表。【雛形】出陣①で登録簿 22 件・除外表 15 件・M-A の 5 パッケージを入れる。 */
    static final Rules RULES = new Rules("com.mannschaft.app", Set.of(), Set.of(), Map.of());

    private MoneyServiceAuthzEntryArchTest() {
    }

    /** 金銭系 Service（FQN → 種別）。M-A と M-B の両方に当たるものは M-A とする。【雛形】 */
    static Map<String, MoneyKind> moneyServices(JavaClasses classes, Rules rules) {
        throw notYet();
    }

    /** AC-2 の母集団: M-A のパッケージの外にある、金額らしい列を持つ {@code @Entity} の FQN。【雛形】 */
    static Set<String> moneyEntityPopulation(JavaClasses classes, Rules rules) {
        throw notYet();
    }

    /** AC-1: 登録簿の不備（空・不在・金額の型が無い・Repository が 0・M-B が 0・M-A のパッケージが空）。空なら健全。【雛形】 */
    static List<String> registryProblems(JavaClasses classes, Rules rules) {
        throw notYet();
    }

    /** AC-2: 網羅性の不備（未分類・理由が空白・古くなった除外）。空なら健全。【雛形】 */
    static List<String> coverageProblems(JavaClasses classes, Rules rules) {
        throw notYet();
    }

    /** 新しい番人の認可クラス集合（Wave4 の集合 ∪ {@code *AccessPolicy} ∪ {@code *Authorizer}）。【雛形】 */
    static boolean isAuthorizationClass(JavaClass clazz) {
        throw notYet();
    }

    /** β1 と γ の凍結キー（自然順・重複なし）。【雛形】 */
    static List<String> violations(JavaClasses classes, Rules rules) {
        throw notYet();
    }

    /** β1 の対象のうち、どの正規の EP にも帰属できない呼び出し（呼び出し元の署名を含む説明）。【雛形】 */
    static List<String> unattributedEntryCalls(JavaClasses classes, Rules rules) {
        throw notYet();
    }

    /** 凍結前のルール。説明は {@link #RULE_DESCRIPTION}、違反の行は {@link #violations} と一致する。【雛形】 */
    static ArchRule rule(Rules rules) {
        throw notYet();
    }

    private static UnsupportedOperationException notYet() {
        return new UnsupportedOperationException(
            "雛形: CMP-261012-2337 の番人本体は未実装（出陣①で実装する）");
    }
}
