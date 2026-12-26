# 保守用関数共通化 工程表

## 目的と調査結果

保守の重複候補を棚卸しし、振る舞いを保ったまま共通化する。調査基準は `ad0dae11b`。

- FE: `app` の `.ts` / `.vue` 2,613ファイル、20,944関数（匿名関数を含む）。テスト・生成物を除き、コメントと空白を除去した60字超の一致を抽出。409群・961箇所。
- BE: JavaParser 3.27.1 / Java 21でJava 9,586ファイルを解析（失敗0）、実装を持つメソッド24,141件。同一本体（コメント除去・AST整形、変数名保持、空本体除外）は649群・2,363箇所。6整形行以上かつ空白除外80字以上は156群・427箇所。
- 一致は共通化可能数を示さない。引数、戻り値、呼び出し側の意味、エラー順序、境界条件を個別に確認して採否を決める。

## 作業範囲と順序

| 順 | 対象・担当 | 作業と完了基準 | 検証 |
|---|---|---|---|
| 0 | 全体・殿 | FE/BE調査と本工程表を突合。重複を機械的一致だけで決めず、AC1〜5と対象箇所を確認して着手順を確定。 | 対象一覧、差分、依存関係を照合。現時点は未検証。 |
| 1 | FE通常14・FE担当 | AST一致を初回対象とし、Activity、Blog、FileSharing、QuickMemo、Skill、Survey、Tag、bulletin Categories/Threads、chatQuery、Notification、Timelineに加え、同仕様で変数名だけ異なるMatching/Votingを共通化。null/undefinedだけ省略し、空文字・0・falseを保持。`?`なし。順序、String変換、符号化、chatの既存exportを維持。 | 入力不変、各値の保持・省略、代表APIの完成URL、既存exportを確認（AC1）。 |
| 2 | FE村6・FE担当 | `useVillageApi`、`useVillageEventApi`、`useVillageFeatureApi`、`useVillageMatchApi`、`useVillageMembershipApi`、`useVillagePhase3Api` を共通化。空文字も省略し、非空時だけ`?`を付ける。引数null可。 | 入力不変、null/空/値、代表APIの完成URLを確認（AC2）。 |
| 3 | BEスコープ・BE担当 | repairplan Item/Scenario/QuoteKanban/BoardHandoverPack用ヘルパを共通化。ヘルパ単体では大小混在の`team(s)`、`organization(s)`、`org(s)`のみ許容し、`Locale.ROOT`を使う。`@RequireRepairPlanModule`のGuardが`org(s)`を先に拒否する既存AOP順を維持し、HTTP受理範囲を広げない。 | ヘルパ単体でnull、空、前後空白、不明値が`INVALID_SCOPE`となることと許可値を確認。Guard先行と例外順不変も確認（AC3/5）。 |
| 4 | BE表示・BE担当 | Dashboard/Timeline用ヘルパは別関数として共通化。既定ロケールによる小文字化を維持し、ヘルパ単体で`org(s)`を拒否。Guard/AOP順を維持し、HTTP受理範囲を広げない。 | ヘルパ単体の許可値、`org(s)`拒否、エラー`COMMON_001`、If-Match不変を確認。Guard先行と例外順不変も確認（AC4/5）。 |
| 5 | FE/BE担当、殿統合 | 各担当の差分と検証記録を統合し、認可・DB・APIインターフェース、例外順序、I/Oが不変か確認。途中失敗は純関数のみ、例外は従来どおり伝搬。 | AC1〜5を差分とテスト結果へ対応付け、テスト・実機・CI結果を記録。全て未実行の間は未検証のまま扱う。 |

FE通常群の内訳は、Activity/Blog/FileSharing/QuickMemo/Skill/Survey/Tag、bulletin Categories/Threads、chatQuery、Notification/Timeline、Matching/Voting。Performance/Ticket/Receipt/Promotion/ServiceRecordは引数省略可、Translationは空文字省略・`?`なし、FriendForward/FriendTeamsは空文字保持・`?`付きで規則が違うため今回の初回対象外。Inboxは配列appendの別契約のため保留。FE通常群とFE村は異なるクエリ規則なので別関数とする。BEのスコープ正規化2系統も許容値・大小文字規則・エラー仕様が異なり、統合しない。並行実装は可能だが、統合・検分は全担当の差分と試験結果が揃ってから行う。

## 後続候補と採否

| 候補 | 判断 | 根拠・依存 |
|---|---|---|
| 村 `extractApiError` 6箇所 | 今回は保留 | 優先順位の差がある。例外・エラー表示の順序を変えずに共通化できる根拠が不足。6箇所の順序仕様を個別に確認してから別作業で判断。 |
| `scopeBase` 25箇所 | 今回は保留 | 型の差があり、単純共通化は型安全性や呼び出し契約を変える可能性。型差と利用側を整理する作業が先。 |
| gamification `buildPeriodLabel` 2箇所 | 今回は保留 | 年跨ぎの期間境界を確認する必要がある。期間仕様と境界テストを別途揃えて判断。 |
| schedule `validateAcademicYearRange` 2箇所 | 今回は保留 | 年度境界の扱いを先に明確化する必要がある。境界仕様・テストを別途揃えて判断。 |

## 受け入れ条件・記録

- **AC1** FE通常14箇所の省略・保持・URL規則と既存exportを維持し、入力不変と完成URLを確認。
- **AC2** FE村6箇所の省略・`?`規則、null引数、入力不変と完成URLを確認。
- **AC3** repairplan系4利用先でヘルパ単体の許容値と`INVALID_SCOPE`を確認。GuardのAOP先行、HTTP受理範囲不変も確認。
- **AC4** Dashboard/Timeline系ヘルパ単体の別関数、既定ロケール小文字化、`org(s)`拒否、`COMMON_001`、If-Match不変を確認。GuardのAOP先行とHTTP受理範囲不変を維持。
- **AC5** 認可・DB・APIインターフェース・例外順序を変えず、I/Oを増やさない。純関数外の途中失敗処理を追加せず、既存例外を伝搬。

**現状:** 調査値と候補を記載した段階。コード変更、テスト、実機確認、CIはいずれも未検証。各担当は実施後、対象、コマンドまたは確認内容、結果、未解決点をこの文書または担当PRに記録し、ACごとに結果を紐付ける。着手台帳#6458の反映後に、計画検分、試練・出陣、検分、実機、探索、CIへ進む。
