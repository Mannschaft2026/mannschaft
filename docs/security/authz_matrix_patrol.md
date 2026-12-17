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
| `WRITE_STATE_CHANGED` | 拒否が期待される書き込み要求の前後で、巡回が作った資源の内容（行の集合とハッシュ）が変わった（UPDATE・論理削除・物理削除・INSERT。変えた状態は次の要求の前に要求前へ復元する）。仕組みは「第2段の隔離基盤」 | 第2段 AC-5 |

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
- **拒否が期待される書き込み**（`Purpose.DENIED_EXPECTED`）で差が出たら違反 `WRITE_STATE_CHANGED`（証拠に表ごとの差を書く）。**許可リストに登録した正常対照・個別契約**の変更は違反にしない。
- どの場合も、差があれば**次の要求の前に要求前の状態へ復元**する（増えた行は削除、減った行は INSERT、変わった行は主キーで UPDATE。生成列は書かない）。復元のあと取り直して要求前と一致しなければ `PatrolStateRestoreException` を投げ、**当該の組を失敗として中断する**（赤にする）。要求が途中例外で終わったときも、投げ直す前に同じ復元をする（`WriteGuard#abort`）。
- 試験: `PatrolSandboxIT#ac5_*`。UPDATE・論理削除・物理削除・INSERT がそれぞれ成功する合成 Controller（認可なし。standalone の MockMvc だけに載せ、通常のコンテキストには載せない）を、拒否が期待される主体で叩き、①`WRITE_STATE_CHANGED` を検出する ②すべての要求が同じ初期状態から始まる（後続の主体が同じ初期状態を観測する）③巡回が作っていない既存行が変わらない、を確かめる。対照として復元しない（`WriteGuard.NONE`）と初期状態がずれることも確かめる。`PatrolWritePolicyTest` は判定エンジン側（違反にする・しない、例外時・復元失敗時の流れ）。実コンテキストの巡回では `AuthzMatrixPatrolBase#ac5_書き込みで状態が変わらない` が例外台帳と突き合わせる。

### 書き込みの許可リスト（AC-6）

書き込みを叩いてよい主体は次の 2 つだけ。それ以外の主体で叩こうとすると `PatrolEngine#requireWriteAllowed` が例外にする。

1. 拒否が期待される主体（`PatrolEngine#deniedSubjects` と、種別取り違えの主体）
2. `PatrolWritePolicy` に（メソッド・パス・主体）を明示した、正常対照（`withControl`。2xx を期待）と個別契約（`withContract`。期待するステータスを決める）

登録した書き込みも、2xx で成功した変更を含め、**すべて AC-5 の検出・復元の対象**になる。正常対照が期待どおりに成功しなかったときは「入力生成不能」に積み、合格に数えない。未認証は登録できない。いまの登録は 0 件（`AuthzMatrixPatrolBase#writePolicy` の既定は `PatrolWritePolicy.denyOnly()`）。

### 後続の隊が足す口

`AuthzMatrixPatrolBase` の次のメソッドだけを編集すれば足りる（ほかの部品は触らない）。

| 足すもの | 場所 | 使い方 |
|---|---|---|
| 実在資源の作成と登録（資源隊） | `createResources(Fixture, PatrolSandbox)` | 試験データと同じトランザクションの中で呼ばれる。資源を INSERT したら、その表と「巡回が作った行」を選ぶ条件を `sb.registerOwned("表名", "team_id IN ({teams})")`（`{users}`・`{teams}`・`{orgs}` は記録済みの ID の列挙に置換される）で登録する。条件で選べない行は `sb.recordRow("表名", "主キー列", 値)`。巡回の最中に勝手に増える表は `sb.registerEphemeral("表名", "主キー列", "子表の外部キー列 または null")`。登録した行は、後始末と書き込みごとの状態比較（UPDATE・論理削除・物理削除・INSERT の検出）の対象になる。**作った行を登録しない資源は、後始末も状態比較も及ばない**ので、作ったら必ず登録すること |
| 正常対照・個別契約の書き込み（主体隊・資源隊） | `writePolicy()` | `PatrolWritePolicy.builder().withControl("POST", "/api/v1/…", Subject.ADMIN, "{…本文…}").withContract(…).build()` を返す。行（メソッド・パス）と主体を明示する。本文は省略すると空の JSON |
| 新しい主体 | `Fixture#userOf` と `createFixture` | 利用者の ID は `PatrolIds.JVM.allocate("users", …)` の帯から取り、作る前に `sb.recordUser` で記録する |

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
- 変数名・パスから資源への対応は `PatrolResourceValues` の規則表。主体隊へは `PatrolResourceIds`（`id`・`idOfTenantB`・`authorOf`・`valueFor`・`freshId`）で渡す。
- 公開テナント D は PUBLIC・ACTIVE のチーム・組織で、PUBLIC 区分の行だけが使う。A・B・C は非公開のまま。
- 作れない種別は黙って飛ばさず、報告の `unsupported` 行と集計の「未対応」に出る（`PatrolResourcesTest`）。
- 到達率の分母は分類台帳上の正常対照対象 GET 全件に固定する。URL を作れない行・未解決の行も分母に入れ、分母 0 は達成にしない。未到達の行には理由区分（資源未対応／本文必須／外部依存／製品の不具合疑い）を付けて `unreached` 行に出し、`scripts/authz-matrix-patrol-aggregate.mjs --unreached` で見る。

到達率（前 → 後。目標 80%）: SCOPE_MEMBER 72/130 (55.4%) → 107/130 (82.3%)、PUBLIC 13/28 (46.4%) → 27/28 (96.4%)、ADMIN 41/52 (78.8%) → 46/52 (88.5%)、SELF 107/127 (84.3%) → 111/127 (87.4%)。DELEGATED は 4/16 → 6/16（権限の seed は主体隊の担当）。

実在資源で新しく見えた違反は 1 件（`GET .../surveys/{surveyId}/respondents` の存在秘匿、実在=403 SURVEY_013 / 不在=404 SURVEY_001）で、例外台帳に登録した。違反は計 89 件。

## 検査を飛ばした行の数え方

巡回は、URL を作れない・スコープの変数を特定できない・向きを決められない行の検査を**飛ばす**ことがある。飛ばした行は合格に数えず、不変条件ごとに「対象行／検査した行／飛ばした行と理由」を必ず出力する（集計スクリプトの「不変条件ごとの網羅」、各 shard の `coverage`・`skip` 行）。試験は「検査した行＋飛ばした行＝対象行」を確かめ、黙って省かれた行がないことを保つ。`--ledger` は 4 shard が同一実行（runid 一致）で揃っていないと失敗する。

## 既知の限界（第1段）

- **正常系の書き込みは、既定ではしない。** 書き込み系（POST/PUT/PATCH/DELETE）は拒否が期待される主体でだけ叩く。書き込みの正常対照・個別契約は、第2段の許可リスト（`PatrolWritePolicy`。下の「第2段の隔離基盤」）に登録した行・主体だけで、いまは 0 件。登録がなければ、書き込み API の「許されるべき主体が通る」ことは確かめない。要求本文は空の JSON（`{}`）なので、本文の検証で 400 になれば認可に届いていない（「入力不正」に数える）。
- **資源 ID は存在しない値で叩く。** スコープ（チーム・組織）は実在する値で埋めるが、それ以外の資源 ID（`{id}`、`{threadId}` 等。`RESOURCE_LOOKUP` の行）は存在しない値で叩くため、持ち主スコープの逆引きに届く前に 404 になる行が多い。そのため認可到達率が低い区分が出る。実在する資源を作る正常対照は後続の課題。
- **スコープの取得元が BODY の行**は、本文が空なので認可に届かない。
- **種別取り違え（AC-10）は、スコープ変数がパス・クエリにある行**が対象。チームと組織の両方の変数を持つ行（例: `/organizations/{orgId}/teams/{teamId}`）は対象外（件数は報告に出る）。本文でスコープを受ける行は対象外。
- **SUPPORTER・GUEST は主体にしていない。** SYSTEM_ADMIN も主体にしない（別戦役）。
- 分類台帳の区分は、人が全行を読み切ったものではない。食い違いは製品の欠陥か台帳の誤りかを断定せず「要確認」として扱う。
- 範囲外 API（`scope=out`）は対象にしない。閉鎖は既存の `ExtendedScopeInScopePatrolIT` が確かめる。
- 実コンテキストの巡回は MockMvc（サーブレットのフィルタ連鎖あり）で、本番の Cloudflare・ネットワーク層は通らない。

## 既存の仕組みとの関係

`ExtendedScopeInScopePatrolIT`（閉鎖中の範囲内 API 巡回）の仕組みを踏襲した。同じ基底（`AbstractMySqlIntegrationTest` の共有コンテキスト。構成キーを増やさない）、`user(id).roles(..)` による認証、実コンテキストの `RequestMappingHandlerMapping` から Controller のメソッドを引いて必須クエリ・パス変数を型に合わせて埋める方式、固定 ID の試験データの後始末、実測と台帳の完全一致（`@Disabled` にしない）。
