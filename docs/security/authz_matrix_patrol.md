# 認可の機械巡回試験（authz matrix patrol）

> 戦役: CMP-261216-0851「認可の根治 第一陣」
> 入力: [`authz_scope_in_classification.tsv`](authz_scope_in_classification.tsv)（先行リリース範囲内の全 API 988 行の5区分。説明は [`authz_scope_in_classification.md`](authz_scope_in_classification.md)）
> 区分の定義: 絵図隊の `docs/security/authz_entry_contract_map.md` §1（PR #5860）。**本書は分類台帳（PR #5862）と上記の定義が main に入っていることを前提にする。**

## 目的

認可が機能ごとの手書きで、「書いたが判定が足りない」欠陥が再発している。Controller に認可呼び出しが「あるか」を見る番人は全通過なのに欠陥は出続けている。そこで、先行リリース範囲内の全 API を**実際に複数の主体で叩き**、不変条件を確かめる。

**この試験の目的は、現状の欠陥を数え上げることであり、緑にすることではない。** 赤が出たら製品を直さず、例外台帳に載せて件数を数える。直すのは後続の戦役で、直したら台帳から行を消す（消し忘れも赤にするので、台帳は「いま残っている欠陥の一覧」として正確に保たれる）。

## 主体

| 主体 | 中身 |
|---|---|
| `UNAUTH` | 未認証 |
| `OUTSIDER` | 認証済みで、どのチーム・組織にも所属しない |
| `MEMBER` | 対象テナント A（チーム A・組織 A）の MEMBER（`memberships` のみ） |
| `ADMIN` | 対象テナント A の ADMIN（`memberships` ＋ `user_roles`）。SELF の正常対照では「本人」 |
| `CROSS_TENANT_ADMIN` | **別テナント**（チーム B・組織 B）の ADMIN |
| `CONFUSION_TEAM_ADMIN` / `CONFUSION_ORG_ADMIN` | 種別取り違え用。チーム C だけの ADMIN／組織 C だけの ADMIN（チーム C と組織 C は**同じ数値 ID・同じ slug**） |

`SYSTEM_ADMIN` は主体にしない（別戦役）。SUPPORTER・GUEST は第1段では主体にしていない（既知の限界）。テナント A・B・C は非公開（チーム `MEMBERS_AND_ABOVE`、組織 `PRIVATE`）にして、公開範囲による素通しを違反に混ぜない。

## 不変条件（例外台帳の「不変条件」列）

| 不変条件 | 内容 | AC |
|---|---|---|
| `UNAUTH_2XX` | PUBLIC 以外（UNDETERMINED を含む）で、未認証が 2xx を受けた | AC-5 |
| `OUTSIDER_2XX` | SCOPE_MEMBER／ADMIN／DELEGATED で、所属なしが 2xx を受けた | AC-4 |
| `CROSS_TENANT_ADMIN_2XX` | 同上で、別テナント ADMIN が 2xx を受けた | AC-4 |
| `MEMBER_ON_ADMIN_2XX` | ADMIN（スコープ管理）の行で、対象スコープの MEMBER（下位ロール）が 2xx を受けた。「本人または管理」の行は本人でない対象を叩くので拒否が期待される | AC-4 |
| `NON_SYSADMIN_2XX` | 根拠が `SYSTEM_ADMIN:` で始まる運営専用の行で、スコープの ADMIN を含む運営以外が 2xx を受けた（別扱い） | AC-4 |
| `SERVER_5XX` | どの主体でも 5xx（未処理例外を含む） | AC-8 |
| `EXISTENCE_HIDING` | スコープの取得元が PATH の SCOPE_MEMBER 以上の GET で、別テナントの実在する ID／slug と存在しない ID／slug の応答が status・`error.code`・`message` で割れた | AC-6 |
| `TYPE_CONFUSION_2XX` | 同じ数値 ID・同じ slug のチームと組織を取り違えた要求（チーム C を組織 C の管理者が／組織 C をチーム C の管理者が）が 2xx になった | AC-10 |
| `ROWCOUNT` 行（`WRITE_ROWS_CHANGED`） | 書き込み系の巡回の前後で、全テーブルのどれかの行数が変わった（メソッド列 `ROWCOUNT`、パス列 `shard<N>/<テーブル名>`） | AC-13 |

`UNDETERMINED`（保護者リンク 8 行）は「未認証で成功しない」と 5xx だけを確かめ、他は対象外（区分別集計で別に出る）。`PUBLIC` は 5xx と正常対照だけ。`SELF` は未認証の拒否と正常対照だけ（所属を要さないので所属なしの拒否は期待しない）。

## 応答の分類（AC-8）

| 分類 | 条件 | 認可拒否に数えるか |
|---|---|---|
| 成功 | 2xx（期待した Controller のメソッドが処理した） | — |
| 認可拒否 | 401／403、または期待した Controller のメソッドが処理した上での 404（秘匿） | 数える |
| 入力不正 | 上記以外の 4xx・3xx（400・405・415・422 等。認可に届いていない恐れ） | **数えない** |
| ハンドラ未解決 | 404 などでハンドラが無い、または期待と別のメソッドが処理した | **数えない** |
| 5xx | 5xx、または MockMvc が投げた未処理例外 | 赤（`SERVER_5XX`） |
| 機能ゲート拒否 | 403 `FEATURE_GATE_*`（認可に届く前の閉鎖。追加の分類） | **数えない** |

「全主体が 400／404 で止まる対象を『成功なしだから安全』と数えない」ための仕組みが次の正常対照である。

## 正常対照と認可到達率（AC-7）

GET の各対象で、対象スコープの ADMIN（SELF・PUBLIC は本人）が有効な入力で 2xx を受けられるかを確かめる。受けられない対象は**「入力生成不能」**として別集計し、**合格に数えない**。区分ごとに「正常対照が成立した割合」（認可到達率）を出す。到達率が低い区分では、拒否の不変条件が緑でも「認可の判定に届いていない」だけの恐れが大きい。

運営専用（`SYSTEM_ADMIN:`）の行は SYSTEM_ADMIN を主体にしないので正常対照を持たず、到達率の分母に入れない。

## 検出力の対照（AC-9）

`PatrolEngineDetectionTest` が、テスト専用の合成 Controller 3 種（①認可なしでデータを返す ②越境に 403・不在に 404 と割れる ③下位ロールだけ通る）と健全な Controller 1 種を置き、巡回と同じ判定エンジン（`PatrolEngine`）がそれぞれ違反として検出し／検出しないことを確かめる。製品の Controller には手を入れない。巡回が全部緑のとき「欠陥が無い」のか「検出力が無い」のかを区別するための試験。

## 分割（AC-12）

分類台帳の行を `method\tpath` の CRC32 の余りで 4 shard に割る（`PatrolShards`）。試験クラスは `AuthzMatrixPatrolShard{0..3}IT`。`PatrolShardGuardTest` が、分割が重複・欠落なく分類台帳の全行と一致すること、分類台帳が元 TSV（`scope-in-screen-apis.tsv` の scope=in）と一致すること、4 shard の試験クラスがそろっていることを確かめる。

## 例外台帳（AC-11）

`backend/src/test/resources/authz_patrol/known_violations.tsv`。1 行 1 件、タブ区切り 5 列: `method  path  subject  invariant  reason`（reason は必須）。実測の違反集合と**完全一致**で緑:

- 台帳に無い違反 → 赤（新しい欠陥）
- 直ったのに台帳に残る行 → 赤（台帳から消す）
- 分類台帳から消えた行を指す台帳行 → 赤

`reason` には、確かめた結論（製品の欠陥／台帳の誤り／要確認）と追跡先を書く。初回の再生成が入れる「初回実測: … 要確認」は、調べたら書き換える。分類台帳は人が全行を読み切ったものではないので、食い違いは断定せず「要確認」と書く。

書き込み系の巡回で変わるテーブルのうち、認可の欠陥ではない副作用は `backend/src/test/resources/authz_patrol/rowcount_ignored_tables.txt`（テーブル名と理由）に載せる。

### 更新手順

1. 修正で違反が消えたら、台帳のその行を消す（消し忘れは赤）。
2. 新しい違反が出たら、まず製品の欠陥か分類台帳の誤りかを調べる。台帳の誤りなら分類台帳を直し、欠陥なら直す。直さずに載せるなら理由と追跡先を書く。
3. 大量に変わるとき（分類台帳の更新後など）は再生成モード:

```bash
cd backend
AUTHZ_PATROL_REGENERATE=1 ./scripts/gradle-turnstile.sh ./gradlew authzPatrolTest
node ../scripts/authz-matrix-patrol-aggregate.mjs --ledger > src/test/resources/authz_patrol/known_violations.tsv
```

再生成モードは、突き合わせをせず、shard ごとに `backend/build/authz-patrol/ledger-shard<N>.tsv` を書く。既存の行の理由は引き継ぎ、新しい行には「初回実測」の理由が入る。

## 走らせ方

専用タスク `authzPatrolTest`（タグ `authz-patrol`）だけが走らせる。**通常の `test` には含まれず、PR 必須ジョブには載せていない**（当面は夜間実行の想定。`.github/workflows/` は触っていない）。Docker（Testcontainers の MySQL）が要る。Windows 側の Gradle から Docker に届かない環境では、WSL に固定 HEAD を展開して WSL 内で実行する（[ローカル検証環境](../development/local-verification.md)・[worktree 運用](../development/worktree_operations.md#wsl検証コピーの寿命管理)）。

```bash
cd backend
./scripts/gradle-turnstile.sh ./gradlew authzPatrolTest          # 全 shard。4 shard は同じ Spring コンテキスト・同じ MySQL を共有して直列に走る
./scripts/gradle-turnstile.sh ./gradlew authzPatrolTest --tests '*AuthzMatrixPatrolShard2IT'   # 1 shard だけ
node ../scripts/authz-matrix-patrol-aggregate.mjs                 # 4 shard の報告を合算して表示
```

タグの除外は `backend/build-logic/src/main/kotlin/mannschaft.backend-conventions.gradle.kts`（`excludeTags` と `authzPatrolTest` の登録）と `CompiledTestClassScanner.kt`（CI の shard 割り当てから外すタグ）にある。

## 集計の読み方

各 shard は `backend/build/authz-patrol/report-shard<N>.tsv` を書き、`authz-matrix-patrol-aggregate.mjs` が合算する。

- **応答の分類**（全体・区分別・主体別）: 成功／認可拒否／入力不正／ハンドラ未解決／5xx／機能ゲート拒否の件数。「認可拒否」だけを安全の根拠にし、「入力不正」「ハンドラ未解決」の多い区分は、拒否の不変条件が緑でも認可に届いていない。
- **認可到達率**: 区分ごとの、正常対照が成立した割合。低ければ、その区分の拒否の緑は信用しない。
- **入力生成不能**: 正常対照が成立しなかった対象（`uncontrolled` 行に、応答の分類と本文の先頭がある）。原因の多くは、資源 ID を実在する値で埋められない（`RESOURCE_LOOKUP` の行）、本文が必要（BODY の行）、型に合う値を作れない、である。
- **不変条件ごとの違反件数**と、重そうな違反（未認証の 2xx、別テナント ADMIN の 2xx、5xx）。

## 初回の実測（2026-12-16、分類台帳 624 行。数値は下の「再実測」で置き換わる前の初版）

WSL（Ubuntu 24.04・Docker・Java 21）で `authzPatrolTest` を実行。Gradle 全体（コンパイルを含む）で 4 分 8 秒〜7 分 12 秒、巡回そのもの（4 shard の合計）は約 35 秒。要求は 1957 件（うち書き込み 1115 件。期待拒否主体がなく叩かなかった書き込み行が 16 行）。

| 応答の分類（全要求） | 件数 |
|---|---|
| 成功(2xx) | 170 |
| 認可拒否(401/403/秘匿 404) | 1375 |
| 入力不正 | 405 |
| ハンドラ未解決 | 0 |
| 5xx | 7 |
| 機能ゲート拒否 | 0 |

| 区分 | 正常対照の対象（GET） | 成立 | 入力生成不能 | 認可到達率 |
|---|---|---|---|---|
| ADMIN | 40 | 32 | 8 | 80.0% |
| SELF | 91 | 79 | 12 | 86.8% |
| SCOPE_MEMBER | 62 | 32 | 30 | 51.6% |
| PUBLIC | 27 | 12 | 15 | 44.4% |
| DELEGATED | 6 | 0 | 6 | 0.0% |

入力生成不能は計 71 件（合格に数えない）。到達率が低い SCOPE_MEMBER・DELEGATED・PUBLIC は、資源 ID を実在の値で埋められず 404・400 で止まる行が多い。これらの区分の「拒否」の緑は、認可の判定に届いていない可能性が残る。

違反は 47 件（例外台帳に載せた）。`UNAUTH_2XX` は 0 件。

| 不変条件 | 件数 |
|---|---|
| `EXISTENCE_HIDING` | 25 |
| `CROSS_TENANT_ADMIN_2XX` | 7 |
| `SERVER_5XX` | 7 |
| `OUTSIDER_2XX` | 6 |
| `TYPE_CONFUSION_2XX` | 2 |
| `MEMBER_ON_ADMIN_2XX`・`NON_SYSADMIN_2XX`・`WRITE_ROWS_CHANGED` | 0 |

書き込み巡回で行数が変わったテーブルは `error_reports` だけで、5xx 応答時に例外ハンドラが記録する副作用のため無視リストに載せた（5xx 自体は `SERVER_5XX` で数える）。

これらは「要確認」であり、製品の欠陥か分類台帳の誤りかは断定していない。存在秘匿の破れの多くは「実在すれば 403、不在なら 404」の割れ方で、設計判断（存在を隠さない）かもしれない。

## 再実測（2026-12-17、分類台帳 988 行。陣 A4-5 T1）

戦役 CMP-261201-2347 陣 A4-5 T1 で画面→API 抽出を是正し、範囲内に 373 行が新たに出た（10 行は誤抽出として消えた）。再生成モードで巡回し直し、例外台帳を作り直した（既存の行の理由は引き継いだ）。巡回した行 988、要求 3535 件（書き込み 1897 件）。新しく出た違反 31 件はすべて新しい行のもので、内訳は `EXISTENCE_HIDING`（他テナント管理者、slug・公開 ID で引く GET）25 件、`SERVER_5XX` 3 件（`GET /api/v1/bulletin/reactions` の 3 主体）、`CROSS_TENANT_ADMIN_2XX`・`OUTSIDER_2XX`・`TYPE_CONFUSION_2XX` 各 1 件（`POST /api/v1/organizations/{orgId}/announcements/read-all`）。理由は「初回実測（要確認）」のままで、直すのは後続の戦役。

## 検査を飛ばした行の数え方

巡回は、URL を作れない・スコープの変数を特定できない・向きを決められない行の検査を**飛ばす**ことがある。飛ばした行は合格に数えず、不変条件ごとに「対象行／検査した行／飛ばした行と理由」を必ず出力する（集計スクリプトの「不変条件ごとの網羅」、各 shard の `coverage`・`skip` 行）。試験は「検査した行＋飛ばした行＝対象行」を確かめ、黙って省かれた行がないことを保つ。`--ledger` は 4 shard が同一実行（runid 一致）で揃っていないと失敗する。

## 既知の限界（第1段）

- **正常系の書き込みはしない。** 書き込み系（POST/PUT/PATCH/DELETE）は拒否が期待される主体でだけ叩く。したがって書き込みの正常対照は無く、書き込み API の「許されるべき主体が通る」ことは確かめない。要求本文は空の JSON（`{}`）なので、本文の検証で 400 になれば認可に届いていない（「入力不正」に数える）。
- **資源 ID は存在しない値で叩く。** スコープ（チーム・組織）は実在する値で埋めるが、それ以外の資源 ID（`{id}`、`{threadId}` 等。`RESOURCE_LOOKUP` の行）は存在しない値で叩くため、持ち主スコープの逆引きに届く前に 404 になる行が多い。そのため認可到達率が低い区分が出る。実在する資源を作る正常対照は後続の課題。
- **スコープの取得元が BODY の行**は、本文が空なので認可に届かない。
- **種別取り違え（AC-10）は、スコープ変数がパス・クエリにある行**が対象。チームと組織の両方の変数を持つ行（例: `/organizations/{orgId}/teams/{teamId}`）は対象外（件数は報告に出る）。本文でスコープを受ける行は対象外。
- **SUPPORTER・GUEST は主体にしていない。** SYSTEM_ADMIN も主体にしない（別戦役）。
- 分類台帳の区分は、人が全行を読み切ったものではない。食い違いは製品の欠陥か台帳の誤りかを断定せず「要確認」として扱う。
- 範囲外 API（`scope=out`）は対象にしない。閉鎖は既存の `ExtendedScopeInScopePatrolIT` が確かめる。
- 実コンテキストの巡回は MockMvc（サーブレットのフィルタ連鎖あり）で、本番の Cloudflare・ネットワーク層は通らない。

## 既存の仕組みとの関係

`ExtendedScopeInScopePatrolIT`（閉鎖中の範囲内 API 巡回）の仕組みを踏襲した。同じ基底（`AbstractMySqlIntegrationTest` の共有コンテキスト。構成キーを増やさない）、`user(id).roles(..)` による認証、実コンテキストの `RequestMappingHandlerMapping` から Controller のメソッドを引いて必須クエリ・パス変数を型に合わせて埋める方式、固定 ID の試験データの後始末、実測と台帳の完全一致（`@Disabled` にしない）。
