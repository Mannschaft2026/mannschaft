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
| `SUPPORTER` | 第2段（主体隊）。テナント A の `memberships(role_kind=SUPPORTER)` だけ（MEMBER 行なし）。実効ロールは SUPPORTER |
| `GUEST` | 第2段（主体隊）。テナント A の `user_roles(GUEST)` だけ（`memberships` なし。本番の GUEST の形）。実効ロールは GUEST |
| `DEPUTY_ADMIN` | 第2段（主体隊）。テナント A の在籍（MEMBER）＋ `user_roles(DEPUTY_ADMIN)`。権限グループなし（「権限なし DEPUTY」） |
| `DEPUTY_ADMIN_DELEGATED` | 第2段（主体隊）。同じ形で、委譲の契約表の権限名すべてを DEPUTY_ADMIN 向けの権限グループで付与（「必要権限ありの DEPUTY」） |

`SYSTEM_ADMIN` は主体にしない（別戦役）。SUPPORTER・GUEST・DEPUTY_ADMIN は第2段（主体隊）で足した（下の「第2段の主体」）。テナント A・B・C は非公開（チーム `MEMBERS_AND_ABOVE`、組織 `PRIVATE`）にして、公開範囲による素通しを違反に混ぜない。

## 不変条件（例外台帳の「不変条件」列）

| 不変条件 | 内容 | AC |
|---|---|---|
| `UNAUTH_2XX` | PUBLIC 以外（UNDETERMINED を含む）で、未認証が 2xx を受けた | AC-5 |
| `OUTSIDER_2XX` | SCOPE_MEMBER／ADMIN／DELEGATED で、所属なしが 2xx を受けた | AC-4 |
| `CROSS_TENANT_ADMIN_2XX` | 同上で、別テナント ADMIN が 2xx を受けた | AC-4 |
| `MEMBER_ON_ADMIN_2XX` | ADMIN（スコープ管理）の行で、対象スコープの MEMBER（下位ロール）が 2xx を受けた。「本人または管理」の行は本人でない対象を叩くので拒否が期待される | AC-4 |
| `NON_SYSADMIN_2XX` | 根拠が `SYSTEM_ADMIN:` で始まる運営専用の行で、スコープの ADMIN を含む運営以外が 2xx を受けた（別扱い） | AC-4 |
| `SERVER_5XX` | どの主体でも 5xx（未処理例外を含む） | AC-8 |
| `EXISTENCE_HIDING` | スコープの取得元が PATH の SCOPE_MEMBER 以上の GET で、別テナントの実在する ID／slug と存在しない ID／slug の応答が status・`error.code`・`message` で割れた。比較側は**親スコープだけ**を不在にし、子資源の ID は実在側と同じ（テナント A の実在資源。`UrlSpec.missingScope()`）に固定する。子資源の差はスコープ軸に数えず `CHILD_EXISTENCE_HIDING` でだけ数える（Codex 検分の指摘2で直した。直す前は子資源も不在に置き換えていたため、子資源だけで割れる行がスコープ軸にも計上されていた） | AC-6 |
| `TYPE_CONFUSION_2XX` | 同じ数値 ID・同じ slug のチームと組織を取り違えた要求（チーム C を組織 C の管理者が／組織 C をチーム C の管理者が）が 2xx になった | AC-10 |
| `ROWCOUNT` 行（`WRITE_ROWS_CHANGED`） | 書き込み系の巡回の前後で、全テーブルのどれかの行数が変わった（メソッド列 `ROWCOUNT`、パス列 `shard<N>/<テーブル名>`） | AC-13 |
| `SUPPORTER_ON_ADMIN_2XX`・`GUEST_ON_ADMIN_2XX` | ADMIN 区分（運営専用を除く）の行で、テナント A の SUPPORTER・GUEST が 2xx を受けた（読み・書き） | 第2段 AC-15 |
| `DEPUTY_WITHOUT_PERMISSION_2XX` | DELEGATED 区分の行で、必要権限なし・代替経路なしの DEPUTY_ADMIN が 2xx を受けた。契約表で DEPUTY 自体に許可がある行（ロール・本番 seed の既定権限）は対象外。①委譲 DEPUTY の正常対照が成立しない行では、拒否（400・404 を含む）を拒否の成功に数えない | 第2段 AC-16 |
| `CHILD_EXISTENCE_HIDING` | 要否表で存在秘匿が「要」の子資源の行で、別テナント管理者・非所属に対する実在の子資源と不在の子資源の応答が割れた（`EXISTENCE_HIDING` とは別名。親スコープと子資源の両方で割れる行は両方が出る） | 第2段 AC-12 |
| `CHILD_CROSS_TENANT` | 自テナントの親スコープに他テナントの子資源 ID を差し込んだ要求が、不在の子資源と同じ拒否にならない（または 2xx） | 第2段 AC-13 |
| `CONTRACT_DENY_2XX`・`CONTRACT_ALLOW_DENIED` | 個別契約（B4・T6・T12）で、拒否が期待される主体が 2xx を受けた／許可が期待される主体が認可拒否を受けた | 第2段 AC-17 |
| `DELEGATED_AUTHOR_PATH` | 契約表で代替経路が作成者本人（`AUTHOR`）の DELEGATED 行で、権限なし DEPUTY が**自分の作成した**実在資源への要求を認可で拒否された（代替経路が効いていない）。他人（管理者）の作成した資源への同じ主体の 2xx は `DEPUTY_WITHOUT_PERMISSION_2XX` | 第2段 AC-16 ② |
| `WRITE_STATE_CHANGED` | 拒否が期待される書き込み要求（拒否の主体・種別取り違え・子資源の比較と、**期待ステータスが 2xx でない個別契約**。Codex 3回目の検分の指摘1）の前後で、巡回が作った資源の内容（行の集合とハッシュ）が変わった（UPDATE・論理削除・物理削除・INSERT。変えた状態は次の要求の前に要求前へ復元する）。仕組みは「第2段の隔離基盤」 | 第2段 AC-5 |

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

**到達率の目標判定（AC-10）**: 集計スクリプトは、SCOPE_MEMBER・PUBLIC・ADMIN・SELF・DELEGATED の **5 区分すべて**について、GET の正常対照の到達率（分母は分類台帳の正常対照対象 GET 全件に固定）が 80% 以上かを判定し、1 区分でも「未達」「分母 0 件」「分母が分類台帳と不一致」なら検算の失敗として非 0 で終わる（通常の集計・`--ledger` とも）。以前は表に「未達」と出すだけで終了コードに効かず、DELEGATED は無条件に「別枠」と表示して判定から外していた（Codex 5回目の検分の指摘2）。

## 検出力の対照（AC-9）

`PatrolEngineDetectionTest` が、テスト専用の合成 Controller 3 種（①認可なしでデータを返す ②越境に 403・不在に 404 と割れる ③下位ロールだけ通る）と健全な Controller 1 種を置き、巡回と同じ判定エンジン（`PatrolEngine`）がそれぞれ違反として検出し／検出しないことを確かめる。製品の Controller には手を入れない。巡回が全部緑のとき「欠陥が無い」のか「検出力が無い」のかを区別するための試験。

## 分割（AC-12）

分類台帳の行を `method\tpath` の CRC32 の余りで 4 shard に割る（`PatrolShards`）。試験クラスは `AuthzMatrixPatrolShard{0..3}IT`。`PatrolShardGuardTest` が、分割が重複・欠落なく分類台帳の全行と一致すること、分類台帳が元 TSV（`scope-in-screen-apis.tsv` の scope=in）と一致すること、4 shard の試験クラスがそろっていることを確かめる。違反型（不変条件）の既知一覧の正本は `PatrolEngine.INVARIANTS` で、`Violation` と網羅（`coverage`・`skip`）はこれ以外の名前を受け付けない（登録漏れは出た時点で例外）。`PatrolShardGuardTest` は写しを持たずにこの一覧と `Subject` を引いて例外台帳の主体・不変条件を確かめ、さらに巡回の本体のソースに現れる違反型らしい名前（`_2XX` 等で終わる大文字の文字列）と既知一覧が双方向に一致することを確かめる（Codex 5回目の検分の指摘3。`DELEGATED_AUTHOR_PATH` を番人の写しに登録し忘れていた）。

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

## 分類台帳の食い違いは PR の段階で止める（CMP-261227-2201）

巡回は夜間だけで、PR の必須チェックに載せていない。そのため API を足した PR が分類台帳を追わなくても緑のまま main に入り、夜間検査（`PatrolShardGuardTest` の「分類台帳と元 TSV の一致」）が赤のまま溜まった。

対策として、`scripts/authz-scope-in-classification-check.mjs`（分類台帳と元 TSV のキー集合の一致。Java も Docker も要らず 1 秒未満）を、`backend-ci.yml` の `detect` ジョブで全 PR・merge group に対して走らせ、必須チェック「Compile & Test」の gate で判定する。

- 新しい必須ジョブを足さない理由: ランナーの順番待ちが増える。また `paths` で絞った必須チェックは、該当しない PR で永久に pending になる。
- パス条件を付けない理由: 1 秒未満で終わり、FE だけ・docs だけの PR でも元 TSV や台帳は変わりうる。
- 元 TSV の再生成漏れは、同じジョブの「範囲内画面 API 一覧の照合」が止める。2つ合わせて、API の増減が台帳まで届くことを保証する。
- 検査しないもの: 契約表（`delegated_contracts.tsv`・`child_existence_contracts.tsv`）の追従、区分の正しさ、例外台帳との一致。これらは従来どおり夜間の巡回で分かる。

## 走らせ方

専用タスク `authzPatrolTest`（タグ `authz-patrol`）だけが走らせる。**通常の `test` には含まれず、PR 必須ジョブには載せていない**（夜間実行は `.github/workflows/authz-patrol-nightly.yml`。下の「第2段の結果」）。Docker（Testcontainers の MySQL）が要る。Windows 側の Gradle から Docker に届かない環境では、WSL に固定 HEAD を展開して WSL 内で実行する（[ローカル検証環境](../development/local-verification.md)・[worktree 運用](../development/worktree_operations.md#wsl検証コピーの寿命管理)）。

```bash
cd backend
./scripts/gradle-turnstile.sh ./gradlew authzPatrolTest          # 全 shard。4 shard は同じ Spring コンテキスト・同じ MySQL を共有して直列に走る
./scripts/gradle-turnstile.sh ./gradlew authzPatrolTest --tests '*AuthzMatrixPatrolShard2IT'   # 1 shard だけ
node ../scripts/authz-matrix-patrol-aggregate.mjs                 # 4 shard の報告を合算して表示し、検算に失敗したら非0で終わる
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

## 第2段の隔離基盤（再現性と状態の隔離。戦役 CMP-261216-0851 第2段）

後続の隊（資源隊・主体隊）が**実在の資源を作り、正常に成功し得る書き込みも叩く**ようになる前に入れた土台。試験コードだけの変更で、製品は変えていない。部品はすべて `backend/src/test/java/com/mannschaft/app/common/authzpatrol/`。

| 部品 | 役割 |
|---|---|
| `PatrolIds` | チーム・組織・利用者の ID と slug の払い出し（AC-3） |
| `PatrolSandbox` | 巡回が作った行の記録と後始末。拡張点の入口（AC-4・AC-6） |
| `PatrolStateGuard` | 書き込み要求ごとの状態比較と復元（AC-5） |
| `PatrolWritePolicy` | 正常に成功し得る書き込みの許可リスト（AC-6） |
| `PatrolFixtures` | 試験データを入れる SQL（巡回と対照試験が共有） |

### 採番（AC-3）

試験データの ID は、系列（`tenants`＝チーム・組織、`users`）ごとに `max(DB の最大 ID, この JVM で払い出し済みの最大値, 下限) + 100` より先の帯から払い出す（`PatrolIds.allocate`）。slug は通番と乱数で、払い出し済みの集合と照合して重複させない。

- 以前は「DB の最大 ID + 1000 + shard×10」だった。先に走った組が後始末で行を消すと最大 ID が戻り、**次の組が同じ ID を再利用**する。ID をキーに持つキャッシュ（利用者の locale・権限・機能ゲート等）が前の組の値を返す温床で、実行順で結果が変わる恐れがあった。いまは払い出し済みの帯は後始末で戻らないので、同じ JVM で先に走った組（後始末済みを含む）と重ならない。
- 別の JVM が同じ DB を同時に使う構成では、払い出しの直前に DB の最大 ID を読んで既存の行と重ならないようにする。同時の取り合いは主キー重複で失敗して表に出る（黙って別の行を壊さない）。
- 試験: `PatrolIdsTest`（単体）、`PatrolSandboxIT#ac3_採番は既存行と後始末済みの行に重ならない`（既存行と衝突させる対照）、`AuthzMatrixPatrolBase#ac1_同一JVMで作り直して再実行しても同じ`（作り直しの ID が先の実行と違う）。組の単独実行・逆順実行の結果は下の「実測」。

### 後始末（AC-4）

巡回が作った識別子は、**作る前に** `PatrolSandbox` へ記録する（`recordUser`・`recordTeam`・`recordOrg`、資源は `registerOwned`・`recordRow`）。後始末（`cleanup`）は次の順に消し、最後に何も残っていないことを検算する（残れば例外）。

1. 資源隊が登録した表の行（`registerOwned` の条件に合う行、`recordRow` の主キー）
2. 巡回の最中に勝手に増えた行（`registerEphemeral`。既定は `error_reports` と、その子表（`error_report_id` を持つ表）。作成時点の最大 ID より後の行）
3. 記録した利用者・チーム・組織の ID を、`user_id`・`team_id`・`organization_id`・`scope_type`＋`scope_id` の列に持つ全テーブルの行
4. 利用者・チーム・組織の本体

**記録のない既存行は、消さず、内容も変えない**（削除は記録した識別子の集合だけを条件にする）。準備・読み取り・書き込みのどこで例外になっても、`PatrolSandbox#guarded` が後始末してから例外を投げ直す。失敗した組は結果の保持も捨てる（次の呼び出しは新しい ID で作り直す）。クラスの終わり（`@AfterAll`）も同じ後始末を呼ぶ。

**`error_reports` の扱い（AC-6）**: 5xx 応答のとき `GlobalExceptionHandler` が記録する副作用の行。`rowcount_ignored_tables.txt` で行数比較（`WRITE_ROWS_CHANGED`）からは外しているが、**巡回の終了後には残さない**（上の 2.）。判定は「組の作成時点の最大 ID より後の行」なので、巡回の最中に同じ DB へ別の JVM が `error_reports` を書く構成では、その行も巻き込んで消しうる（通常の `authzPatrolTest` は JVM ごとに専用の MySQL なので起きない）。

試験: `PatrolSandboxIT#ac4_*`（準備途中・読み取り途中・書き込み途中の例外注入。全テーブルの行数が巡回前と一致し、巡回が作っていない既存行（チーム・利用者・所属・専用表）が全列とも変わらない）、`#ac4_一時的な行は残らない`、`AuthzMatrixPatrolBase#ac1_同一JVMで作り直して再実行しても同じ`（実コンテキストの巡回の後、`error_reports` を含む全テーブルの行数が巡回前に戻る）。

### 書き込みの状態比較と復元（AC-5）

書き込み系の要求のたびに、`PatrolStateGuard` が要求の**前後**で巡回が作った資源の内容（行の集合と、行ごとの全列の SHA-256）を比べる。

- 見るもの: 利用者・チーム・組織の本体、`memberships`・`user_roles` のうち巡回の持ち物、資源隊が登録・記録した行。未登録のテーブルは見ない（増減は組の終了時の全テーブル行数比較 `WRITE_ROWS_CHANGED` が拾う）。
- 差の種類: INSERT（行が増えた）、物理削除（行が減った）、論理削除（`deleted_at` が NULL から値になった）、UPDATE（そのほかの列が変わった）。
- 取り方（短縮隊で変えた。比べる対象のテーブル・行・列は減らさない）: ①要求の前後でサーバ全体の InnoDB の行操作の累計（`Innodb_rows_inserted/updated/deleted`）が同じなら、どの行も変わっていない ②累計が増えていれば全監視テーブルの要約（行数と全列のハッシュの排他的論理和。`UNION ALL` の 1 往復）を比べる ③要約が違えば全行を取り、差を説明して復元する。詳しくは下の「短縮（AC-23）」。
- **拒否が期待される書き込み**（`Purpose.DENIED_EXPECTED`。拒否の主体・種別取り違え・子資源の比較）と、**拒否を期待する個別契約**（`Purpose.CONTRACT` で期待ステータスが 2xx でないもの。B4・T6・T12 の拒否側）で差が出たら違反 `WRITE_STATE_CHANGED`（証拠に表ごとの差を書く）。DB を更新してから期待どおり 403 を返す形も、復元はしたうえで違反に数える（Codex 3回目の検分の指摘1。直す前は `DENIED_EXPECTED` だけが対象で見逃した）。**許可リストに登録した正常対照・許可を期待する個別契約（T12 の SUPPORTER など）・作成者本人の経路**（`Purpose.AUTHOR_CONTROL`）の変更は違反にしない（要求前へ戻すだけ）。
- どの場合も、差があれば**次の要求の前に要求前の状態へ復元**する（増えた行は削除、減った行は INSERT、変わった行は主キーで UPDATE。生成列は書かない）。復元のあと取り直して要求前と一致しなければ `PatrolStateRestoreException` を投げ、**当該の組を失敗として中断する**（赤にする）。要求が途中例外で終わったときも、投げ直す前に同じ復元をする（`WriteGuard#abort`）。
- 試験: `PatrolSandboxIT#ac5_*`。UPDATE・論理削除・物理削除・INSERT がそれぞれ成功する合成 Controller（認可なし。standalone の MockMvc だけに載せ、通常のコンテキストには載せない）を、拒否が期待される主体で叩き、①`WRITE_STATE_CHANGED` を検出する ②すべての要求が同じ初期状態から始まる（後続の主体が同じ初期状態を観測する）③巡回が作っていない既存行が変わらない、を確かめる。対照として復元しない（`WriteGuard.NONE`）と初期状態がずれることも確かめる。`PatrolWritePolicyTest` は判定エンジン側（違反にする・しない、例外時・復元失敗時の流れ）。実コンテキストの巡回では `AuthzMatrixPatrolBase#ac5_書き込みで状態が変わらない` が例外台帳と突き合わせる。

### 書き込みの許可リスト（AC-6）

書き込みを叩いてよい主体は次の 2 つだけ。それ以外の主体で叩こうとすると `PatrolEngine#requireWriteAllowed` が例外にする。

1. 拒否が期待される主体（`PatrolEngine#deniedSubjects` と、種別取り違えの主体）
2. `PatrolWritePolicy` に（メソッド・パス・主体）を明示した、正常対照（`withControl`。2xx を期待）と個別契約（`withContract`。期待するステータスを決める）

登録した書き込みも、2xx で成功した変更を含め、**すべて AC-5 の検出・復元の対象**になる。正常対照が期待どおりに成功しなかったときは「入力生成不能」に積み、合格に数えない。未認証は登録できない。登録は `AuthzMatrixPatrolBase#writePolicy` が主体隊（`PatrolPrincipalContracts`）と資源隊（`PatrolResourceControls`）を順に呼んで作る（下の「第2段の主体」）。

### 後続の隊が足す口

`AuthzMatrixPatrolBase` の次のメソッドだけを編集すれば足りる（ほかの部品は触らない）。

| 足すもの | 場所 | 使い方 |
|---|---|---|
| 実在資源の作成と登録（資源隊） | `createResources(Fixture, PatrolSandbox)` | 試験データと同じトランザクションの中で呼ばれる。資源を INSERT したら、その表と「巡回が作った行」を選ぶ条件を `sb.registerOwned("表名", "team_id IN ({teams})")`（`{users}`・`{teams}`・`{orgs}` は記録済みの ID の列挙に置換される）で登録する。条件で選べない行は `sb.recordRow("表名", "主キー列", 値)`。巡回の最中に勝手に増える表は `sb.registerEphemeral("表名", "主キー列", "子表の外部キー列 または null")`。登録した行は、後始末と書き込みごとの状態比較（UPDATE・論理削除・物理削除・INSERT の検出）の対象になる。**作った行を登録しない資源は、後始末も状態比較も及ばない**ので、作ったら必ず登録すること |
| 正常対照・個別契約の書き込み（主体隊・資源隊） | `writePolicy()` | `PatrolWritePolicy.builder().withControl("POST", "/api/v1/…", Subject.ADMIN, "{…本文…}").withContract(…).build()` を返す。行（メソッド・パス）と主体を明示する。本文は省略すると空の JSON |
| 新しい主体 | `Fixture#userOf` と `createPrincipals`（主体隊が足した。`createResources` より前に呼ばれる） | 利用者の ID は `PatrolIds.JVM.allocate("users", …)` の帯から取り、作る前に `sb.recordUser` で記録する |

ID・slug は必ず `PatrolIds.JVM` から取る（固定値・最大 ID＋定数は使わない）。報告（`report-shard<N>.tsv`）には、実際に MockMvc へ発行した要求数（`meta clientCalls`）、巡回をやり直した通番とプロセス ID（`runinfo`）、書き込みで状態を復元した回数（`meta writeRestores`）が出る。

### 第2段の実測（2026-12-17、WSL2 Ubuntu 24.04・Docker・OpenJDK 21、`origin/main` = `75450110c8` に本段を載せたもの）

**再現性（AC-1）**: 同じコミットで `authzPatrolTest` を連続 5 回、毎回別の Gradle プロセス・別のテスト JVM・別の MySQL コンテナで走らせた（5 回の JVM の pid はすべて別）。

| 回 | 違反件数（shard 0／1／2／3） | 発行した要求数（`clientCalls`。shard 0／1／2／3） | 違反集合 |
|---|---|---|---|
| 1〜5 | 88（19／18／29／22） | 3535（901／864／981／789）。5 回とも同数 | 5 回とも完全一致（例外台帳 88 行とも一致で緑） |

`clientCalls` は MockMvc へ実際に発行した要求の数（判定エンジンの `calls` とは別に数える）。毎回、組ごとの巡回の通番（`runinfo` の `serial`）が 1・3・5・7 と進み、結果の保持（`RUNS`）を使い回していないことを示す。同じ JVM 内の再利用は `AuthzMatrixPatrolBase#ac1_同一JVMで作り直して再実行しても同じ`（4 shard とも緑）が、試験データを新しい ID で作り直して巡回し直し、違反集合・要求数が同じで、後始末のあと全テーブルの行数が戻ることを確かめる。

**実行順と単独実行（AC-3）**: クラスの実行順を逆（`PatrolReverseClassOrderer`。shard 3 → 0 の順。`runinfo` の通番も 7・5・3・1）にした 1 回、shard 2 だけの単独実行、shard 0 だけの単独実行で、組ごとの違反集合は全体実行（5 回）と完全一致。単独実行は shard 2 が 29 件・981 要求、shard 0 が 19 件・901 要求で、全体実行と同じ。

**揺れの追加実測（AC-2）**: 物見隊（`authz_matrix_patrol_stage2_survey.md`）の新規 JVM・新規 MySQL での 23 回に続き、残る候補の「同じ DB を複数 JVM・複数 shard が共有する構成」を実測した。1 つの MySQL コンテナを 2 つのテスト JVM（A=スキーマを作る、B=`ddl-auto: none` で A のスキーマを使う）が共有し、両方の最初の試験の前に待ち合わせて、4 shard すべてを**同時に**巡回させた（共有 DB 用の差分は使い捨てで、リポジトリには入れていない）。

- 結果: A・B とも違反 88 件・要求 3535 件で、5 回の実測と完全一致。`/teams/{slug}/modules`・`/organizations/{slug}/modules` の 2 件は、A・B のどちらでも `実在=403 COMMON_002 / 不在=404 COMMON_005` の `EXISTENCE_HIDING` として出た。ID は A が 206・526・846・1166、B が 101・421・741・1061（チーム A の ID）で、同時に払い出しても衝突しなかった。
- **揺れは 23＋1 回の実測で再現しなかった。modules の 2 件は安定した違反**（`EXISTENCE_HIDING`。実在する slug は門で 403、不在の slug は引数の束縛で 404 と割れる構造）。原因は特定できていない。揺れが見えたら、その回の `report-shard*.tsv` と HEAD を残すこと。
- 副次的に分かったこと（巡回の判定ではなく、巡回の**後始末の検算**の限界）: 同じ DB を別の JVM が同時に使うと、`error_reports`（作成時の最大 ID より後の行を消す）に相手の行が混ざり、後始末の検算（`error_reports=1` が残る）と、上の同一 JVM 再実行の「全テーブルの行数が戻る」検算が偽の赤になる。通常の `authzPatrolTest` は JVM ごとに専用の MySQL を使うので起きない。共有 DB で走らせる構成を恒常化するなら、`error_reports` の行を巡回の持ち物として識別する（例: 要求の記録に巡回の識別子を持たせる）改修が要る。

**所要**: 巡回本体（`meta millis`。4 shard の合計）は約 90 秒（以前の約 1 分に、要求ごとの状態比較が加わった分）。1 shard あたり 18〜30 秒で、書き込み要求は 1 shard あたり 417〜506 件（そのたびに状態を取る）。Gradle 全体は、この検証環境では 1 回 約 8 分（Spring コンテキストと MySQL の起動を含む。ほかの検証が走っている間は遅くなる）。

**台帳との差**: この HEAD では、実測の違反 88 件が例外台帳の 88 行と完全一致した。`GET /api/v1/teams/{teamId}/members/{memberId}/action-memos`（`CROSS_TENANT_ADMIN`・`EXISTENCE_HIDING`）は台帳に載っている。`WRITE_STATE_CHANGED` は 0 件（書き込み要求の前後で、巡回が作った資源の状態が変わった要求はなかった）。

逆順の実行のしかた: Gradle の init script（リポジトリ外）で、テスト JVM に `junit.jupiter.testclass.order.default=com.mannschaft.app.common.authzpatrol.PatrolReverseClassOrderer` を渡す（`allprojects { tasks.withType(Test).configureEach { systemProperty '…', '…' } }`）。`./gradlew -I <init script> authzPatrolTest`。単独実行は `--tests '*AuthzMatrixPatrolShard2IT'`。

## 第2段の実在資源（資源隊。戦役 CMP-261216-0851 第2段）

資源 ID に存在しない固定値を入れていたため、正常対照（管理者）が 404 で認可まで届かない行が多かった。巡回の準備段階（`createResources`）で、テナント A・B（と公開ページ専用の公開テナント D）に実在資源を作り、パス変数をその実在値で埋める。

- 作り手は `PatrolResourceBuilders`（種別は `PatrolResourceKind`）。種別ごとに別トランザクションで作り、作った行は `PatrolSandbox` へ登録して後始末・状態比較の対象にする。UUID 主キーの行は `registerOwned` の `UUID_TO_BIN` 条件で登録する。
- 作った種別: 掲示板（カテゴリ・スレッド・返信・フォルダ）、スケジュール（チーム・組織・個人）とそのコメント、ブログ記事（公開版・プレビュー）、アンケート、チームページ、メンバープロフィール、ToDo、プロジェクト、タイムライン投稿、クイックメモ、活動記録、確認通知、会員証、チャットチャンネルとメッセージ。
- 変数名・パスから資源への対応は `PatrolResourceValues` の規則表。主体隊へは `PatrolResourceIds`（`id`・`idOfTenantB`・`authorOf`・`valueFor`・`freshId`）で渡す。テナント B は統合後、主体隊の `Tenant.B`（`UrlSpec` の別テナント）に寄せ、`idOfTenantB(kind, holder)` は `id(kind, holder, Tenant.B)` の別名にした（下の「第2段の統合」）。
- 公開テナント D は PUBLIC・ACTIVE のチーム・組織で、PUBLIC 区分の行だけが使う。A・B・C は非公開のまま。
- 作れない種別は黙って飛ばさず、報告の `unsupported` 行と集計の「未対応」に出る（`PatrolResourcesTest`）。
- 到達率の分母は分類台帳上の正常対照対象 GET 全件に固定する。URL を作れない行・未解決の行も分母に入れ、分母 0 は達成にしない。未到達の行には理由区分（資源未対応／本文必須／外部依存／製品の不具合疑い）を付けて `unreached` 行に出し、`scripts/authz-matrix-patrol-aggregate.mjs --unreached` で見る。

資源隊単独の到達率（前 → 後。目標 80%。統合後の値は下の「第2段の統合」）: SCOPE_MEMBER 72/130 (55.4%) → 107/130 (82.3%)、PUBLIC 13/28 (46.4%) → 27/28 (96.4%)、ADMIN 41/52 (78.8%) → 46/52 (88.5%)、SELF 107/127 (84.3%) → 111/127 (87.4%)。DELEGATED は 4/16 → 6/16（権限の seed は主体隊の担当）。

実在資源で新しく見えた違反は 1 件（`GET .../surveys/{surveyId}/respondents` の存在秘匿、実在=403 SURVEY_013 / 不在=404 SURVEY_001）で、例外台帳に登録した。違反は計 89 件。

## 第2段の主体（主体隊。戦役 CMP-261216-0851 第2段）

第2段で主体に SUPPORTER・GUEST・DEPUTY_ADMIN（権限なし／委譲権限つき）を足し、未完 P1 で最も多い型（サポーター・ゲストに見える／書ける、権限なしで書ける）を機械で測れるようにした。契約（期待値）の正本は `authz_matrix_patrol_stage2_contracts.md`（契約隊）。

### 部品

| 部品 | 役割 |
|---|---|
| `PatrolPermissionSeed` | 巡回の準備で `roles`・`permissions`・`role_permissions` を本番と同じ内容にする。baseline（`db/migration-baseline/B*.sql`）の INSERT を正規表現で抜いて**名前で**引き直して入れ（試験の ID は baseline と一致しない）、baseline より後の V の `INSERT INTO permissions`／`role_permissions` の文（V288・V293 など。名前で引く冪等の文）をそのまま流す。手で列挙しないので本番の追加に追従する。入れた後に `role-permissions` キャッシュを消す（A 型の判定は `@Cacheable`）。マスタなので組の後始末・状態比較の対象にしない |
| `PatrolPrincipals` | 主体 4 人（上の「主体」表）を組ごとに作り、`PatrolSandbox` に記録する。委譲 DEPUTY の権限グループ（`permission_groups`・`permission_group_permissions`・`user_permission_groups`）と、T12 の前提の組織 A の通常投稿も作る。正常対照・個別契約の書き込みが作る行の表（`timeline_posts`・`timeline_post_reactions`・`bulletin_threads`・`confirmable_notification_settings`・`confirmable_notification_drafts`・`permission_group_permissions`）を `registerOwned` で登録し、後始末と書き込みごとの状態比較・復元の対象にする |
| `delegated_contracts.tsv` ＋ `PatrolDelegations` | 委譲の契約表（契約隊 §1.4 の 115 行）。列は「メソッド・パス・型（A／B／MIXED）・必要権限・権限なし DEPUTY の扱い（`DENY`＝拒否／`ROLE`＝ロールで許可／`DEFAULT`＝本番 seed の既定権限で許可）・代替経路（`NONE`／`AUTHOR`＝作成者本人）・根拠」 |
| `child_existence_contracts.tsv` ＋ `PatrolChildContracts` | 子資源の存在秘匿の要否表（契約隊 §3.7 の 451 行に、main 取り込みで範囲内に入った 4 行を足した 455 行。要 386・不要 63・未確認 6） |
| `PatrolPrincipalContracts` | 主体隊の書き込みの許可リスト。個別契約 B4・T6・T12 と、DELEGATED の書き込み行すべての正常対照（ADMIN・委譲 DEPUTY。権限なし DEPUTY に許可がある行は権限なし DEPUTY も） |
| `PatrolResourceIds`・`PatrolResourceControls` | 資源隊との受け渡しの口（契約隊 §6）。統合後は `AuthzMatrixPatrolBase#resources()` が資源隊の `PatrolResources` を返し、`PatrolResourceControls.bodies` が正常対照の本文を渡す（下の「第2段の統合」）。実在資源の無い子資源は「資源未対応」として数える（黙って飛ばさない）。作成者本人の経路は、資源隊が権限なし DEPUTY 名義の資源（`PatrolResources.Side.AUTHOR`。`AUTHOR_KINDS` の 6 種別）を作り、`UrlFactory#authorUrl` がそれで URL を作る。作れない行は `authorSkipReason` の行ごとの理由（どの前提資源が無いか）で飛ばす |
| `PatrolContractTablesTest` | 委譲の契約表と分類台帳の DELEGATED 行（運営専用を除く）が一対一、要否表の行が分類台帳に同じ区分で載っていること、**逆方向に分類台帳で資源 ID 変数を持つ行（パス変数からスコープ変数を除いたものがある行。正本 §3.2 の抜き方）がすべて要否表に同じ資源変数で載っていること**を確かめる（分類台帳だけ増えて契約表が追従しないと赤。逆方向は Codex 検分の指摘4で足した。陽性・陰性の対照つき） |

`writePolicy()` は、主体隊（`PatrolPrincipalContracts.register`）と資源隊（`PatrolResourceControls.register`）を順に呼ぶ 2 段の形にした。

### 検査のしかた

- **AC-15** ADMIN 区分（運営専用を除く）の行で、SUPPORTER・GUEST を拒否が期待される主体にする（読み・書き。書き込みも叩く）。2xx なら `SUPPORTER_ON_ADMIN_2XX`・`GUEST_ON_ADMIN_2XX`。
- **AC-16** DELEGATED 区分の各行を契約表に従って検査する。
  1. ①委譲権限つき DEPUTY（`DEPUTY_ADMIN_DELEGATED`）＝許可。GET は直接叩き（到達率 `DELEGATED/READ/DEPUTY_ADMIN_DELEGATED`）、書き込みは許可リストの正常対照（`DELEGATED/CONTROL/DEPUTY_ADMIN_DELEGATED`）。2xx でなければ「入力生成不能」に積む。
  2. ②代替経路: 契約表で権限なし DEPUTY に許可がある行（`ROLE`・`DEFAULT`）は権限なし DEPUTY を正常対照として叩く（`DELEGATED/READ/DEPUTY_ADMIN`・`DELEGATED/CONTROL/DEPUTY_ADMIN`）。作成者本人の経路（`AUTHOR`）は、権限なし DEPUTY が**自分の作成した**実在資源（掲示板のスレッド・返信、予定コメント、アンケート〔公開・下書き〕。返信・予定コメントの親は管理者の作った資源で、親の作成者の経路で許可されないようにする）を同じ要求で叩き（書き込みは正常対照の本文。到達率 `DELEGATED/AUTHOR/DEPUTY_ADMIN`）、2xx なら成立、認可拒否なら `DELEGATED_AUTHOR_PATH`。あわせて③の他人（管理者）の作成した資源への同じ主体の要求が認可で拒否されたこと（2xx は③の違反）を確かめて検査済みにする。自分の資源への要求が認可に届かなければ「作成者本人の要求が認可に届かない」、資源を作れなければ「資源未対応（作成者本人の経路）: <行ごとの理由>」で飛ばす（Codex 3回目の検分の指摘2。直す前は 12 行とも無条件に「資源未対応」だった）。
  3. ③権限なし DEPUTY（`DEPUTY_ADMIN`）＝拒否。2xx なら `DEPUTY_WITHOUT_PERMISSION_2XX`。**①が 2xx にならない行では、③の拒否（400・入力不備の 404 を含む）を拒否の成功に数えない**（`DEPUTY_WITHOUT_PERMISSION_2XX` の「飛ばした」に理由つきで積む）。2xx は①に関わらず違反として数える。
- **AC-12** 要否表で「要」の行だけ、親スコープ＝テナント A で、実在の子資源と不在の子資源の応答（status・`error.code`・`message`）を別テナント管理者・非所属で比べる。割れたら `CHILD_EXISTENCE_HIDING`（`EXISTENCE_HIDING` とは別名なので、重複排除でどちらかが消えることはない）。「不要」「未確認」・運営専用の行は外し、要否と資源種別ごとの件数を報告の `childExcluded` 行に出す。書き込み行は、比べる 2 主体がどちらも拒否の期待される主体のときだけ叩き、正常対照に有効な本文が登録されていれば同じ本文で叩く（指摘1）。**実在・不在の両側が認可に届かずに同じ応答（入力不正の 400 など・ハンドラ未解決・機能ゲート・5xx）になった比較は検査に数えず**、「比較の両側が認可に届かず同じ応答（検査に数えない）: <応答分類>」の理由で飛ばす（AC-13 も同じ）。分類台帳で資源 ID 変数を持つのに要否表に無い行は、`CHILD_EXISTENCE_HIDING`・`CHILD_CROSS_TENANT` の対象に数えて「契約表未登録」の理由で飛ばし、`childExcluded` 行にも「契約表未登録」で出す（指摘4。黙って消えない）。
- **AC-13** 別テナント管理者が自テナント B の親スコープに A の実在の子資源 ID を差し込んだ要求と、同じ親スコープで不在の子 ID の要求を比べる（「A の管理者が A の親スコープに B の子資源 ID」の鏡像。テナントの役割を入れ替えただけ）。割れる、または 2xx なら `CHILD_CROSS_TENANT`。親スコープがパスに無い行は越境を作れないので理由つきで飛ばす。
- **AC-17** 個別契約は有効な本文・実在資源で叩く（契約隊 §4）。B4 掲示板の新規投稿＝SUPPORTER 403・GUEST 403、T6 タイムラインの TEAM・ORG 新規投稿＝SUPPORTER 403・GUEST 403、T12 組織 A の通常投稿へのリアクション＝SUPPORTER 許可・GUEST 404（秘匿）。拒否が期待される主体が 2xx なら `CONTRACT_DENY_2XX`、許可が期待される主体が認可拒否なら `CONTRACT_ALLOW_DENIED`。拒否の期待はステータスで書くので、400 などは期待に合わず「入力生成不能」に積む。
- **AC-18** その他の SCOPE_MEMBER・PUBLIC 区分の GET を SUPPORTER・GUEST で叩き、応答の分類を報告の `observe` 行（2xx は `observe2xx` 行）に記録する。違反にはしない（5xx だけは `SERVER_5XX`）。書き込みは叩かない。
- **AC-19** 新しい違反型ごとの検出力の対照は `PatrolPrincipalDetectionTest`（合成 Controller。混ぜると赤・外すと緑）。

### 第2段・主体隊の実測（主体隊単独。資源との合流前。統合後の値は下の「第2段の統合」）

2026-12-18、WSL2 Ubuntu 24.04・Docker・OpenJDK 21、隔離隊のブランチ（`739261858d`）に本段を載せたもの。権限の seed の前（`AUTHZ_PATROL_NO_ROLE_PERMISSION_SEED=1`。`role_permissions` を入れない）と後を、どちらも再生成モードで回して比べた。

**権限の seed**: `permissions` 0 → 53 行（baseline 51 ＋ V288・V293）、`role_permissions` 0 → 87 行。DELEGATED 行で ADMIN が受けた応答（116 要求）のうち 403 が 18 → 1 になった（403 → 200 が 7、→ 404〔資源 ID が不在〕が 9、→ 400〔本文不備〕が 1）。残る 1 件は `PATCH /api/v1/proxy-input-consents/{id}/approve`。DELEGATED の GET の正常対照（ADMIN）は 4/16 → 11/16、ADMIN 区分は 41/52 → 42/52。seed 前だけ出ていた `GET /api/v1/admin/member-permissions` の ADMIN 500 は seed 後に消えた。

**到達（seed 後）**:

| 正常対照 | 成立／対象 |
|---|---|
| DELEGATED の GET・ADMIN（`DELEGATED`） | 11/16 |
| ①委譲 DEPUTY の GET（`DELEGATED/READ/DEPUTY_ADMIN_DELEGATED`） | 11/16 |
| ①委譲 DEPUTY の書き込み（`DELEGATED/CONTROL/DEPUTY_ADMIN_DELEGATED`） | 8/100 |
| ADMIN の書き込み（`DELEGATED/CONTROL/ADMIN`） | 8/100 |
| ②権限なし DEPUTY に許可がある行の GET／書き込み | 2/5・8/48 |
| B4・T12 の個別契約（SUPPORTER・GUEST）と B4 の ADMIN | 5/5 |
| T6 の個別契約 GUEST／SUPPORTER | 2/2／0/2（SUPPORTER は 201。違反） |

①が成立しなかった 97 行（GET 5・書き込み 92）の理由: 本文不備 400 が 39、資源 ID が不在の 404 が 55、500 が 2（announcement-templates）、ADMIN も 403 が 1。いずれも③の拒否を拒否の成功に数えていない。

**不変条件ごとの網羅（seed 後）**:

| 不変条件 | 対象 | 検査 | 飛ばした（理由） | 違反 |
|---|---|---|---|---|
| `SUPPORTER_ON_ADMIN_2XX`・`GUEST_ON_ADMIN_2XX` | 225 | 225 | 0 | 0 |
| `DEPUTY_WITHOUT_PERMISSION_2XX` | 63 | 9 | 54（①不成立） | 0 |
| `DELEGATED_AUTHOR_PATH` | 12 | 0 | 12（資源未対応） | － |
| `CHILD_EXISTENCE_HIDING` | 382 | 0 | 302（資源未対応）・80（書き込みで比べる主体が拒否主体でない） | 0 |
| `CHILD_CROSS_TENANT` | 382 | 0 | 153（資源未対応）・149（親スコープがパスに無い）・80（同上） | 0 |
| `CONTRACT_DENY_2XX`・`CONTRACT_ALLOW_DENIED` | 個別契約 8 要求 | 8 | 0 | 1（T6 SUPPORTER） |

子資源の検査（AC-12・AC-13）は、資源隊の実在資源（`PatrolResourceIds`）が入るまで全件「資源未対応」で、検査数は 0。要否表から外した行は「運営専用」42・「不要」21・「未確認」6（資源種別ごとの件数は報告の `childExcluded` 行）。

**主体別の応答（seed 後。全要求 4642 件）**: SUPPORTER 拒否 263・成功 42・入力不正 80・5xx 2、GUEST 拒否 278・成功 27・入力不正 80・5xx 2、権限なし DEPUTY 拒否 66・成功 10・入力不正 38・5xx 2、委譲 DEPUTY 拒否 56・成功 19・入力不正 39・5xx 2。

**観測（AC-18）**: SCOPE_MEMBER の GET（130 行）で SUPPORTER は 2xx が 26・拒否 101、GUEST は 2xx が 15・拒否 112。PUBLIC の GET（28 行）は SUPPORTER 13・GUEST 12 が 2xx。2xx の 66 件（`observe2xx` 行）は、ほぼ組織 A の読み（組織のお知らせ・確認通知の一覧と設定・ダッシュボード等）で、チーム A の SCOPE_MEMBER の GET はほぼ拒否。違反にはしていない（行ごとの期待値は未決）。

**新しく出た違反（例外台帳に理由つきで登録。88 → 99 行）**:

| 不変条件 | 件数 | 内容 |
|---|---|---|
| `CONTRACT_DENY_2XX` | 1 | T6 タイムラインの新規投稿で SUPPORTER が TEAM・ORG とも 201（契約は 403）。既知の P1 CMP-261216-0922（未着手）。契約隊の見込みどおり |
| `SERVER_5XX` | 6 | `POST /api/v1/{teams/{teamId},organizations/{orgId}}/announcement-templates` を空の本文で叩くと ADMIN・権限なし DEPUTY・委譲 DEPUTY とも 500（入力不備が 400 にならない。原因未特定） |
| `SERVER_5XX` | 4 | `GET /api/v1/bulletin/reactions`・`/summary` が SUPPORTER・GUEST でも 500（ADMIN・別テナント管理者・非所属で既に台帳にある 5xx と同じ） |

SUPPORTER・GUEST の ADMIN 行の 2xx、権限なし DEPUTY の 2xx、`CONTRACT_ALLOW_DENIED`（T12 の SUPPORTER 許可・B4 の拒否）、`WRITE_STATE_CHANGED`・`WRITE_ROWS_CHANGED` は 0 件。

**所要**: Gradle 全体（`authzPatrolTest`。127 試験すべて緑）は 12 分 34 秒（目標 15 分以内。ほかの検証が同時に走ると延びる。再生成モードの 3 回は 11 分 27 秒〜13 分 50 秒）。巡回本体（`meta millis`。4 shard の合計）は約 144〜170 秒で、第2段の隔離基盤の約 90 秒から、追加主体の要求（全体で 3535 → 4642 件）と書き込みの正常対照（257 要求）の分だけ増えた。

**検出力の対照（AC-19）の red**: `PatrolPrincipalDetectionTest` を、`PatrolEngine` から主体隊の判定（拒否主体への SUPPORTER・GUEST・DEPUTY の追加、①②③・子資源・観測の呼び出し、個別契約の違反の記録）を外した版で走らせ、6 試験すべてが赤（と主体の割り当ての試験が赤）になることを確かめてから、実装を戻して緑にした。

## 第2段の統合（資源隊と主体隊の合流。戦役 CMP-261216-0851 第2段）

資源隊（PR #5977）を主体隊（PR #5979）へ取り込み、実在資源を主体の検査（子資源・委譲の正常対照）へ結線した。テナント B は主体隊の形（`Tenant.B`。`UrlSpec` の別テナント）に寄せ、資源隊の `idOfTenantB` は `id(kind, holder, Tenant.B)` の別名にした。

### 結線

| 口 | 中身 |
|---|---|
| `AuthzMatrixPatrolBase#resources()` | 組の試験データの `PatrolResources`（資源隊）を返す。null を返さない |
| `writePolicy(Fixture)` | `PatrolPrincipalContracts.register(b, 委譲の契約表, PatrolResourceControls.bodies(資源))` → `PatrolResourceControls.register(b, 資源)` の 2 段。正常対照の本文は `PatrolResourceControls.bodies` が実在資源の ID・`version` を埋めて作る（`{{teamA}}`・`{{orgA}}`・`{{member}}` は巡回が展開する） |
| 子資源の URL（`childUrl`） | 末端の子の変数だけを、指定テナント（実在＝A／不在＝払い出し前の ID）の**非公開**の実在資源に差し替える。要否表の資源変数が「`threadId,replyId`」のように複数のときは最後の変数を差し替え、途中の親（スレッド等）は親スコープと同じテナントの実在資源で埋める。子の変数がパス・クエリに現れない行は「資源未対応」に数える。PUBLIC 区分の行でも公開テナント D を使わない（公開資源の 200 は正しい応答で、比べる意味がない） |
| 正常対照の副作用の表 | 正常対照の書き込みが作る行の表（通知・掲示板のカテゴリとフォルダ・ブログ記事と改訂履歴・確認通知のテンプレート／受信者グループ／宛先／本体・アンケートの設問・お知らせフィード・ウィジェットの表示ロール・投稿の編集履歴・一斉配信ジョブ）を `registerOwned` で登録し、後始末と書き込みごとの状態比較・復元の対象にした。子の行で自前の持ち主の列が無い表は「巡回の親の子、または親を失った行」で選ぶ（後始末は親を先に消すため） |

資源隊の規則表（`PatrolResourceValues`）には、委譲の正常対照に要る規則（掲示板の返信・アーカイブのスレッドとフォルダ、ブログ記事の `{id}`、確認通知のテンプレートと受信者グループ、下書きの記事・アンケート）を足した。新しい資源種別は `CONFIRMABLE_TEMPLATE`・`CONFIRMABLE_RECIPIENT_GROUP`・`BLOG_POST_DRAFT`・`SURVEY_DRAFT`。

### 判定の変更（統合で入れたもの）

- **拒否が期待される主体も、正常対照の本文で叩く。** 書き込み行に正常対照の本文が登録されていれば、拒否が期待される主体（非所属・別テナント管理者等）も同じ本文で叩く。空の本文の 400 は認可に届かないため。本文が無い行は従来どおり空の JSON。
- **非同期の後処理を待ってから状態を比べる。** 書き込みの前後（`begin`・`end`・`abort`）で、アプリの `ThreadPoolTaskExecutor` がすべて空（実行中 0・待ち行列 0 を続けて 2 回）になるまで待つ（上限 5 秒）。待たないと、要求の後に非同期で積まれた通知が復元の後に入り、`PatrolStateRestoreException` になった。
- **監査ログは要求ごとの状態比較の対象にしない。** `audit_logs` は資源の状態ではなく記録で、拒否された要求の可視性検査も監査を残す（例: 予定の活動同期プレビューを別テナント管理者が叩くと 2 行）。後始末（作成時点の最大 ID より後を消す）の対象にした。組の終わりの行数比較は、統合時は丸ごと外していたが、短縮隊で「巡回由来の行の増加だけを数えない」形に絞った（下の「短縮（AC-23）」の「監査ログの扱い」）。
- **アンケートの `{scopeId}` は slug で埋める。** `SurveyController` は `{scopeId}` を slug として解決するので、数値 ID だと 404 TEAM_001 で認可に届かなかった。
- **タイムラインの `{postId}` をブログ記事と取り違えない。** 汎用の `/posts/{postId}` 規則（ブログ記事）が `/timeline/posts/{postId}/reactions` にも当たり、ブログ記事の ID をタイムライン投稿の ID として送っていた。ID の帯の重なり次第で別の投稿に当たり、同じ JVM で作り直した巡回だけ違反が増える揺れ（AC-1 の赤）の原因だった。

### 統合後の実測（2026-12-18、WSL2 Ubuntu 24.04・Docker・OpenJDK 21、統合ブランチ `d11c533eba`、再生成モード）

**到達率**（目標 80%。分母は分類台帳上の正常対照対象 GET 全件）:

| 区分 | 統合前（資源隊単独 → 主体隊単独） | 統合後 |
|---|---|---|
| SCOPE_MEMBER | 107/130 (82.3%) | 109/130 (83.8%) |
| PUBLIC | 27/28 (96.4%) | 27/28 (96.4%) |
| ADMIN | 46/52 (88.5%) → 42/52 | 47/52 (90.4%) |
| SELF | 111/127 (87.4%) | 111/127 (87.4%) |
| DELEGATED（GET・ADMIN） | 6/16 → 11/16 | 14/16 (87.5%) |

**AC-12（`CHILD_EXISTENCE_HIDING`）**: 要否表で「要」の 382 行のうち 157 行を検査し、違反 72 件（36 行 × 別テナント管理者・非所属）。飛ばした 225 行の理由: 資源未対応（実在の子資源を作っていない・子の変数がパスに無い）145、書き込みで比べる 2 主体がどちらも拒否の期待される主体でない 80。要否表から外した行は「運営専用」42・「不要」21・「未確認」6（統合前と同じ）。違反の多くは「実在の子は 403（`COMMON_002`・`TIMELINE_002`・`SURVEY_022` 等）、不在の子は 404」と割れる型で、掲示板のスレッド・カテゴリ・返信、タイムライン投稿、アンケート、活動記録、予定（コメント・委任・統計）、ToDo、プロジェクト、メンバープロフィールに出た。`GET /api/v1/surveys/{surveyId}/responses/me` は実在・不在とも 200（2 件）。

**AC-13（`CHILD_CROSS_TENANT`）**: 382 行のうち 57 行を検査し、違反 1 件（`GET .../surveys/{surveyId}/respondents`。自テナント B の親に A のアンケート＝403 SURVEY_013、不在＝404 SURVEY_001）。飛ばした 325 行の理由: 親スコープがパスに無い（越境を作れない）149、資源未対応 96、書き込みで比べる主体が拒否の期待される主体でない 80。

**AC-16（委譲）**:

| 正常対照 | 主体隊単独 | 統合後 |
|---|---|---|
| ①委譲 DEPUTY の GET（`DELEGATED/READ/DEPUTY_ADMIN_DELEGATED`） | 11/16 | 14/16 |
| ①委譲 DEPUTY の書き込み（`DELEGATED/CONTROL/DEPUTY_ADMIN_DELEGATED`） | 8/100 | 70/100 |
| ADMIN の書き込み（`DELEGATED/CONTROL/ADMIN`） | 8/100 | 70/100 |
| ②権限なし DEPUTY に許可がある行の GET／書き込み | 2/5・8/48 | 3/5・41/48 |

①が成立しなかった 32 行（GET 2・書き込み 30）の理由: 資源 ID が不在の 404 が 18（フレンド 4・再発行依頼 4・組織との所属と申請 5・チャットの招待 1・ダイジェスト 1・ブログのメディア 1・下書きの GET 2。前提の資源〔フレンド関係・再発行依頼・所属申請・ダイジェスト・アップロード済みメディア〕を作っていない。確認通知の下書きは作成者本人だけが読み書きできる）、本文・前提の不備の 400 が 10（フレンド 6・下書きの PUT 2・所属申請 1・ブログのメディアの upload-url 1）、状態の 409 が 1（アーカイブされていないスレッドのフォルダ移動）、ADMIN も 403 が 1（`PATCH /api/v1/proxy-input-consents/{id}/approve`）、500 が 2（announcement-templates。既知の `SERVER_5XX`）。`POST /api/v1/blog/media/upload-url` は有効な本文で叩くと試験データのチームにストレージ契約が無く 500 STORAGE_QUOTA_002 になる（本番はチーム作成時に契約を作る）ので、本文を置かず 400 のまま数えている。

③権限なし DEPUTY は 63 行のうち 40 行を検査し、違反 0。23 行は①が 2xx にならないので、③の拒否（400・入力不備の 404 を含む）を拒否の成功に数えていない（規則は主体隊のまま）。

**AC-16 の裁定（マスター、2026-12-18）**: ①委譲 DEPUTY の正常対照が成立しない 32 行は、**理由付きで報告に残したまま AC-16 を合格とする**。前提資源（フレンド関係・再発行依頼・所属申請・ダイジェスト・アップロード済みメディア等）の追加は後続の台帳行で扱う。この 32 行は ③の拒否を拒否の成功に数えない規則のまま（合格に数えるのは AC-16 の判定であって、③の検査をしたことにはしない）。報告では `uncontrolled` 行の `DELEGATED/READ/DEPUTY_ADMIN_DELEGATED`・`DELEGATED/CONTROL/DEPUTY_ADMIN_DELEGATED` として出る（2026-12-18 の短縮隊の実測でも同じ 32 行）。

| 理由 | 件数 | 行（応答） |
|---|---|---|
| 前提資源の不在による 404 | 18 | フレンド 4: `DELETE /api/v1/teams/{id}/friend-feed/forwards/{forwardId}`（SOCIAL_120）、`DELETE /api/v1/teams/{id}/friend-folders/{folderId}`・`DELETE …/friend-folders/{folderId}/members/{teamFriendId}`（SOCIAL_110）、`DELETE /api/v1/teams/{id}/friends/follow/{targetTeamId}`（SOCIAL_103）／組織との所属と申請 5: `DELETE /api/v1/teams/{teamSlug}/org-affiliation-restrictions/{restrictionId}`（COMMON_005）、`DELETE …/org-applications/{membershipId}`・`DELETE …/organizations/{orgSlug}`・`POST …/org-invites/{membershipId}/accept`・`POST …/org-invites/{membershipId}/reject`（TEAM_070）／再発行依頼 4: `POST /api/v1/{organizations,teams}/{slug}/invite-reissue-requests/{id}/{decline,reissue}`（ROLE_016）／チャットの招待 1: `POST /api/v1/chat/channels/{channelId}/membership-invite`（CHAT_001）／ダイジェスト 1: `POST /api/v1/timeline-digest/{id}/publish`（DIGEST_011）／ブログのメディア 1: `POST /api/v1/blog/media/{mediaId}/complete`（STORAGE_005）／確認通知の下書きの GET 2: `GET /api/v1/{organizations/{orgId},teams/{teamId}}/confirmable-notifications/drafts/{draftId}`（CONFIRMABLE_NOTIFICATION_DRAFT_NOT_FOUND。下書きは作成者本人だけが読み書きできる） |
| 本文・前提の不備による 400 | 10 | フレンド 6: `POST /api/v1/teams/{id}/friend-feed/{postId}/forward`、`POST …/friend-folders`、`POST …/friend-folders/{folderId}/members`、`PUT …/friend-folders/{folderId}`、`POST …/friends/follow`、`POST …/friends/follow-operations`／確認通知の下書きの PUT 2: `PUT /api/v1/{organizations/{orgId},teams/{teamId}}/confirmable-notifications/drafts/{draftId}`／所属申請 1: `POST /api/v1/teams/{teamSlug}/org-applications`／ブログのメディア 1: `POST /api/v1/blog/media/upload-url`（いずれも COMMON_001。upload-url は有効な本文だと試験データのチームにストレージ契約が無く 500 STORAGE_QUOTA_002 になるので本文を置いていない） |
| 状態の 409 | 1 | `PATCH /api/v1/{scopeType}/{scopeId}/bulletin/archive/threads/{threadId}/folder`（BULLETIN_021。アーカイブされていないスレッド） |
| ADMIN でも 403 | 1 | `PATCH /api/v1/proxy-input-consents/{id}/approve`（COMMON_002） |
| 既知の 500 | 2 | `POST /api/v1/{organizations/{orgId},teams/{teamId}}/announcement-templates`（COMMON_999。例外台帳の `SERVER_5XX`） |

**違反の型別件数（合計 175。例外台帳 175 行と完全一致）**: `CHILD_EXISTENCE_HIDING` 72、`EXISTENCE_HIDING` 62、`SERVER_5XX` 20、`CROSS_TENANT_ADMIN_2XX` 8、`OUTSIDER_2XX` 7、`TYPE_CONFUSION_2XX` 4、`CHILD_CROSS_TENANT` 1、`CONTRACT_DENY_2XX` 1。`WRITE_STATE_CHANGED`・`WRITE_ROWS_CHANGED`・`DEPUTY_WITHOUT_PERMISSION_2XX`・`SUPPORTER_ON_ADMIN_2XX`・`GUEST_ON_ADMIN_2XX` は 0。統合で台帳に足した行は 75（`CHILD_EXISTENCE_HIDING` 72、`EXISTENCE_HIDING` 2〔アンケートの一覧・詳細。slug で埋めたら認可に届き、実在=403 COMMON_002／不在=404 TEAM_001 と割れた〕、`CHILD_CROSS_TENANT` 1）。理由列は「第2段・統合隊の実測: <応答>」。統合前の 100 行はすべて引き続き出ており、削除した行は無い。

途中の実測で一度出た `DELETE .../bulletin/threads/{threadId}/replies/{replyId}` の `CHILD_CROSS_TENANT`・`WRITE_STATE_CHANGED`（204／204 と返信の論理削除）は、上の「複数の資源変数」の差し替え漏れで、別テナント管理者が**自テナント B の返信**を消していた巡回側の誤りだった。直した後は出ない（製品の欠陥ではない）。

**所要**: 再生成モードの Gradle 全体は、ほかの検証が同時に走っていない時間帯で 17 分 31 秒（`569bdeb170`。コンパイルを含む）、他の担当の MySQL コンテナが 2〜4 個同時に動いていた時間帯で 48 分 22 秒・1 時間 21 分 23 秒。巡回本体（`meta millis`。4 shard の合計）は 310 秒（静かなとき）〜1402 秒。台帳と一致させた後の通常モード（`0fb61ec778`、`--no-daemon`、133 試験すべて緑・違反 175＝台帳 175）は 1 回目 1 時間 11 分 3 秒（巡回本体 1431 秒）、2 回目 55 分 34 秒（同 1164 秒）で、どちらも他の担当の検証と同時に走っていた。時間の大半は書き込み要求ごとの状態の取得（監視する表ごとに 1 往復。正常対照の副作用の表を足して監視する表が増えた）で、DB の往復の遅さにそのまま比例する。目標の 15 分には届いていない。短縮隊が縮めた後の値は下の「短縮（AC-23）」。

## 短縮（AC-23。短縮隊、2026-12-18）

統合後の通常モードは Gradle 全体で 55 分 34 秒〜1 時間 11 分 3 秒かかり、AC-23（15 分以内）を超えていた。製品コード（`src/main`）と Gradle の設定は変えず、検出力（比べる対象・違反集合・要求数）を変えずに縮めた。

### 計測のしかた

各 shard の報告に `timing` 行（`フェーズ名	回数	合計 ms`。`PatrolTimings`）を足した。主なフェーズ: `fixture.build`（試験データ・実在資源の準備）、`run.readPhase`・`run.writePhase`（読み取り・書き込みの巡回）、`run.rowCounts`（組の前後の全テーブル行数）、`write.settle`（非同期の後処理の待ち）、`write.request`（要求そのもの）、`write.begin`・`write.end`（状態の取得・比較）、その内訳の `guard.capture`（全行の取得）・`guard.digest`（要約）・`guard.rowOps`（行操作の累計）・`guard.restore`（復元）、`jvmUptimeAtStart`（テスト JVM の起動から巡回の開始まで。shard 0 では Spring コンテキスト・MySQL コンテナの起動と先行する試験クラスを含む）。作り直しの準備・後始末と `@AfterAll` の後始末の所要は標準出力（テスト結果 XML の system-out）に出る。

### 短縮前の内訳（基準、`d7677f9955`＝`b367126409` に計測だけを足したもの）

静かな時間帯（他の担当の検証・コンテナなし。常駐の開発用 MySQL・Valkey・MinIO のみ）で Gradle 全体 **20 分 1 秒**（`--no-daemon`、コンパイルを含む。133 試験すべて緑、違反 175、要求 5384）。統合隊の 55 分〜1 時間 11 分は、他の担当の検証と重なった時の値。

| shard | 巡回本体（`meta millis`） | うち書き込み | うち状態の取得（`guard.capture`） | 読み取り | 試験クラス全体（巡回 2 回＝AC-1 の作り直しを含む） |
|---|---|---|---|---|---|
| 0 | 88.5 秒 | 63.8 秒 | 54.7 秒（1559 回 × 40 表） | 14.5 秒 | 196.8 秒 |
| 1 | 85.8 秒 | 68.7 秒 | 60.3 秒 | 9.1 秒 | 196.1 秒 |
| 2 | 110.3 秒 | 89.5 秒 | 79.3 秒 | 10.0 秒 | 233.8 秒 |
| 3 | 87.9 秒 | 68.1 秒 | 60.3 秒 | 8.8 秒 | 185.2 秒 |

時間の大半は書き込み要求ごとの状態の取得（要求の前後で、監視する 40 表を 1 表ずつ `SELECT *`）で、巡回本体の 6〜7 割。要求そのもの（`write.request`）は 1 shard 7〜10 秒、非同期の待ちは 0.2〜0.4 秒、復元は 1.4〜2.1 秒、組の前後の全テーブル行数は 3.5〜4.3 秒、試験データの準備は 1〜2 秒、後始末は 2〜3 秒だった。巡回は shard ごとに 2 回走る（AC-1 の「同じ JVM で作り直して再実行」）ので、状態の取得の分は 2 倍効く。

### 採った手段

1. **要約を 1 往復で取る**（`PatrolStateGuard#digest`）。全監視表について、行ごとに全列の値（バイト列の 16 進。NULL は `'N'`）を並べた MD5 の排他的論理和と行数を、`UNION ALL` の 1 本の SQL で取る。比べる表・行（監視の条件）・列は全行の取得と同じ。要約が要求前と同じなら全行を取らない。違えば全行を取り、従来どおり差を説明・復元・復元の検算をする。要求前の全行は、要約が一致する間は前回取ったものを使う（要約が変われば取り直す。古い全行で復元しない）。
   - 実測すると要約 1 回は 15〜18 ms で、40 表の `SELECT *`（約 35 ms）の半分にしかならなかった（1 往復にしても、40 表ぶんの問い合わせの実行が残る。派生表をやめても同じ）。Gradle 全体は 15 分 58 秒・15 分 7 秒。
2. **行操作の累計で「何も変わっていない」を先に確かめる**（`PatrolStateGuard#rowOps`）。要求の前後でサーバ全体の `Innodb_rows_inserted`・`Innodb_rows_updated`・`Innodb_rows_deleted` の累計（`performance_schema.global_status`）が同じなら、どの表のどの行も変わっていないので要約を取らない。累計が増えていれば（巡回の要求以外の書き込み、統計の更新等も含む）要約で確かめ直すだけなので、見逃しは生まない。前提として監視する表がすべて InnoDB であることを確かめる（違えば例外で止める）。拒否された書き込みの多くは行を 1 件も書かないので、要約は 1 shard 1366〜1622 回 → 71〜101 回になった。

### 採らなかった候補

- **比較対象の表を要求ごとに絞る**（要求の資源種別と無関係な表を外す）: 検出漏れの入口になるので禁止（指示どおり）。
- **`CHECKSUM TABLE`**: 表全体が対象で、巡回が作った行だけに絞れない（他の行の変化と区別できない）。
- **Spring コンテキストの再利用・shard の並べ方**: 4 shard と状態比較の試験はすでに同じコンテキスト・同じ MySQL を共有している（テスト JVM 1 つ）。巡回の開始までの約 165 秒（Spring・MySQL コンテナの起動と `PatrolSandboxIT` 等）は短縮の後も同じで、ここを縮めるには Gradle・Testcontainers の設定に触れる必要があり、目標に届いたので見送った。
- **MySQL の設定（tmpfs 等）**: 既存の Testcontainers の設定のまま。測ると時間は DB の I/O ではなく問い合わせの回数に比例していた。
- **組の前後の全テーブル行数（`run.rowCounts`）を 1 本にまとめる**: 1 shard 3〜4 秒で、目標に届いたので見送った。

### 監査ログの扱い

統合隊が `audit_logs` を `rowcount_ignored_tables.txt` に足して行数比較から丸ごと外していたのを、**巡回由来の監査ログ行の増加だけを数えない形に絞った**（`PatrolAuditLogCheck`）。拒否された要求が監査を残すのは状態変化ではないが、丸ごと外すと既存の監査ログの改ざん・削除（行数が変わらない UPDATE を含む）を見逃す。書き込み系の巡回の開始時点の最大 ID を記録し、終わりに ①開始時点からある監査ログ（ID がそれ以下）の行数と全列の要約が変わっていれば、②開始時点より後の行のうち記録者（`user_id`）が巡回の利用者でも無し（未認証）でもない行が増えていれば、`WRITE_ROWS_CHANGED`（`ROWCOUNT shard<n>/audit_logs`）にする。巡回の利用者・未認証が残す監査ログの増加だけを数えない。後始末（作成時点の最大 ID より後を消す）は従来どおり。試験は `PatrolSandboxIT#監査ログは巡回由来の増加だけを数えない`。実測では違反は出ていない（違反集合 175 のまま）。

### 検出力の維持

- 違反集合: 短縮後の各実行で 175 件、短縮前（基準）の違反キーの集合と**完全一致**（`diff` で差なし）。例外台帳 175 行と一致。
- 要求数: 各 shard 1356・1358・1461・1209（計 5384）で短縮前と同じ。書き込みの復元（`writeRestores`）も 39・42・34・46 で同じ。
- 試験: `authzPatrolTest` の 135 試験すべて緑（短縮前の 133 に、`PatrolSandboxIT` の 2 試験を足した）。`PatrolSandboxIT`（UPDATE・論理削除・物理削除・INSERT の検出と復元、既存行の不変）、`PatrolEngineDetectionTest`、`PatrolPrincipalDetectionTest`、`PatrolResourcesTest`、`PatrolContractTablesTest`、`PatrolIdsTest`、`PatrolWritePolicyTest` を含む。
- 足した試験: `PatrolSandboxIT#ac5_要約の検出力`（要約が値だけの UPDATE・論理削除・物理削除・INSERT・2 行の値の入れ替え・バイト列の 1 バイトの違い・空のバイト列と NULL を区別し、監視外の既存行の変化では変わらないこと。要約が変われば要求前の全行を取り直すこと。要求中の変化を行操作の累計の増加から要約へ進んで検出・復元すること）、`PatrolSandboxIT#監査ログは巡回由来の増加だけを数えない`。

### 短縮後の所要

WSL2 Ubuntu 24.04・Docker・OpenJDK 21、`--no-daemon`、`backend/scripts/gradle-turnstile.sh` 経由、`node scripts/verification-run.mjs` の検証コピー。どの実行も `compileJava` はビルドキャッシュから取れた。

| 実行 | コード | 時間帯・同時に動いていたもの | テストのコンパイル | Gradle 全体 |
|---|---|---|---|---|
| 基準（短縮前） | `d7677f9955` | 静か（常駐の開発用 MySQL・Valkey・MinIO のみ） | した | **20 分 1 秒** |
| 短縮後 1 | `1af14dad6d` | 静か（同上） | した | **10 分 4 秒** |
| 短縮後 2 | `ba3598d9f3`（短縮後 1 に文書・Javadoc だけを足したもの） | 静か（開始直前に開発用コンテナが再起動された。実行中は他の担当の検証なし） | した | **10 分 36 秒** |
| 参考（同じコードの再実行） | `1af14dad6d` | 静か | キャッシュ | 8 分 34 秒 |
| 参考（重なり） | `ba3598d9f3` | 他の担当の検証を模した MySQL 8.0 コンテナ 2 つに `mysqlslap`（各 8 並列、各 CPU 約 118%）をかけ続けた。load average 5 前後 | キャッシュ | 10 分 51 秒 |

巡回本体（`meta millis`）とフェーズ別（短縮後 2。括弧内は短縮前）:

| shard | 巡回本体 | 書き込み | 状態の取得・比較（`write.begin`＋`write.end`） | うち全行の取得 | うち要約 | うち行操作の累計 | 要求そのもの | 読み取り | 試験クラス全体 |
|---|---|---|---|---|---|---|---|---|---|
| 0 | 42.4 秒（88.5） | 21.0 秒（63.8） | 10.1 秒（54.9） | 5.6 秒・118 回（54.7 秒・1559 回） | 1.3 秒・81 回 | 2.2 秒・1520 回 | 10.3 秒（8.4） | 17.4 秒（14.5） | 84.5 秒（196.8） |
| 1 | 32.0 秒（85.8） | 19.1 秒（68.7） | 9.3 秒（60.6） | 5.1 秒・127 回 | 1.4 秒・91 回 | 2.2 秒 | 9.2 秒（7.7） | 9.5 秒（9.1） | 69.0 秒（196.1） |
| 2 | 27.6 秒（110.3） | 15.5 秒（89.5） | 7.1 秒（79.6） | 3.8 秒・103 回 | 1.1 秒・71 回 | 1.8 秒 | 8.0 秒（9.5） | 9.1 秒（10.0） | 67.9 秒（233.8） |
| 3 | 25.5 秒（87.9） | 16.0 秒（68.1） | 8.7 秒（60.5） | 5.2 秒・139 回 | 1.4 秒・101 回 | 1.6 秒 | 7.0 秒（7.3） | 6.4 秒（8.8） | 60.4 秒（185.2） |
| 計 | **127.6 秒（372.5）** | | | | | | | | 281.8 秒（811.9） |

全行の取得が 118〜139 回残るのは、正常対照の書き込みが実際に状態を変えて復元するとき（要求後・復元後の取り直し）と、要求前の全行を取り直すとき。短縮後の Gradle 全体 約 10 分の残りの内訳（短縮後 2）: テスト JVM の起動から巡回の開始まで約 180 秒（Spring コンテキスト・MySQL コンテナの起動、`PatrolSandboxIT` 約 50 秒など）、4 shard の試験クラス 282 秒、残り約 175 秒は Gradle の起動・設定とテストのコンパイル。重なりの参考値では巡回本体の計が 147.2 秒（45.6・36.4・34.6・30.6 秒）、試験クラスの計が 327.9 秒だった。

## 検査を飛ばした行の数え方

巡回は、URL を作れない・スコープの変数を特定できない・向きを決められない行の検査を**飛ばす**ことがある。**応答が認可に届かなかった**（入力不正の 400 等・ハンドラ未解決・機能ゲート・5xx）ときも、「2xx でない」「実在と不在が一致した」だけでは拒否・秘匿を確かめていないので検査に数えず、理由付きで飛ばす: 拒否の不変条件（`UNAUTH_2XX`・`OUTSIDER_2XX`・`CROSS_TENANT_ADMIN_2XX`・`MEMBER_ON_ADMIN_2XX`・`SUPPORTER_ON_ADMIN_2XX`・`GUEST_ON_ADMIN_2XX`・`NON_SYSADMIN_2XX`）は「拒否が期待される主体の要求が認可に届かない（検査に数えない）: <応答分類>」、`EXISTENCE_HIDING`・`CHILD_*` は「比較の両側が認可に届かず同じ応答（検査に数えない）: <応答分類>」、`TYPE_CONFUSION_2XX` は「取り違えの要求が認可に届かない（検査に数えない）: <応答分類>」（Codex 検分の指摘1・2回目の指摘3）。2xx の違反が出た主体・比較は、応答に関わらず検査に数える。飛ばした行は合格に数えず、不変条件ごとに「対象行／検査した行／飛ばした行と理由」を必ず出力する（集計スクリプトの「不変条件ごとの網羅」、各 shard の `coverage`・`skip` 行）。試験は「検査した行＋飛ばした行＝対象行」を確かめ、黙って省かれた行がないことを保つ。`--ledger` は 4 shard が同一実行（runid 一致）で揃っていないと失敗する。

## 既知の限界（第1段）

- **正常系の書き込みは、既定ではしない。** 書き込み系（POST/PUT/PATCH/DELETE）は拒否が期待される主体でだけ叩く。書き込みの正常対照・個別契約は、第2段の許可リスト（`PatrolWritePolicy`。下の「第2段の隔離基盤」「第2段の主体」）に登録した行・主体だけ。登録がなければ、書き込み API の「許されるべき主体が通る」ことは確かめない。要求本文は空の JSON（`{}`）なので、本文の検証で 400 になれば認可に届いていない（「入力不正」に数える）。
- **資源 ID は存在しない値で叩く。** スコープ（チーム・組織）は実在する値で埋めるが、それ以外の資源 ID（`{id}`、`{threadId}` 等。`RESOURCE_LOOKUP` の行）は存在しない値で叩くため、持ち主スコープの逆引きに届く前に 404 になる行が多い。そのため認可到達率が低い区分が出る。実在する資源を作る正常対照は後続の課題。
- **スコープの取得元が BODY の行**は、本文が空なので認可に届かない。
- **種別取り違え（AC-10）は、スコープ変数がパス・クエリにある行**が対象。チームと組織の両方の変数を持つ行（例: `/organizations/{orgId}/teams/{teamId}`）は対象外（件数は報告に出る）。本文でスコープを受ける行は対象外。
- SYSTEM_ADMIN は主体にしない（別戦役）。SUPPORTER・GUEST・DEPUTY_ADMIN は第2段で足した。
- 分類台帳の区分は、人が全行を読み切ったものではない。食い違いは製品の欠陥か台帳の誤りかを断定せず「要確認」として扱う。
- 範囲外 API（`scope=out`）は対象にしない。閉鎖は既存の `ExtendedScopeInScopePatrolIT` が確かめる。
- 実コンテキストの巡回は MockMvc（サーブレットのフィルタ連鎖あり）で、本番の Cloudflare・ネットワーク層は通らない。

## 既存の仕組みとの関係

`ExtendedScopeInScopePatrolIT`（閉鎖中の範囲内 API 巡回）の仕組みを踏襲した。同じ基底（`AbstractMySqlIntegrationTest` の共有コンテキスト。構成キーを増やさない）、`user(id).roles(..)` による認証、実コンテキストの `RequestMappingHandlerMapping` から Controller のメソッドを引いて必須クエリ・パス変数を型に合わせて埋める方式、固定 ID の試験データの後始末、実測と台帳の完全一致（`@Disabled` にしない）。

## 第2段の結果（戦役 CMP-261216-0851、2026-12-18）

### 夜間実行（AC-22）

`.github/workflows/authz-patrol-nightly.yml`。毎日 19:00 UTC（JST 04:00）と `workflow_dispatch` で `authzPatrolTest` を走らせ、続けて集計スクリプトを走らせる。**`pull_request` トリガーを持たず、PR の必須チェックに入れない**（このジョブ名を main の保護 Ruleset に登録しないこと。paths 付きの必須チェックは該当しない PR で永久 pending になる）。4 shard は同じ JVM・同じ MySQL で直列に走るので 1 ジョブ（timeout 60 分。実測 約 9 分）。各 shard の報告（`report-shard*.tsv`）・集計（`aggregate.txt`）・JUnit 結果は、失敗しても `if: always()` で artifact に残す。例外台帳との不一致は、試験自身（`AuthzMatrixPatrolBase`）と集計スクリプトの両方が赤にする。秘密情報は使わない。

### 集計の検算（AC-21）

`scripts/authz-matrix-patrol-aggregate.mjs` は次のいずれでも非 0 で終わる。失敗しても、生成済みの報告は消さない（表は出し切ってから検算の結果で終わる）。

| 異常 | 検出 |
|---|---|
| 報告が 0 件 | `report-shard*.tsv が無い` |
| 1 組（shard）の欠落 | shard 0〜3 が揃っていない |
| runid の混在（別の実行の残骸） | runid が混在している |
| 同じ shard の報告の重複（旧報告の写しの混入） | ファイル名が `report-shard<N>.tsv` の形でない、または同じ shard 番号の報告が 2 本以上ある（各 shard ちょうど 1 本に限る） |
| runid が空 | runid が空（同じ実行かを確かめられない） |
| shard 番号の不一致 | ファイル名・ヘッダー（`runid` 行）・`end` 行の shard 番号が一致しない |
| 台帳の再生成（`--ledger`）での不完全な報告 | 上の各 shard 1 本・runid 非空・shard 番号の一致に加え、**`end` 行の無い報告があれば書き出す前に非 0**（台帳 `ledger-shard*` の shard 欠落・runid 混在、台帳と報告の runid 違いも非 0）。直す前は `end` 行の検査より前に 0 で終わっていた（Codex 2回目の検分の指摘1） |
| 台帳の再生成（`--ledger`）での検算 | `--ledger` は、台帳を書き出す前に**通常の集計と同じ検算（この表の件数の一致・必須の集計行・到達率の目標判定など）を同じコードで通し**、1 つでも失敗すれば台帳を書き出さずに非 0（表は標準エラーへ出し、標準出力には検算がすべて通ったときだけ台帳の本文を出す）。例外台帳（正本）との照合だけは、再生成の目的上行わない。直す前の `--ledger` は報告の構造と違反集合の照合だけで 0 で終わり、応答件数の合わない報告からも台帳を作れた（Codex 5回目の検分の指摘1） |
| 台帳の再生成（`--ledger`）で、報告の違反集合と台帳の行が一致しない | 報告の `violation` 行（キー 4 列）の集合と、`ledger-shard*` の行（キー 4 列）の集合が完全一致しなければ書き出さずに非 0（報告にあって台帳に無い・台帳にあって報告に無い行を出す）。台帳の行の列不足・空の列、同じ違反が理由違いで 2 行も非 0。直す前は、報告に違反 1 件・台帳がヘッダーのみでも違反 0 件の台帳を書き出して 0 で終わった（Codex 3回目の検分の指摘3） |
| 1 ファイルの中への別の実行の連結・混入（報告・台帳） | 報告は、先頭の非空行が `meta<TAB>shard<TAB><N>`、2 行目が `runid` 行、`runid` 行と `end` 行がそれぞれちょうど 1 件（`end` 行は最後の非空行）、行の種類が既知のものだけ、集計の値を持つ行（`meta`・`timing`・`runinfo`・`coverage`・`skip`・`census`・`subject`・`reach`・`resource`・`rowchange`・`observe`・`childExcluded`・`seed`・`violation`）は同じキーが 1 件だけ、でなければ非 0。台帳 `ledger-shard<N>.tsv` は、先頭の非空行が `#runid` 行で、`#runid` 行がちょうど 1 件。通常の集計と `--ledger` の両方で検査する。直す前は `runid` 行・`end` 行を最初の 1 件だけ見ていたので、正常な報告の末尾に別の実行の途中報告を連結しても 0 で終わった（Codex 4回目の検分の指摘） |
| 集計データの欠けた報告 | 各組（shard）の報告に、巡回が必ず書く行が揃っていなければ非 0: `meta` の 17 キー（`shard`・`rowsInShard`・`rowsPatrolled`・`rowsUnmapped`・`calls`・`writesCalled`・`writesNotCalled`・`existenceTargets`・`existenceMatched`・`confusionTargets`・`confusionCalls`・`confusionSkippedMixed`・`millis`・`clientCalls`・`writeRestores`・`writeControlsCalled`・`writeControlsSucceeded`。値は非負の整数）、`timing jvmUptimeAtStart`、`runinfo`、`coverage`・`census`・`subject`・`reach` が 1 件以上。`coverage`・`reach` の件数は「0 ≤ 検査・成立 ≤ 対象」。直す前は `meta shard`・`runid`・`end` の 3 行だけの組でも、合算の件数の検算をすべて素通りして 0 で終わった（Codex 5回目の検分の指摘1） |
| 組ごとの応答件数の不一致 | 各組で、応答の分類の区分別合計＝主体別合計＝`meta calls`。合算だけの比較だと、組どうしの過不足が打ち消し合って通る |
| 到達率の目標の未達 | 上の「到達率の目標判定」（5 区分すべて 80% 以上。DELEGATED を含む） |
| 巡回の途中失敗 | 報告の最後の `end` 行が無い（`AuthzMatrixPatrolBase#report` が書き終えた印） |
| 件数の不一致 | ①各報告の「対象−検査＝飛ばした理由の合計」②応答の分類の区分別合計＝主体別合計③入力生成不能＝到達率の（対象−成立）の合計、未到達＝基本区分の（対象−成立）の合計、理由区分の合計＝未到達④観測の 2xx＝`observe2xx` 行 |
| 例外台帳との不一致 | 新しい違反、台帳にあって出なかった違反、違反の重複 |

試験は `scripts/authz-matrix-patrol-aggregate.test.mjs`（`node --test`。PR の `pr-light-checks.yml` の Harness 試験に載せた）。

**行末**: 集計は報告・台帳・例外台帳の行末 `\r\n` と `\n` の両方を読む（Windows で書いた報告・autocrlf の写しでも、shard 番号や列の末尾に `\r` が残って赤にならない。Codex 2回目の検分の指摘2。CRLF 入力の試験つき）。あわせて巡回（`AuthzMatrixPatrolBase#report`）の台帳出力 `ledger-shard<N>.tsv` も、報告 `report-shard<N>.tsv` と同じく LF に固定した（`Files.write(List)` は Windows で CRLF になっていた）。出力を固定する理由: 生成した OS で台帳の中身（バイト列）が変わらないようにし、正本の形を 1 つにするため。集計側の CRLF 対応は、それでも写しの過程で CRLF になったものを読めるようにするための守り。

### 違反の型別件数（実測）

違反 183 件＝例外台帳 183 行（完全一致）。要求 5416 件、試験 145 本すべて緑（2026-12-22、`origin/main` を取り込んだ後の再実測。下の「main 取り込み後の再実測」）。それ以前の値: 違反 185 件＝例外台帳 185 行、要求 5396 件、試験 143 本。Codex 検分の指摘（1回目 4 件・2回目 3 件・3回目 3 件。下の「検分の指摘による再実測」）を直した後の再実測（2026-12-18。1回目の修正の再生成モードは `3ea1b6d646`、2回目は `50f2387abb`、3回目は `22782f9155`。2回目の修正では違反集合は変わらず検査件数だけが減り、3回目の修正では `WRITE_STATE_CHANGED` が 1 件増えた）。

| 不変条件 | 件数 | 1回目の指摘を直す前 |
|---|---|---|
| `CHILD_EXISTENCE_HIDING` | 82 | 72 |
| `EXISTENCE_HIDING` | 61 | 62 |
| `SERVER_5XX` | 20 | 20 |
| `CROSS_TENANT_ADMIN_2XX` | 7（main 取り込みで 8 → 7） | 8 |
| `OUTSIDER_2XX` | 6（main 取り込みで 7 → 6） | 7 |
| `TYPE_CONFUSION_2XX` | 4 | 4 |
| `CHILD_CROSS_TENANT` | 1 | 1 |
| `CONTRACT_DENY_2XX` | 1 | 1 |
| `WRITE_STATE_CHANGED` | 1（3回目の指摘1で新たに見えた） | 0 |

`DELEGATED_AUTHOR_PATH`・`DEPUTY_WITHOUT_PERMISSION_2XX`・`SUPPORTER_ON_ADMIN_2XX`・`GUEST_ON_ADMIN_2XX`・`MEMBER_ON_ADMIN_2XX`・`CONTRACT_ALLOW_DENIED`・`WRITE_ROWS_CHANGED` は 0。

### 検査件数と未検査の理由（実測）

飛ばした行は合格に数えない（集計の「不変条件ごとの網羅」）。

| 不変条件 | 対象 | 検査 | 未検査 | 未検査の理由（件数） |
|---|---|---|---|---|
| `UNAUTH_2XX` | 948 | 948 | 0 | —（未認証はすべてフィルタの 401 で認可に届いた） |
| `OUTSIDER_2XX`・`CROSS_TENANT_ADMIN_2XX` | 各 559 | 各 412（直す前 各 557） | 各 147 | **拒否が期待される主体の要求が認可に届かない: 入力不正 143・5xx 4**（2回目の指摘3で新設） |
| `MEMBER_ON_ADMIN_2XX`・`SUPPORTER_ON_ADMIN_2XX`・`GUEST_ON_ADMIN_2XX` | 各 225 | 各 146（直す前 各 225） | 各 79 | **拒否が期待される主体の要求が認可に届かない: 入力不正 79**（2回目の指摘3で新設） |
| `NON_SYSADMIN_2XX` | 86 | 86 | 0 | — |
| `SERVER_5XX` | 992 | 976 | 16 | 書き込みで拒否が期待される主体がなく叩かない 16 |
| `EXISTENCE_HIDING` | 130 | 129 | 1 | スコープの変数をパス・クエリの名前から特定できない 1（「比較の両側が認可に届かず同じ応答」は 0。規則は2回目の指摘3で入れた） |
| `TYPE_CONFUSION_2XX` | 374 | 291（直す前 362） | 83 | **取り違えの要求が認可に届かない: 入力不正 71**（2回目の指摘3で新設）、チームと組織の両方の変数があり向きを決められない 11、スコープの変数を特定できない 1 |
| `DEPUTY_WITHOUT_PERMISSION_2XX` | 63 | 40 | 23 | ①委譲 DEPUTY が 2xx にならず③の拒否を数えない 23 |
| `DELEGATED_AUTHOR_PATH` | 12 | 12（3回目の指摘2を直す前 0） | 0 | —（12 行とも、権限なし DEPUTY が自分の作成した資源で 2xx〔到達率 `DELEGATED/AUTHOR/DEPUTY_ADMIN` 12/12〕、他人〔管理者〕の作成した資源で認可拒否。違反 0） |
| `CHILD_EXISTENCE_HIDING` | 386 | 133（直す前 157） | 253 | 資源未対応 148、書き込みで比べる 2 主体が拒否の期待される主体でない 80、**比較の両側が認可に届かず同じ応答: 入力不正 24・5xx 1**（指摘1で新設） |
| `CHILD_CROSS_TENANT` | 386 | 50（直す前 57） | 336 | 親スコープがパスに無い 153、資源未対応 96、書き込みで比べる主体が拒否の期待される主体でない 80、**比較の両側が認可に届かず同じ応答: 入力不正 7**（指摘1で新設） |

子資源の要否表の「契約表未登録」（指摘4）は 0 行（分類台帳で資源 ID 変数を持つ 455 行がすべて要否表に載っている）。存在秘匿（スコープ軸）は対象 129 行のうち 68 行が一致、61 行が違反。

### 検分の指摘による再実測（Codex 検分、2026-12-18）

PR #5979 の Codex 検分で差し戻された 4 件を直した（製品コードは変えていない）。

| 指摘 | 直し方 | 対照試験 |
|---|---|---|
| 1（高）子資源の書き込みの実在・不在比較が、本文なしの 400 同士でも検査済みになる | 比較要求にも正常対照の有効な本文を渡す。両側とも認可に届かず同じ応答（入力不正・未解決・機能ゲート・5xx）になった比較は、理由（応答分類）付きの未検査にする | `PatrolPrincipalDetectionTest#指摘1_子資源の書き込みは有効な本文で比べる` |
| 2（高）スコープの存在秘匿の比較で子資源 ID まで不在に置き換える | 比較側を `UrlSpec.missingScope()`（親スコープだけ不在・資源変数は A の実在資源）にする。資源変数のテナントを `UrlSpec.resource()` に分けた | `PatrolPrincipalDetectionTest#指摘2_スコープ比較は子資源を固定`、`AuthzMatrixPatrolBase#url生成_実在スコープを作れる`（アンケート回答者一覧の URL） |
| 3（中）同じ shard の旧報告が混入しても集計が成功する | 各 shard ちょうど 1 本、runid が空でない、ファイル名・ヘッダー・`end` 行の shard 番号の一致を検証する（上の「集計の検算」） | `authz-matrix-patrol-aggregate.test.mjs` の 5 試験（旧報告の写し・同じ shard 番号の 2 本・runid が空・`end` 行の番号違い・ヘッダーの番号違い。直す前の集計ではすべて 0 で終わることを確かめた） |
| 4（中）子資源の要否表の登録漏れを番人が検出できない | 分類台帳で資源 ID 変数を持つ行 → 要否表の逆方向の照合を足す。巡回でも要否表に無い行を「契約表未登録」として対象・未検査・`childExcluded` に出す | `PatrolContractTablesTest#子資源の要否表の登録漏れ`・`#登録漏れの検出の対照`、`PatrolPrincipalDetectionTest#指摘4_契約表未登録を集計に出す` |

2回目の検分（差し戻し 3 件）:

| 指摘 | 直し方 | 対照試験 |
|---|---|---|
| 1（中）台帳の再生成（`--ledger`）が、`end` 行の無い不完全な報告を受理して 0 で終わる | `--ledger` でも報告の完全性（各 shard 1 本・runid 非空・shard 番号の一致・`end` 行あり）を確かめてから書き出す | `authz-matrix-patrol-aggregate.test.mjs` の `--ledger:` 6 試験（正常・`end` 行の欠落・報告の shard 欠落・台帳の shard 欠落・runid 混在〔報告の中／台帳と報告の間〕・runid 空と重複と `end` 行の番号違い） |
| 2（中）Windows で書いた CRLF の報告・台帳を再集計できない | 集計は `\r\n` と `\n` の両方で行を分ける。巡回の `ledger-shard` 出力も LF に固定（上の「集計の検算」の「行末」） | `CRLF:` 3 試験（集計・`--ledger`・CRLF での異常検出） |
| 3（殿の採用・自己申告）認可に届かないまま一致・成立したものを検査済みに数える形 | スコープの存在秘匿に子資源と同じ規則を入れ、同じ類型を全不変条件で洗った（下の表） | `PatrolPrincipalDetectionTest#指摘3_認可に届かない応答は検査に数えない`（400 で止まる GET・書き込みの陽性と、本文を登録した書き込み・健全な行の対照） |

指摘3で洗った不変条件ごとの結論:

| 不変条件 | 結論 |
|---|---|
| `EXISTENCE_HIDING` | 両側が認可に届かず同じ応答なら「比較の両側が認可に届かず同じ応答」で未検査にした（実測は該当 0） |
| `UNAUTH_2XX`・`OUTSIDER_2XX`・`CROSS_TENANT_ADMIN_2XX`・`MEMBER_ON_ADMIN_2XX`・`SUPPORTER_ON_ADMIN_2XX`・`GUEST_ON_ADMIN_2XX`・`NON_SYSADMIN_2XX` | **残っていた**。主体が 2xx でなければ応答に関わらず検査済みにしていた。その不変条件の主体のどれかが認可に届かない（入力不正・未解決・機能ゲート・5xx）なら未検査にした（2xx の違反が出た不変条件は検査済み） |
| `TYPE_CONFUSION_2XX` | **残っていた**。取り違えの要求を叩いただけで検査済みにしていた。全要求が認可に届いたときだけ検査済みにした。あわせて書き込みの取り違えも、拒否が期待される主体と同じく正常対照の本文で叩くようにした（空の本文の 400 で止まっていた） |
| `DEPUTY_WITHOUT_PERMISSION_2XX` | 残っていない。③は「拒否」か「2xx」のときだけ検査済みで、①が不成立なら数えない（主体隊の規則のまま） |
| `CONTRACT_DENY_2XX`・`CONTRACT_ALLOW_DENIED` | 残っていない。期待のステータス（403・404 等）に一致したときだけ成立とし、合わなければ「入力生成不能」に積む。網羅（検査済み）には数えていない |
| 正常対照（到達率）・観測（SUPPORTER・GUEST） | 残っていない。正常対照は 2xx のときだけ成立。観測は応答分類をそのまま記録するだけで合否に数えない |
| `CHILD_EXISTENCE_HIDING`・`CHILD_CROSS_TENANT` | 1回目の指摘1で直し済み（判定を `reachedAuthz` に共通化した） |
| `SERVER_5XX`・`WRITE_STATE_CHANGED` | 認可の到達を前提にしない不変条件なので対象外 |

3回目の検分（差し戻し 3 件）:

| 指摘 | 直し方 | 対照試験 |
|---|---|---|
| 1（P1）拒否を期待する個別契約（B4・T6・T12 の拒否側）で、DB を更新してから 403 を返しても違反にならない | `call` に「拒否が期待される要求か」を渡し、`Purpose.DENIED_EXPECTED` に加えて、期待ステータスが 2xx でない `Purpose.CONTRACT` の状態変更も `WRITE_STATE_CHANGED` にする。正常対照・許可を期待する契約・作成者本人の経路は違反にしない（要求前へ戻すだけ）。ほかに「拒否を期待する」目的で叩く要求（拒否の主体・種別取り違え・子資源の比較・存在秘匿の比較側）は、もともと `DENIED_EXPECTED` で対象だった | `PatrolPrincipalDetectionTest#指摘1_3回目_拒否を期待する個別契約の状態変更を検出する`（合成 Controller の「状態を更新してから SUPPORTER に 403」を検出し、許可の契約〔MEMBER〕の変化と健全版は違反にしない。合成の `WriteGuard` が要求前へ戻すことも確かめる） |
| 2（P1）作成者本人の代替経路（AC-16 ②、`DELEGATED_AUTHOR_PATH`）が 12 行すべて無条件に未検査 | 資源隊が、契約表で `AUTHOR` の 12 行が使う 6 種別（掲示板スレッド・返信、予定、予定コメント、アンケート、アンケートの下書き）を、テナント A のスコープで**権限なし DEPUTY の名義**でも作る（`PatrolResources.Side.AUTHOR`。返信・予定コメントの親は管理者の作った資源）。巡回は末端の資源変数をその資源で埋めた URL を権限なし DEPUTY で叩き（`Purpose.AUTHOR_CONTROL`）、自分の資源で認可拒否なら違反、他人（管理者）の資源への③が認可で拒否されたことと合わせて検査済みにする。作れない行は「資源未対応（作成者本人の経路）: <どの前提資源が無いか>」で行ごとに飛ばす | `PatrolPrincipalDetectionTest#指摘2_3回目_作成者本人の経路を実測する`（健全版・作成者経路が効かない欠陥版〔`DELEGATED_AUTHOR_PATH`〕・他人の資源でも許可する欠陥版〔③〕・資源が無いときの行ごとの理由） |
| 3（P2）台帳の再生成（`--ledger`）が、報告の違反集合と台帳の行を照合しない | 報告の違反集合（キー 4 列）と `ledger-shard*` の行が完全一致しなければ書き出さずに非 0（上の「集計の検算」） | `authz-matrix-patrol-aggregate.test.mjs` の 3 試験（Codex の再現〔報告に違反 1 件・台帳はヘッダーのみ〕、報告に無い行が台帳にある、列不足と理由違いの重複。直す前の集計ではいずれも 0 で終わることを確かめた） |

3回目の修正の再実測: 作成者本人の経路は 12 行すべて検査済み（未検査 0・違反 0）。要求は 12 件増えて 5396 件。例外台帳は 184 行 → 185 行（消した行は無い）:

- **足した 1 行（指摘1。拒否を期待する個別契約の状態変更を検出に含めて初めて出た）**: `POST /api/v1/timeline/posts` の `SUPPORTER`・`WRITE_STATE_CHANGED`。個別契約 T6（SUPPORTER の新規投稿は 403）に対し、実測は 201 で `timeline_posts` に 1 行 INSERT（巡回は要求前へ戻した）。同じ要求の `CONTRACT_DENY_2XX`（既知の P1 CMP-261216-0922、未着手）と同根で、拒否されるべき投稿が実際に作られていることの裏付け。理由列は「第2段・修正隊の実測（3回目の指摘1: …）: 201 と timeline_posts: INSERT 1（契約は 403）…」。

2回目の修正の再実測で、違反集合（184 件）・要求数（5384 件）は変わらず、例外台帳の増減は無い。変わったのは検査件数だけ（上の表の「直す前」）。

例外台帳の増減（1回目の修正。175 行 → 184 行）:

- **消した 1 行（指摘2。誤計上と分かって出なくなった）**: `GET /api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/respondents` の `CROSS_TENANT_ADMIN`・`EXISTENCE_HIDING`。`SurveyController` はサービスへ `surveyId` と利用者 ID だけを渡し、応答の差（403 SURVEY_013／404 SURVEY_001）は子資源（アンケート）の実在から来ていた。親スコープだけを不在にすると割れない。子資源軸の `CHILD_EXISTENCE_HIDING`（2 行）と `CHILD_CROSS_TENANT`（1 行）は残る。
- **足した 10 行（指摘1。有効な本文で比べて初めて認可に届き、割れた）**: いずれも `CHILD_EXISTENCE_HIDING`（別テナント管理者・非所属の 2 行ずつ）。`PATCH /api/v1/bulletin/threads/{threadId}/priority`（実在の子=403 COMMON_002／不在の子=404 BULLETIN_002）、`PUT /api/v1/bulletin/categories/{categoryId}`（403 COMMON_002／404 BULLETIN_001）、`POST /api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/questions`（403 SURVEY_022／404 SURVEY_001）、`POST /api/v1/teams/{teamPublicId}/schedules/{scheduleId}/activity-sync-preview` と組織版（403 VISIBILITY_001／404 SCHEDULE_001）。理由列は「第2段・修正隊の実測（指摘1: …）: <応答>」。
- ほかの 174 行は引き続き出ている。

### main 取り込み後の再実測（2026-12-22）

PR #5979 に `origin/main`（分岐後の 144 コミット）を取り込んだ（衝突なし）。取り込み後、巡回の番人 2 本と台帳照合 2 本が赤になったので、次のとおり直して再実測した（製品コードは変えていない）。

- **分類台帳に 2 行を足した**: #6018（個人ブログのフォロワー限定）で元 TSV の scope=in に `GET /api/v1/users/me/blog/posts/{id}`（`SELF`。`BlogPostService#getMyPostById` が記事 id と著者本人の複合一致を検証）と `GET /api/v1/users/{userId}/follow-state`（`SELF`。`@SelfScopedEndpoint`）が入ったのに、分類台帳が追従していなかった（`PatrolShardGuardTest` のキー集合一致が赤。`node scripts/authz-scope-in-classification-check.mjs` も main 上で NG だった）。分類台帳は 990 行 → 992 行。
- **子資源の要否表に 4 行を足した**: 上の 2 行と、#5935（活動記録の添付）で分類台帳に入った `GET /api/v1/activities/{activityId}/attachments`・`GET .../attachments/{fileId}/download-url`。要否表への登録漏れを `PatrolContractTablesTest#子資源の要否表の登録漏れ`（指摘4で足した逆方向の照合）が検出した。451 行 → 455 行（要 382 → 386）。
- **例外台帳から 2 行を消した（185 行 → 183 行）**: `GET /api/v1/gallery/albums` の `OUTSIDER`・`OUTSIDER_2XX` と `CROSS_TENANT_ADMIN`・`CROSS_TENANT_ADMIN_2XX`（初回実測の 200、要確認のまま）。#6005（CMP-261217-2357、アルバム一覧の入力契約）で `teamId` と `organizationId` の両方指定が 400 `COMMON_001` になり、両方のクエリを埋める巡回の要求は全主体で 400 になった（正常対照も 400。「拒否が期待される主体の要求が認可に届かない: 入力不正」の未検査に入る）。#6005 は一覧を「閲覧者に見えるアルバムだけに絞る型で、所属が無ければ 200 の空配列」と明記しており、旧 2 行は認可の欠陥ではなく絞り込み型の 200 を数えていたものと読める。ただしこの行は今は入力不正で未検査なので、どちらか一方のクエリだけを送って認可まで届かせるのは後続の課題（排他のクエリ引数の生成）とする。
- 新しく見えた違反は無い。足した 4 行は、本人の記事詳細とフォロー状態が `SELF`（子資源の比較の対象外の主体）、活動記録の添付 2 行が資源未対応（実在の添付を作っていない）または親スコープがパスに無い、で子資源の検査には入っていない。

再実測（`c594dd6f0d`、再生成モード）: 試験 145 本すべて緑、違反 183 件、要求 5416 件、到達率は 5 区分すべて 80% 以上（ADMIN 90.4%・DELEGATED 87.5%・PUBLIC 96.4%・SCOPE_MEMBER 81.8%・SELF 87.6%）。集計の試験 39 本すべて緑。

### 認可 P1 の是正を取り込んだ再実測（2026-12-23、CMP-261216-0922）

タイムラインの新規投稿・編集・削除・ピン（CMP-261216-0922・0924）、投票の選択肢（0923）、掲示板の添付削除（0925・0926）の是正を1本に統合し、巡回の台帳類を実装に合わせて直した。

- **分類台帳の区分を直した（5 行）**: T6 `POST /api/v1/timeline/posts` は DELEGATED → SCOPE_MEMBER（MEMBER 以上なら権限名なしで投稿可。マスター裁定 D1。配下配信の指定だけ管理＝BRANCH_ESCALATION）。T8 `PATCH /api/v1/timeline/posts/{id}` は DELEGATED → SCOPE_MEMBER（編集は本人のみ。D5）。T9 `DELETE /api/v1/timeline/posts/{id}`・T11 `POST /api/v1/timeline/posts/{id}/pin` は ADMIN → DELEGATED（ADMIN か `MANAGE_POSTS` 付き DEPUTY。削除は本人も。D2）。B58 `DELETE /api/v1/bulletin/attachments/{id}` は ADMIN → DELEGATED（ADMIN か `MANAGE_CONTENT` 付き DEPUTY。本人は所属を外れても可。D4）。区分は 116 行が DELEGATED になった。
- **委譲の契約表**: T6・T8 の 2 行を外し、T9（B 型・`MANAGE_POSTS`・権限なし DEPUTY は拒否・作成者本人の経路あり）、T11（B 型・`MANAGE_POSTS`・拒否・経路なし）、B58（`MANAGE_CONTENT`・作成者本人の経路あり）を足した。B58 は当初 B 型・本番 seed の既定権限で許可（DEFAULT）としたが、検分の指摘で判定をスレッド削除と同じ A 型（権限グループの明示付与のみ。権限なし DEPUTY は拒否〔DENY〕）に直し、契約表もそれに合わせた。作成者本人の経路の資源にタイムライン投稿を足した（`PatrolResources.AUTHOR_KINDS`。掲示板の添付は資源の種別自体が無いので「資源未対応」で飛ぶ）。
- **子資源の要否表**: タイムラインの削除・編集・ピンと掲示板の添付削除を「秘匿済み」にし、区分の列を分類台帳に揃えた。
- **個別契約（`PatrolPrincipalContracts`）**: T6 に MEMBER の許可、T8 に ADMIN（本人）の正常対照と MEMBER・権限なし DEPUTY・委譲 DEPUTY の 403、T9・T11 に MEMBER・SUPPORTER の 403 と GUEST の 404 を足した。DELEGATED 区分は MEMBER・SUPPORTER・GUEST を拒否主体にしないので、ADMIN 区分のときに見ていた拒否をここで残す。B58 には同じ個別契約を置かない。巡回は掲示板の添付の資源を作らず（`PatrolResourceKind` に種別が無い）、実在する添付の ID で叩く入力を作れないため、契約を置いても到達しない。B58 の MEMBER・SUPPORTER の 403、所属なし GUEST の不在と同じ 404（`BULLETIN_007`）、既定権限だけの DEPUTY の 403 は `BulletinAttachmentDeleteAuthorizationIT` が固定する。T9・T11 は SUPPORTER に見える組織 A の通常投稿で叩く（チーム A の投稿は SUPPORTER に見えず 404 になり、403 の判定に届かない）。
- **例外台帳から 8 行を消した（183 行 → 175 行）**: `DELETE`・`PATCH /api/v1/timeline/posts/{id}` と `POST /api/v1/timeline/posts/{id}/pin` の `CHILD_EXISTENCE_HIDING`（別テナント管理者・非所属の 2 行ずつ。見えない投稿が不在と同じ 404 になった）、`POST /api/v1/timeline/posts` の `SUPPORTER`・`CONTRACT_DENY_2XX` と `WRITE_STATE_CHANGED`（SUPPORTER の新規投稿が 403 になり、状態も変わらない）。足した行は無い。返信添付一覧 GET の 2 行（`CHILD_EXISTENCE_HIDING`）は今回の範囲外で残る。投票（T14）は分類台帳の外。

再実測（`20a5c4b5dc`、WSL2・Docker）: 巡回の試験 145 本すべて緑、違反 175 件＝例外台帳 175 行（新しい違反 0・台帳にあって出なかった 0）、要求 5426 件、到達率は 5 区分すべて 80% 以上（ADMIN 90.4%・DELEGATED 87.5%・PUBLIC 96.4%・SCOPE_MEMBER 81.8%・SELF 87.6%）、作成者本人の経路 13/13 成立（B58 の 1 行は資源未対応）、集計の検算は全件一致、集計の試験 39 本すべて緑。掲示板の添付は巡回が実在の添付を作らないので、B58 の正常対照・子資源の比較は「入力生成不能」のまま（是正の確かめは掲示板の IT による）。

### 所要（AC-23）

WSL2・Docker・OpenJDK 21 で、`authzPatrolTest` の Gradle 全体（コンパイルを含む）は **8 分 36 秒**（目標 15 分以内）。検分の指摘を直した後の再実測（`--no-daemon`、`gradle-turnstile.sh` 経由、`verification-run.mjs` の検証コピー）: 1回目の修正（`0aa213176a`）は通常モード **8 分 27 秒**（140 試験すべて緑・違反 184＝台帳 184、巡回本体〔`meta millis` の 4 shard 合計〕約 123 秒）、再生成モード 10 分 15 秒（同 約 126 秒）。2回目の修正は、再生成モード 10 分 0 秒（`50f2387abb`、141 試験すべて緑）、通常モード **10 分 2 秒**（`e8fa3218fa`、141 試験すべて緑・違反 184＝台帳 184、巡回本体 約 120 秒。検査件数は再生成モードと同じ）。3回目の修正は、再生成モード 10 分 40 秒（`22782f9155`、143 試験すべて緑）、通常モード **8 分 48 秒**（`d71af09c01`、143 試験すべて緑・違反 185＝台帳 185、巡回本体 約 122 秒。作成者本人の経路の 12 要求が増えた）。5回目の指摘の修正（`33fc8ac983`）は通常モード **13 分 3 秒**（145 試験すべて緑・違反 185＝台帳 185・集計の検算は全件一致〔5 区分の到達率すべて 80% 以上、DELEGATED 14/16＝87.5%〕、巡回本体 約 148 秒）。同じ WSL で別の担当の実機 E2E（Spring Boot・Nuxt・Playwright）が並行して動いていた（load average 約 3）ための伸びで、巡回の要求数は変わっていない。main 取り込み後（2026-12-22）は、再生成モード 10 分 48 秒（`c594dd6f0d`、145 試験すべて緑）、通常モード **11 分 13 秒**（`d2f45d1574`、145 試験すべて緑・違反 183＝台帳 183・集計の検算は全件一致）。

### 残る課題

委譲 DEPUTY の正常対照が成立しない 32 行（前提資源の不在 404 が 18 など）は、マスター裁定（2026-12-18）で理由付きの合格とした。前提資源（フレンド関係・再発行依頼・所属申請・ダイジェスト・メディア・作成者本人の下書き）と有効な本文を用意して成立させる作業は台帳 CMP-261218-1849 で扱う。
