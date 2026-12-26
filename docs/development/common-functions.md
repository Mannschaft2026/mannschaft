# 保守用関数共通化 工程表

## 調査範囲と採用方針

調査基準は `ad0dae11b`。重複候補は共通化可能数ではなく、呼び出し契約と境界条件で採否を判断する。

- FE: `app` の `.ts` / `.vue` 2,613ファイル、20,944関数（匿名含む）。Vueは先頭`script`、TSはトークン間を空白1個に正規化し、60字超かつ複数ファイルに出現する関数を抽出。409群・961箇所。
- BE: JavaParser 3.27.1 / Java 21で9,586ファイル（解析失敗0）、実装メソッド24,141件。同一本体（コメント除去・AST整形、変数名保持、空本体除外）は649群・2,363箇所。6整形行以上かつ空白除外80字以上は156群・427箇所。同一ファイル内重複も含む。

## 工程と実績

| 順 | 対象・担当 | 契約・作業 | 実績・完了基準 |
|---|---|---|---|
| 1 | FE通常14・FE担当（AC1） | AST一致を初回対象に、Activity、Blog、FileSharing、QuickMemo、Skill、Survey、Tag、bulletin Categories/Threads、chatQuery、Notification、Timeline。Matching/Votingも同仕様として採用。null/undefinedのみ省略し、空文字・0・falseを保持、`?`なし。順序、String変換、符号化、chat既存exportを維持。 | 実装: `buildApiQuery`。`frontend/app/utils/apiQuery.spec.ts`で入力不変、値の保持・省略、完成URLとexportを確認。FE正規Nuxt 12ファイル55件合格（1 worker、`hookTimeout=600000`）、変更TS23件lint合格、旧20関数92比較一致。独立検分指摘0。 |
| 2 | FE村6・FE担当（AC2） | `useVillageApi`、`useVillageEventApi`、`useVillageFeatureApi`、`useVillageMatchApi`、`useVillageMembershipApi`、`useVillagePhase3Api`。空文字も省略し、非空時だけ`?`。引数null可。 | 実装: `buildVillageApiQuery`。`frontend/app/utils/apiQuery.spec.ts`で入力不変、null/空/値、代表URLを確認。上記FE検証を実施。 |
| 3 | BE repairplan・BE担当（AC3） | Item/Scenario/QuoteKanban/BoardHandoverPack共通ヘルパ単体では大小混在の`team(s)`、`organization(s)`、`org(s)`を許可し`Locale.ROOT`を使う。`@RequireRepairPlanModule`のGuardが`org(s)`を先に拒否するAOP順を維持し、HTTP受理範囲を広げない。 | 実装: `RepairPlanScopeNormalizer.normalizeScope`。`RepairPlanScopeNormalizerTest`で`normalizeScope`と`normalizeScopePathSegment`の単体契約を確認。Guard/AOP・If-Match等は6 Controllerの既存25メソッドとクラス注釈のAST一致を確認。 |
| 4 | BE Dashboard/Timeline・BE担当（AC4） | 別ヘルパで既定ロケール小文字化を維持し、単体では`org(s)`拒否。Guard/AOP順とHTTP受理範囲を維持。 | 実装: `RepairPlanScopeNormalizer.normalizeScopePathSegment`。`RepairPlanScopeNormalizerTest`で単体契約を確認。Guard/AOP・If-Match等は6 Controllerの既存25メソッドとクラス注釈のAST一致を確認。 |
| 5 | 統合・殿（AC5） | 変更範囲、契約、試験結果を統合。 | FE/BE製品コード合計197行純減。 |

FE通常と村では省略・URL規則が異なり、BEのスコープ2系統も許容値・大小文字・エラー仕様が異なるため別関数とする。認可、DB、APIインターフェース、例外順序は維持し、I/Oを増やさない。途中失敗は純関数内に閉じ、既存例外を伝搬する。

## 今回の対象外

- FE Performance/Ticket/Receipt/Promotion/ServiceRecord: 引数省略可。Translation: 空文字省略・`?`なし。FriendForward/FriendTeams: 空文字保持・`?`付き。Inbox: 配列append。いずれも通常群と異なる契約。
- `scopeBase` 25箇所: 総称候補（`buildBase` / `base`等を含む）。型差があり、共通化で型安全性・呼び出し契約を変える懸念があるため保留。
- 村 `extractApiError` 6箇所: 6者内の処理は一致するが、既存`utils/apiError.ts`との違いがあるため保留。
- gamification `buildPeriodLabel` 2箇所: 年跨ぎ境界の仕様確認が先。
- schedule `validateAcademicYearRange` 2箇所: 年度境界の仕様確認が先。

## 承認・依存順

ユーザー承認により、着手台帳#6458の反映待ち中に隔離worktreeで実装・検証を先行。FEとBEは独立して進行可能。実装PRの作成は台帳反映後に行う。実機・CIの結果は各実装PRに記録する。

## 最終検証結果

- BE: Gradle `bootJar` 成功。単体41件、既存関連25件、ArchUnit 40件、整合性2件、計108件すべて成功。実API 72要求（修繕6経路、権限・scope別）は期待値と一致。
- 実機: クイックメモの作成・検索・削除、村のPC/スマホ検索、修繕タイムライン・カンバンはAPI 200とタブ遷移まで、他チーム拒否・匿名ログイン誘導も確認。FE全20画面の網羅確認ではない。管理者画面ではグラフ空白（Chart.jsのline未登録）と、カンバン取得中だけ作成ボタンと利用不可表示が併存し、取得後は解消することを確認。
- 残件: 申し送りの既存の組織ヘッダー欠落による400、任期パス違いによる404があり、全画面合格とは扱わない。別課題CMP-261226-1915（台帳PR #6461、申し送りの問題）およびCMP-261226-1923（台帳PR #6462、管理者画面の問題）。
