# CMP-261012-2337 探索（すり抜け）

- 日時: 2026-12-30 06:45 JST 頃（コンテナ時計）
- 対象: main の 015629ce
- コマンド: `cd backend && LANG=C.UTF-8 ./scripts/gradle-turnstile.sh ./gradlew archUnitTest --tests '*MoneyServiceAuthzEntryArchTest*'`
- 方法: `BudgetTransactionService` に認可の無い probe メソッドを足し、呼び方ごとに1個ずつ割り当てて1回の実行で判定した。
  実行後に一時的な変更はすべて削除・復元した。
- 結果: 赤（違反 19 件）。下の表の番号は probe の番号。

| # | 書き方 | 期待 | 実際 | 判定 |
|---|---|---|---|---|
| 01 | EP 内のラムダ | 捕捉 | ENTRY | 合 |
| 02 | メソッド参照 `svc::p02` | 捕捉 | ENTRY | 合 |
| 03 | 入れ子ラムダ | 捕捉 | ENTRY | 合 |
| 04 | private helper 4 段 | 捕捉 | ENTRY | 合 |
| 05 | `this::helper` 経由 | 捕捉 | ENTRY | 合 |
| 06 | EP 内の匿名クラス | 捕捉 | ENTRY | 合 |
| 07 | Controller の入れ子クラス | 捕捉 | ENTRY | 合 |
| 08 | 同名 EP。一方はラムダ内で認可、他方は無認可 | 捕捉 | ENTRY（無認可側） | 合 |
| 09a/b | 同名 EP で無認可側がラムダ内で呼ぶ（宣言順2通り） | 捕捉 | ENTRY（無認可側） | 合 |
| 10 | 同名の金銭メソッド。別オーバーロードがラムダ内で認可 | 無認可側は捕捉 | ENTRY | 合 |
| 11 | 注釈の無い abstract 基底クラスの `@GetMapping` を `@RestController` が継承 | 捕捉 | 緑（ENTRY も ORPHAN も出ない） | **漏れ** |
| 12 | interface の default メソッドに `@GetMapping`、`@RestController` が実装 | 捕捉 | 緑 | **漏れ** |
| 13 | 非 Controller の `@Component` 経由 | 範囲外 | 緑 | 文書どおり |
| 14 | Controller 内の `@EventListener`（非 Mapping） | 範囲外（厳しい側は可） | ENTRY | 可 |
| 15 | 非 Controller の `@EventListener` 経由 | 範囲外 | 緑 | 文書どおり |
| 16 | 呼び出し元なし＋`@SchedulerLock` のみ | ORPHAN | ORPHAN | 合 |
| 17 | 同＋`@Async` のみ | ORPHAN | ORPHAN | 合 |
| 18 | 同＋`@BatchEndpointExempt` のみ | ORPHAN | ORPHAN | 合 |
| 19 | 同じクラスの認可済みメソッドからだけ呼ぶ public | 定義上 ORPHAN | ORPHAN | 定義どおり |
| 21 | 金銭 Service が実装する interface 越しの呼び出し | 捕捉 | ENTRY | 合 |
| 23 | static メソッド | 捕捉 | ENTRY | 合 |
| 24 | Controller のフィールド初期化子のラムダ | 捕捉 | ENTRY（`<init>` 名義） | 合 |
| 26 | Controller A の EP → Controller B の static helper → 金銭（B の認可済み EP も helper を使う） | 境界（直接呼び出しではない） | 緑 | 境界の漏れ |
| 27 | `@RestController` をメタ注釈にした独自注釈の Controller | 捕捉が望ましい | 緑 | **漏れ** |
| 33 | EP が継承した基底クラス（Controller 注釈なし）の helper を呼ぶ | 境界（同じクラスの helper に近い） | 緑 | 境界の漏れ |

## 見つかった穴（S1 の3種と境界2つ）

1. 注釈の無い抽象基底クラスから継承した Mapping（11）。
2. interface の default メソッドに置いた Mapping（12）。
3. `@RestController` をメタ注釈にした独自注釈の Controller（27）。
4. 境界: 基底クラスの helper 経由（33）、他の Controller の static helper 経由（26）。

原因: 番人は呼び出し元の宣言クラス（トップレベル）が Controller かどうかで判定し、`ControllerEndpoints` は
宣言クラスに直接付いた `@RestController`／`@Controller` だけを見る。`ControllerEndpoints` は Wave4 の
`AuthzControllerGuardArchTest` も使うため、1〜3 は Wave4 にも同じ穴があると読める（コードからの推定で、実行はしていない）。

再現手順（11）: `budget/controller` に
`abstract class TmpBaseController { @Autowired protected BudgetTransactionService s; @GetMapping("/e11") public void e11() { s.p11(1L); } }`
と `@RestController class TmpChildController extends TmpBaseController {}` を置き、`BudgetTransactionService` に
`public void p11(Long id) {}` を足して番人を実行すると、p11 の違反が出ない。

現行 main の確認（grep）: Mapping 注釈を持つのに `@Controller` 系でないファイルは `SecurityConfig` と
`SupporterEntryRateLimitFilter` だけ（名前からして EP ではない）。extends／implements を持つ Controller は0、
Controller のメタ注釈は0。今の本番コードに、この3種の書き方は無い。

## 扱い

2026-12-30 マスター裁可「別行に起こして閉じる」。穴は別行 CMP-261230-0815（P3）で塞ぎ、それまで3種は対象外として
規約と認可の基準に明記する。

## 範囲外として文書化済みのもの

13・15 は「Controller 以外の部品を経由」「HTTP 以外の入口」として、番人の Javadoc と
`docs/conventions/backend/30-arch-guard-tests.md` に記載がある。認可した ID と渡す ID の不一致、認可と呼び出しの順序も
記載がある（今回は実行していない）。
