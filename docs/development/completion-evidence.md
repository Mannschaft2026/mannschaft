# 完了証拠ゲート

台帳の行の状態を新たに「完了」へ変えるPRは、同じPRで `docs/evidence/<CMP-ID>.json` を追加し、証拠列へ `[完了証拠](evidence/<CMP-ID>.json)` の形でリンクする。リンク先は台帳ファイルからの相対pathである（台帳の新配置の月別・legacy ファイル `docs/task-list/*.md` からは `[完了証拠](../evidence/<CMP-ID>.json)`。検査器は `evidence/X` と `../evidence/X` を同じ証拠として扱い、配置の移行を証拠の差し替えとは判定しない）。台帳の行は月別ファイルを直接編集せず、変更申告で変える（CMP-261124-1222 ④）。完了への遷移は `node scripts/task-list-ledger.mjs update <CMP-ID> --set 状態=完了 --set 証拠="[完了証拠](../evidence/<CMP-ID>.json)"` で update 申告（`docs/task-list/changes/`）を作り、同じ PR に証拠 JSON を入れる。Task-List PR Gate は申告を適用した実効台帳（古い枝の PR は最新 base の月別＋base の申告＋PR が足した申告の仮想 head）で完了遷移を選び、完了 update 申告は証拠 JSON が無ければ赤・あれば検証する。台帳 bot の畳み込み PR（申告を月別ファイルへ反映して消す）は実効台帳が変わらないので証拠の選定は0件。索引 `docs/task-list.md` には CMP 行を置かない。台帳は従来どおり7列で、セル内の `|` は `\|` にする。

台帳の配置（CMP-261124-1222）: 旧配置は `docs/task-list.md` 1ファイル、新配置は索引 `docs/task-list.md`（前置きのみ）＋ `docs/task-list/YYYY-MM.md`（ID `CMP-YYMMDD-HHMM` の YYMM の月）＋ `docs/task-list/legacy.md`（旧形式 ID）。`docs/task-list/` に `YYYY-MM.md` か `legacy.md` があれば新配置と判定する。読む側（Task-List PR Gate・merge_group 検査・完了証拠 CLI・台帳衝突の自動修復・Java 番人・β棚卸し）はすべて共通の読み取り（`scripts/task-list-ledger.mjs` の `readLedger`、Java は `TaskListLedger`）で両配置を同じ行集合として読み、base・head・分岐点の配置が異なっていても判定は変わらない。取得失敗は空とみなさず、行0件は赤にする。

PR 側の Task-List PR Gate は2段構成である（CMP-261203-1110。GitHub が public リポジトリでの `pull_request_target` を既定で止め、2026-12-02T23:22Z 以降 startup_failure になったため作り直した）。受付 `.github/workflows/task-list-pr-gate-trigger.yml`（name `Task-List PR Gate (trigger)`、`on: pull_request`、`permissions: {}`、checkout もコード実行もしない）が合図を出し、その完了を `.github/workflows/task-list-pr-gate.yml` が `on: workflow_run` で受ける。`workflow_run` は常に既定ブランチ（main）の workflow 定義で動き、validatorは main（`github.sha`）からcheckoutしたtrusted版だけを実行する。対象 PR は `workflow_run.pull_requests`（fork の PR では空）→ `head_sha` に関連付いた PR → head ブランチの open PR の順で特定し、`pulls.get` で取り直した最新の PR（題名・本文・base・head）で判定する。PR の現在の head が `workflow_run.head_sha` と違えば古い起動なので何もしない。concurrency の group は head SHA 単位（`cancel-in-progress: true`）である。受付の完了順は起動順と一致しないため、PR 番号単位だと古い head の起動が新しい head の検査を取り消し、最新 head に必須チェックが付かなくなる（PR #6190）。同じ head の再評価（本文の編集）は後の起動が前を取り消し、最新の本文で判定する。結果は commit status で PR の head に context `Task-List PR Gate` として報告する（CMP-261226-0135。開始時 `pending`、終了時 `success` / `failure`。PR の特定・checkout・検査中の例外も `failure` として報告し、取り消された起動は `error` で閉じて `pending` を残さない。説明は140文字までで、理由の全文は run の job summary に書く）。以前は checks API のチェックランで報告していたが、付き先の check suite を選べず、受付の古い run の suite ごと隠れて必須チェックが Expected のまま残ったため改めた（[merge_queue_operations.md](merge_queue_operations.md#task-list-pr-gate-が合格しているのに-expected-のままになるとき)）。必須チェックの発行元の指定は integration_id 15368（GitHub Actions）なので、`GITHUB_TOKEN` で投稿した status で満たせる。ジョブ自身の名前は `Task-List PR Gate (evaluate)` で、そのチェックランは main の SHA に付く（必須チェック名と重ねない）。下記の実装PRのcheck集計（`summarizeImplementationChecks`）は、旧方式のチェックランと新方式の commit status の両方を判定に加える。legacy backfill も commit status で書き、成功のチェックランがあるか、最新の status が `success` の PR は飛ばす。PR の head に付く受付のジョブ `Task-List PR Gate trigger` は合図だけで必ず success になり、集計に加わっても結果を変えない。PR headから取得するのは台帳とJSONなどのデータだけで、PR由来のソースをcheckout・import・実行しない。証拠JSONだけのdocs PRはコード登録対象から除外する一方、完了遷移と証拠変更は検査する。validatorがbaseにまだ無い初回導入PRはbootstrapとして登録検査だけ行い、このPRがmainへ入った後に完了証拠検査が有効になる。mainからvalidatorを削除・改名するPRはTask-List PR Gateが`pulls.listFiles`の`removed` / `previous_filename`で拒否し、bootstrap経由で検査を無効化できないようにする。

### merge queue（`merge_group`）経路

PR 側ゲート（受付の `pull_request` → `workflow_run`）は `merge_group` で発火しないため、merge queue 用に別 workflow `.github/workflows/task-list-pr-gate-merge-group.yml`（`on: merge_group` の `checks_requested` のみ）を置き、同名ジョブ `Task-List PR Gate` を報告させる。PR 側の `task-list-pr-gate.yml` には `merge_group` を入れない。同一 workflow 内でジョブ単位の `if` で分けると skipped の同名チェックが PR 側にも報告され、必須チェックの判定に混ざるためである。

- PR 側（受付の `pull_request` → `workflow_run`。CMP-261203-1110 より前は `pull_request_target`）: CMP-ID 登録・完了証拠の検査。判定ロジック・権限は不変で、checkout は main（`github.sha`）の検査器だけ。
- merge_group 側: PR 本文検査・完了証拠検査は各 PR の PR 側ゲートで済んでいるため行わない。合成コミット（`merge_group.head_sha`）の台帳（`docs/task-list.md`、新配置では `docs/task-list/*.md` も横断）の構造だけを `scripts/task-list-structure-check.mjs` で検査する。新配置のときだけ配置違反（ID の月以外のファイル・旧形式 ID が legacy 以外・legacy に新形式・ファイル名が YYYY-MM.md / legacy.md 以外・索引に CMP 行）もファイル名付きで fail にする。CMP-ID（新旧両形式）の重複、列数≠7、未完行の状態セル先頭の優先度 `P1`〜`P5` 欠落、ファイル不在・空・CMP 行0件・緩い走査と厳密抽出の件数不一致はいずれも理由を出力して fail にする。判定規則は Java 番人 `TaskListCmpIdDuplicateGuardTest` の移植で、行終端（LF・CRLF・CR・NEL・U+2028・U+2029）や空白・trim の扱いも Java に合わせている。規則を変えるときは両方と共有 fixture `scripts/fixtures/task-list-ledger-cases.json`（Node・Java の両方が読む）を同時に直す。
- 検査器は確定した main の先端（`merge_group.base_ref`）からワークスペース直下へ checkout したものだけを実行し（`base_sha` は queue で先行する未マージのエントリを含みうる合成コミットなので検査器の取得元にしない。CMP-261124-1222 ④）、`base_sha`・`head_sha` からは台帳（索引と `docs/task-list/`）だけを sparse checkout で別ディレクトリ（`.merge-group-base/`・`.merge-group-head/`）へ取得する。キュー内の PR が改変した検査器で自己承認することはできない。main に検査器が無い場合は合格にせず fail する（本 workflow を入れた PR が main に入るまでは merge queue を有効化しないこと）。権限は `contents: read` のみ、`persist-credentials: false`。

## 着手前と完了申告前の照合

リポジトリのルートで、GitHub CLI が PR・Checks・Actions を読める状態で実行する。対象は Mannschaft2026/mannschaft。台帳、連絡板、PR は書き換えない。

```sh
git fetch origin main
node scripts/task-list-audit.mjs CMP-261229-1255 CMP-261123-1334
node scripts/task-list-audit.mjs --active
node scripts/task-list-audit.mjs CMP-261123-1334 --pr 4808
```

- `--active` は実効台帳で状態が P1〜P5 の行を対象にする。新規登録前や完了済みの案件は ID を直接指定する。
- 出力の `main` と `board` は照合時のコミット。`claims` は連絡板の担当、`mentions` は公開中の PR の件名・本文での言及、`updates` は申告・証拠ファイルを変更する PR 番号。自分の PR や申告の畳み込みも含む。担当の分担や言及だけでは競合と判定しない。作業範囲と申告の新旧を確認する。
- `references` は台帳の証拠欄から拾った番号、`records` は main の証拠パス。どちらも候補で、証拠の内容や受入条件の達成は別途確認する。
- `--pr` は ID ひとつと実装 PR 番号を指定する。マージ時点の検査、実装 head、変更範囲、成功した CI 実行の候補を取得する。作業ツリーの `docs/evidence/<CMP-ID>.json` があれば既存の検証器で実装 PR、CI、参照ファイルと照合する。候補だけでは案件との対応を保証しない。

| 終了コード | 判定 |
|---|---|
| 0 | 照合が終了し、同じ申告・証拠の変更なし。`--pr` 指定時は証拠 JSON も検証済み |
| 1 | 未登録、取得失敗、古い origin/main、証拠不整合など。取得・検証エラーは標準エラーを確認する |
| 2 | 同じ申告・証拠の変更あり。未登録や候補のみでも変更があれば 2 を優先する |
| 3 | 実装 PR の候補を取得したが、証拠 JSON がなく未検証 |

終了コードとあわせて各行の状態、`--pr` 指定時は `implementation.evidenceValidated` を確認する。完了申告は従来どおり差分検査と Task-List PR Gate を通す。

## JSON形式

```json
{
  "schemaVersion": 1,
  "cmpId": "CMP-261010-1234",
  "scope": "app",
  "implementation": { "pr": 1234, "sha": "40桁の実装PR head SHA" },
  "acceptanceCriteria": [
    {
      "id": "AC-1",
      "description": "受け入れ条件",
      "tests": [{ "name": "対象テスト名", "evidence": "backend/src/test/.../FeatureTest.java" }]
    }
  ],
  "ci": [{ "runId": 123456789 }],
  "stages": {
    "review": { "status": "passed", "evidence": "https://github.com/OWNER/REPO/pull/1234" },
    "real": { "status": "passed", "evidence": "docs/evidence/実機ログ.md" },
    "exploratory": { "status": "passed", "evidence": "docs/evidence/住民観測.md" }
  },
  "regressions": []
}
```

実装PRの `head.sha` を記録する。完了状態を記録する台帳更新PR自身のSHAは使わない。GitHub APIで同一リポジトリの実装PRがmerge済みで、PR head SHAがJSONと一致すること、マージ時点の世代のcheck/status（マージ時点で実行中だったcheckは最終結果。下記「checkの世代規則」）に失敗・未完了がなく少なくとも成功checkを含むことを検査する（main 側の故障に巻き込まれた失敗だけは、`implementation.baseFailureWaivers` の宣言と機械照合で許容しうる。下記「main 側の故障に巻き込まれた失敗の許容」。理由が PR の題・本文の CMP-ID の数だけの Task-List PR Gate の failure は、`implementation.taskListGateBodyWaiver` の申告と機械照合で除きうる。下記「CMP-ID の数だけで不合格になった Task-List PR Gate の除外」。どちらにも当たらない failure は、マスターが個別に裁可し、修正が main に入って main で緑に戻っている場合に限り、`implementation.masterApprovedCheckWaivers` の記録と機械照合で外しうる。下記「マスター裁可の例外」）。GitHubが明示する `skipped` / `neutral` は許容する。`ci[].runId` は各runが同一リポジトリ・実装head SHA・`conclusion=success` であることを個別に照合する。404、権限不足、APIエラーは成功扱いにしない。通常のコードPRでは過去の全証拠JSONを取得せず、新規完了と今回変更された完了証拠だけを取得する。

### checkの世代規則

check runとcommit statusはhead SHA単位でしか取得できず、`check_run.pull_requests` はopenのPRしか返さないため、PR番号では絞れない。マージ後に同じhead SHAから別PRが開かれると、その別PRのcheck（例: 重複PRのTask-List PR Gateのfailure）が同じSHAに積まれる。そこでworkflowは `checks.listForRef` を `filter: 'all'` と `github.paginate` で全件取得し、実装PRの `merged_at` とともに `summarizeImplementationChecks` へ渡す。規則は次のとおり。

- `mergedAt` が欠落・不正なら拒否する。
- commit status は `created_at <= mergedAt` のものから、context ごとに最新の1件（`created_at` 降順、同時刻なら `id` 降順）を採り、`success` 以外なら拒否する。
  - 例外（CMP-261226-0135）: 公式の **Task-List PR Gate**（作成者が `github-actions[bot]`、type `Bot`）の最新がマージ時点で `pending` なら、最終結果で判定する。status は更新されず1件ずつ積まれるため、そのままでは後で `success` になっても永久に拒否されるからである。別の context と別の作成者の status には適用しない。
    - 同じ `target_url`（空でない＝同じ run）の、その `pending` より後の最初の終了 status を採る。`success` なら合格、`failure` なら拒否、無ければ「マージ時点で実行中で、まだ完了していない」として拒否する（完了後にゲートを再実行すれば最終結果で判定する）。
    - それが `error`（取り消し）なら、下記のチェックランの `cancelled` と同じ考え方で、次の両方を満たすときだけ判定から除く。(1) その `pending` より前の最新の終了 status（または旧方式の同名チェックラン〔app は github-actions〕の最新の完了。両方あれば新しい方、同時刻なら両方）が success。(2) 直後に始まった別の run（別の `target_url` の最初の `pending`）が `success` で終わっている。さらに後の run の success では代えない。
    - マージ前に終わっている最新が `failure` / `error` なら、マージ後に success があっても拒否する。
- check runは `completed_at <= mergedAt` のものから、名前ごとに最新の1件（`completed_at` 降順、同時刻なら `id` 降順）を採る。
- マージ時点で実行中だったcheck（`started_at <= mergedAt` で、未完了またはマージ後に完了）は、実装PRの世代のcheckとして最終結果で判定する（CMP-261204-1619）。merge queue では、PR自身のcheck（PR 軽量検査・Install・Smoke E2E など）が完了する前に `merge_group` のCIだけでマージされうるためである（実例: #5255 は 01:44:42Z にマージされ、PR自身のcheckは 01:46〜02:20 に success で完了した）。
  - 完了済みなら、その `conclusion` を判定に加える。success / skipped / neutral 以外（failure・cancelled・timed_out など）なら拒否される。
  - 未完了なら拒否する。完了後にゲートを再実行すれば最終結果で判定される。
  - 同じ名前でマージ前に完了したcheck（最新の1件）とマージ時点で実行中だったcheckがあれば、両方の結果を判定に加え、どれかが失敗なら拒否する。
  - 例外（CMP-261215-0523。旧方式のチェックランに適用する）: マージ時点で実行中だった **Task-List PR Gate** が `cancelled` で完了した場合、次の両方を満たすときだけ、その `cancelled` を判定から除く。
    1. 同じ head SHA・同じ名前・同じ app（`app.id` が一致し、欠落していない）の check のうち、マージ前に完了した最新の1件が `success`（別 app の同名 check は選ばない）。
    2. 同じ名前・同じ app で、その `cancelled` の直後に開始した起動（`cancelled` より後に開始したもののうち最も早いもの。取り消しの原因になった後続の起動で、マージ後に開始したものでよい）が `success` で完了している。直後の起動が failure・実行中なら、その後に開始した success（同じ head SHA から後で開かれた別PRの起動でありうる）では代えない。
    - 理由: Task-List PR Gate の workflow は concurrency が `cancel-in-progress` で（現行のグループは head SHA 単位。現行は受付 workflow `task-list-pr-gate-trigger.yml` が pull_request の `edited`・`synchronize` などを受け、その完了を `workflow_run` で受けて検査が起動する）、同じ head の新しい起動が実行中の起動を取り消す。マージの直前に本文が編集されると、マージの最中に走っていた起動が `cancelled` で残る。取り消された起動は結果を出しておらず、失敗の証拠ではない。後続の起動が success であることを求めるので、取り消しで失敗が隠れることも無い。実例: 実装PR #3838（head `77358f79b3`、マージ 2026-10-21T04:22:19Z。当時は pull_request_target 起動）の Task-List PR Gate は 02:16:50Z に success で完了。本文の `edited` で 04:22:10Z・04:22:16Z に起動が2つでき、前者（check 04:22:13Z 開始）が後者に取り消されて 04:22:28Z に cancelled、後者（check 04:22:31Z 開始。マージ後なので世代の判定には採らない）は success。このため締めPR #5713 が「実装PR head SHAに失敗・未完了checkがあるか成功checkがありません」で拒否された（run 49466852279）。
    - 対象を Task-List PR Gate に限る理由: 他の check（PR 軽量検査・Install・Smoke E2E など）では、マージ時点で実行中の起動は merge queue でマージされた PR の**最終結果**そのもので（CMP-261204-1619）、取り消しは手動の取り消しや runner 障害でも起きる。その起動は新しい base を取り込んだ検査でありうるため、古い success で置き換えると、まだ検査されていない組み合わせを合格扱いにしてしまう。Task-List PR Gate は PR 本文と台帳の検査で、検査器は常に main の定義、取り消しの主な原因は同じ head の後続起動であることを workflow 定義（`task-list-pr-gate.yml` の concurrency）から言える。
    - 除かないもの: `failure`・`timed_out` など `cancelled` 以外、マージ前の success が無い（`cancelled` だけ・success がマージ後の起動だけ）、マージ前の同じ app の最新の1件が success でない（success → failure → cancelled）、直後の起動が無い・success でない・実行中（その後に success があっても）、別名・別 app の success、`app` が欠けた check。いずれも従来どおり拒否する。
    - 残る危険: 直後の起動がマージ後に開始していると、それが実装PR自身の起動か、同じ head SHA から後で開かれた別PRの起動かを check run だけでは区別できない（上の「マージ後に開始したcheckは無視する」の理由と同じ）。直後の1件だけを見るので、別PRの起動が選ばれるのは実装PR自身の後続起動が check run を作らなかった場合に限られ、その場合もマージ前の同じ app の success は実装PR自身の検査である。同名の check を別の workflow が作って success を偽る危険は、この例外で新たには増えない（マージ前の success はもともと最新の1件として判定に採られている）。
  - `started_at` が無く `completed_at <= mergedAt` でもないcheckは、世代を判定できないため拒否する。
- マージ後に開始したcheckは無視する（同じhead SHAから後で開かれた別PRのcheckを除くため。マージ前にfailure、マージ後に開始した再実行でsuccessなら、failureが採られて拒否される）。
- `merge_group` のCI成功を実装PRの証拠に代えることはしない。merge_group のrunは合成コミット（`gh-readonly-queue/...`）に付き、実装PRとの対応はブランチ名の慣習でしか取れず、キュー内の先行PRも含みうるため、APIで確実に対応づけられない。
- commit statusは `created_at <= mergedAt` のものだけを使い、contextごとに最新を採る。
- 候補が0件なら拒否する。

### main 側の故障に巻き込まれた失敗の許容（CMP-261207-0917）

上の規則では、実装PRのマージ時点の世代のcheckに failure が1つでもあると、マージ後に開始した再実行は無視されるため、完了は永久に拒否される。main 自体が壊れていた時間帯（PR 単独ではそれぞれ緑の2 PRが合わさって main が赤になった等）にPR自身のcheckが巻き込まれて落ちた場合に限り、証拠JSONに例外を宣言し、ゲートが機械照合できたものだけを許容する。実例: #5392 の head の `PR 軽量検査`（run 47699815180）は、FE ページ棚卸し #5407 と #5176 の合成で壊れた main に巻き込まれて failure になり、同じ時間帯に `ledger-bot/fold` の run 47698510189 も同じステップで落ち、#5440 で main が直った。完了証拠 #5448 はこのため拒否され続けた。

```json
"implementation": {
  "pr": 5392,
  "sha": "080a9702aeb461ad818338548bc0197aae940d77",
  "baseFailureWaivers": [
    {
      "check": "PR 軽量検査",
      "failedRunId": 47699815180,
      "baseEvidenceRunIds": [47698510189],
      "fixPr": 5440,
      "reason": "main の FE ページ棚卸し不整合（#5407 と #5176 の合成）に巻き込まれた。#5440 で修正済み"
    }
  ]
}
```

- 形（`validateEvidence` が検査）: 1件以上の配列。`check` は空でない文字列で配列内で重複しない。`failedRunId`・`fixPr` は正の整数。`baseEvidenceRunIds` は重複の無い正の整数の1件以上の配列で、`failedRunId` を含まない。`reason` は空でない。
- 照合（Task-List PR Gate が宣言のある実装PRについてだけ `actions.getWorkflowRun`・`actions.listJobsForWorkflowRun`（`filter: 'latest'`）・`pulls.get` で取得し、trusted validator の `verifyBaseFailureWaivers` で照合する）。すべて満たさなければ拒否する。時刻は、1. の唯一の例外を除いて run の**作成時刻**（`created_at`＝第1試行の開始。CMP-261210-0003）で比べ、最新試行の開始（`run_started_at`）は使わない。pull_request の再実行は元のマージ ref を、push の再実行は同じ head SHA を使うので、run がチェックアウトするコミット（どの時点の main を含むか）は作成時に決まる。ただし実行時に base ブランチを読む検査（例: api-drift-check は `origin/<base_ref>` を読む）や外部状態に依存する検査（例: npm audit の脆弱性DB）は、再実行で結果が変わりうる。最新試行の開始で比べると、修正PRのマージ後に再実行した失敗 run（修正を含まないまま再び落ちる）を「修正後に開始した」と誤って拒否し、逆に昔作られた run を失敗 run の近くで再実行しただけで時間窓に入れてしまう。実例: Frontend — CI の run 47941423360（Install の npm audit が tar で failure）は `created_at` 2026-12-07T23:08:53Z、第3試行の開始 2026-12-08T08:44:49Z で、修正 #5508 のマージ（08:39:50Z）より後に再実行されていたため、開始時刻で比べていたころは正当な免除が拒否された。`created_at` が欠落・不正な run は照合しない（`run_started_at` で代用しない）。
  1. `failedRunId` の run が同一リポジトリ・実装PRの head SHA の `conclusion=failure` で、`check` と同名のジョブがちょうど1つ failure し、そのジョブに失敗ステップが1つ以上ある。run の作成は実装PRのマージ以前（マージ時点の世代）。加えて、最新試行の開始（`run_started_at`）も実装PRのマージ以前でなければならず、欠落・不正なら拒否する。これが「時刻はすべて作成時刻」の唯一の例外である。ゲートはジョブ・ステップを最新試行（`filter: 'latest'`）で照合し、`summarizeImplementationChecks` はマージ前に完了した同じ check suite の check run を免除するので、マージ後に再実行されると照合した試行（マージ後）と免除される試行（マージ前）が食い違う。最新試行の開始もマージ前であることで、照合する試行がゲートの読むマージ前の世代に属することを保証する（実例の run 47941423360 は最新試行の開始 2026-12-08T08:44:49Z、実装PR #5502 のマージ 2026-12-09T11:41:14Z で満たす）。
  2. `baseEvidenceRunIds` の少なくとも1件が、同一リポジトリ・同じ `workflow_id` の `conclusion=failure` の run で、実装PRとは別のブランチ（`head_branch` も head SHA も異なり、`pull_requests` に実装PRを含まない）であり、作成が失敗 run の作成の前後6時間以内かつ修正PRのマージより前である。窓も作成時刻どうしで比べる（両 run が「同じ時間帯の main」を検査したかを問う窓なので、検査対象のコードが決まった時刻で比べる）。6時間の根拠: 許容するのは「数分で終わる検査が同じ時間帯に main 由来で一斉に落ちた」場合で、実例では故障の検知（20:34Z）から修正（21:52Z）まで約1.3時間だった。気づかれず数時間残ることも見込んで1作業時間帯を覆う6時間を上限とし（`BASE_FAILURE_WAIVER_WINDOW_MS`）、それより離れた失敗は同じ原因とみなさない。
  3. `fixPr` が同一リポジトリで merged、`merged_at` が失敗 run の作成より後（失敗 run が検査した main は壊れていて、後で直された）。実装PR自身は指定できない。
  4. `check` と同名のジョブの失敗ステップ名の集合が、失敗 run と比較 run で一致する。
- 照合できた宣言だけが `summarizeImplementationChecks` の `waivedFailures`（`{check, failedRunId, checkSuiteId}`）になり、check 名が同じで、かつ失敗 run と同じ check suite（`check_suite.id` = run の `check_suite_id`）に属する `conclusion=failure` の check run だけを `waived` に置き換える。同名でも別の run の failure、`cancelled`・`timed_out` などは置き換えない。宣言していない check の失敗は従来どおり拒否する。
- `validateEvidence` は `waived` を、証拠JSONが `baseFailureWaivers` を宣言している場合に限って受け付ける。従来どおり成功checkが別に1つ以上必要である。
- run・ジョブ・修正PRの取得が404・権限不足・APIエラーになった場合は、従来どおり成功扱いにせずゲートを失敗させる。
- 使ってよいのは、main 側の故障に巻き込まれた場合だけである。PR自身の変更が原因の失敗、原因が特定できない失敗、修正PRが無い失敗には使わない（PR を直して緑にする。すでにマージ済みで、マスターが個別に裁可した場合は下記「マスター裁可の例外」）。宣言の妥当性（理由が事実か）は検分で確認する。根治として、`PR 軽量検査` は merge queue（`merge_group`）でも走るようにした（`docs/development/ci_required_check_paths_filter_trap.md` の「PR 軽量検査の merge queue 対応」）。

あわせて `pulls.get` の `changed_files` と `pulls.listFiles` で取得した件数が一致しなければ拒否する（listFilesの上限で一覧が欠けたままscopeを推定しない）。

### CMP-ID の数だけで不合格になった Task-List PR Gate の除外（CMP-261229-2235）

実装PRのマージ時点の **Task-List PR Gate** が、理由「Code PR must contain exactly one CMP-ID in its title or body; found N.」だけで failure になっていることがある。たとえば、マージの直前に本文へ別の CMP-ID を書き足したため、最後の起動が failure で終わり、そのままマージされた場合である。この failure は上の規則では永久に拒否され、検分・実機・探索が済んでいてもその戦役を完了にできない。そこで、証拠JSONが明示的に申告し、ゲートが機械照合できたときだけ、その failure を判定から除く（2026-12-29 マスター裁可「よい」）。

実例: 実装PR #6161（head `e26f93509e`、マージ 2026-12-22T23:34:52Z）の Task-List PR Gate は、19:07:36Z に success で完了した。本文の編集で 22:18:53Z に起動が cancelled になり、22:19:28Z に「found 2」の failure で完了した（check run 158088064421、公式 run 51184671279）。他の check はすべて success か skipped だった。

```json
"implementation": {
  "pr": 6161,
  "sha": "e26f93509ecc5d92a18baec50241ea017f52149f",
  "taskListGateBodyWaiver": {
    "checkRunId": 158088064421,
    "reason": "マージ直前に本文へ CMP-ID が2つ入り、最後の起動が CMP-ID の数だけで不合格になった"
  }
}
```

- 形（`validateEvidence` が検査）: オブジェクトで、`reason`（空でない文字列）と、`checkRunId`（旧方式の check run）か `statusId`（現行の commit status。CMP-261226-0135）の**どちらか1つ**（正の整数）だけを持つ。ほかのキーは拒否する。
- 照合（Task-List PR Gate が、申告のある実装PRについてだけ、公式 run と最新試行のジョブ、そのジョブの annotation を `actions.getWorkflowRun`・`actions.listJobsForWorkflowRun`（`filter: 'latest'`）・`checks.listAnnotations` で取得し、trusted validator の `verifyTaskListGateBodyWaiver` で照合する）。すべて満たさなければ例外にし、ゲートを失敗させる。
  1. 申告した記録が公式の Task-List PR Gate の failure である。
     - check run なら、名前が `Task-List PR Gate`、app が github-actions（`app.id` あり）、実装PRの head SHA、`completed`・`failure`、マージ前に完了。
     - status なら、作成者が `github-actions[bot]`（type `Bot`）、`failure`、マージ前に作成。
  2. 申告した記録が、`summarizeImplementationChecks` がマージ時点の最新として採る1件そのものである。check run なら同名の最新の完了、status なら同じ context の最新の作成。後に別の failure があれば除かない。
  3. 理由が CMP-ID の数だけである。check run は `output.summary` が `PR #<実装PR> の検査に失敗した。\n\n<理由>\n\n詳細: https://github.com/<repo>/actions/runs/<id>` の書式で、status は `description` が `不合格: <理由>` である。どちらも `<理由>` が「Code PR must contain exactly one CMP-ID in its title or body; found N.」（N は1以外）と**全文一致**する。output や description が無い・書式が違う・別PRの番号なら、判定できないので除かない。
  4. 実装PRの記録である。check run は `output.summary` の PR 番号が実装PRである。status の不合格の説明には PR 番号が無いので、同じ `target_url` の公式 `pending` の説明が `検査中: PR #<実装PR> の台帳登録・完了証拠を検査している` であることを求める。同じ head SHA から開き直した別PRの不合格は除かない。
  5. 申告した記録より前の公式ゲートの結果の最新が `success` である。対象は同じ head SHA の公式の check run と、公式の status の両方である。取り消し（`cancelled`・`error`）と、理由が CMP-ID の数だけの failure は飛ばす。同時刻に並んだものは、すべて success でなければ根拠にしない。前の結果が無い場合も拒否する。success は、実装PRの番号を含む合格の文言（check run の `output.summary` が `PR #<実装PR> の台帳登録・完了証拠の検査に合格した。` で始まる、status の `description` が `PR #<実装PR> の台帳登録・完了証拠の検査に合格した`）のときだけ根拠にする。同じ head SHA で開き直した別PRの合格では代えない。
     - 理由: ゲートは CMP-ID の数を、登録検査（base の台帳で `実装中` か）より前に判定して終わる。そのため、先に登録の不合格が出ていても、本文に CMP-ID を足す・消すだけで、最新の理由を CMP-ID の数に置き換えられる。前の結果が success であることを求めて、隠せないようにする。
  6. 詳細の run が公式である。
     - run は `.github/workflows/task-list-pr-gate.yml` の、`main` からの `workflow_run` で、`failure` で完了し、同一リポジトリで、記録の時刻を含む。
     - check run の `details_url` は、その run か、check run 自身の URL である。status は `target_url` がその run である。
     - 最新試行のジョブ `Task-List PR Gate (evaluate)` が `failure` で、検査ステップ（`Validate registration and completion evidence`）が `failure` である。
     - 記録を投稿したステップが成功し、その時間内に記録ができている。check run は `Start check run` と `Report check run`、status は `Report result status` である。
  7. 公式ジョブの理由が一致する。そのジョブの failure の annotation（`core.setFailed` の文言）が1件以上あり、すべて記録の理由と全文一致する。記録（check run の output・status の説明）は `checks: write`・`statuses: write` を持つ別の workflow でも書けるが、公式ジョブの annotation は書けない。そこで理由はここで確かめる。実例のジョブ 158087967352 には、同じ文言の failure の annotation がある。
- 同じ実装PRを指す証拠が1つの PR に複数あれば、申告のある最初の証拠で照合する。`validateEvidence` は、各証拠の申告した ID がゲートの照合結果（`implementations[pr].waivedTaskListGateFailure`）と一致することを求める。照合結果が無い申告や、ID が違う申告は受け付けない。
- 照合できた1件だけが `summarizeImplementationChecks` の `waivedTaskListGateFailure`（`{checkRunId}` か `{statusId}`）になり、その ID の failure だけを `waived-task-list-gate-body` に置き換える。`validateEvidence` がこの値を受け付けるのは、証拠JSONが `taskListGateBodyWaiver` を申告している場合だけである。他の check は今の規則のとおりで、success / skipped / neutral 以外が1つでもあれば拒否する。成功checkが別に1つ以上必要なことも変わらない。
- 対象を限る理由: CMP-ID の数の検査は、PR の題・本文の文字列だけを見る。題・本文はマージ後も編集でき、実装の中身・台帳・完了証拠の正しさとは関係しない。検査器は常に main の定義で、理由の文言は workflow の固定文字列なので、全文一致で機械的に見分けられる。
- 除かないもの:
  - 台帳の登録（`must be registered as 実装中`・`must appear exactly once`）・構造・完了証拠そのものの不合格。
  - 検査中の例外（`検査中に例外が起きた: …`）。
  - 理由が別の文言・余計な文が付いたもの。
  - マージ時点の最新でない記録、別 app・別名・別 head SHA の記録、マージ後の記録、別PRの記録。
  - 直前の公式の結果が success でない（別の理由の不合格・結果が無い）記録。
  - 公式 run・ジョブ・annotation と突き合わせられない記録。
  - 同名の status と check run の両方が failure で片方だけを申告した場合の、もう片方の failure。マージ時点で実行中で、マージ後に failure で終わった後続の起動。
  - 申告の無い failure、申告の ID が違うもの、`reason` が空の申告。
  - いずれも従来どおり拒否する。
- 残る危険:
  - CMP-ID の数で不合格になった起動は、その後の登録検査まで進んでいない。登録を確かめたのは、根拠にした前の success の起動（実例では 19:07:36Z）で、そのときの base の台帳である。その後に台帳の行が変わっていても見えない。申告の妥当性（本文の編集だけが原因で、登録・中身に問題が無いこと）は、`reason` とあわせて検分で確かめる。
  - 前の success そのものは、上の規則と同じく記録（check run・status）の結論だけで判断している。`checks: write` を持つ別の workflow が偽の success を足す危険は、既存の規則でも同じで、この例外で新たには増えない。
- 根治: 題・本文に CMP-ID を1つだけ書く規則は変えない。この例外は、すでにマージされた実装PRを完了にするための救済で、新しい PR では本文を直して緑にしてからマージする。

### マスター裁可の例外（`masterApprovedCheckWaivers`。CMP-261126-2156）

上の2つの例外に当たらない failure（たとえば PR 自身の変更が原因の failure）が実装PRのマージ時点の世代に残っていると、その戦役は永久に完了にできない。マスターがその failure を個別に裁可した場合に限り、証拠JSONに例外を記録し、ゲートが機械照合できた check run だけを判定から外す（2026-12-31 マスター裁可「例外の欄を足す」）。

使ってよい場面（すべてを満たすとき）:

- マスターが、その実装PRのその check について、個別に例外を裁可した。家老・足軽・殿の判断だけでは使わない。裁可の日付（JST）と、マスターの回答の文言をそのまま記録する。
- 原因は PR 自身の変更でもよい。ただし、実装PRのマージで main の同じ workflow の同名ジョブが failure になり（修正前の main の故障）、その原因を直す修正PRが実装PRのマージより後に main に入り、実装と修正の両方を含む main で同名ジョブが success に戻っている。修正が main に入っていない・main がまだ赤い場合には使わない（先に main を直す）。
- main 側の故障に巻き込まれただけなら、先に「main 側の故障に巻き込まれた失敗の許容」（`baseFailureWaivers`）を使う。理由が CMP-ID の数だけの Task-List PR Gate は「CMP-ID の数だけで不合格になった Task-List PR Gate の除外」（`taskListGateBodyWaiver`）を使う。

実例: 実装PR #4957（head `153e2d83bd`、マージ 2026-12-29T02:51:22Z）の Frontend — CI（run 52400131091）で、`Install`（失敗ステップ `Unit test (vitest)`）と集約の `Type check` が failure のままマージされた。#4957 が消した旧い代理ログインの仕組みを、main 側のテストがまだ参照していたためである。#4957 の merge commit `de7dac4de0` を含み修正を含まない main（`8cfa1de701`）の Frontend — CI の push run 52436315785 でも、`Install`（`useApi.errorClassification.spec.ts`）と `Type check` が failure だった。修正 #6614 が main のコミット `8555ecf00b` として入り、修正後の main の Frontend — CI run 52752589749（`5760ea5434`、push）が success に戻った。

```json
"implementation": {
  "pr": 4957,
  "sha": "153e2d83bddb1589cdf478bc7f9aeaf19da7a6b8",
  "masterApprovedCheckWaivers": [
    {
      "check": "Install",
      "checkRunId": 162086164358,
      "failedRunId": 52400131091,
      "failedRunUrl": "https://github.com/Mannschaft2026/mannschaft/actions/runs/52400131091",
      "reason": "#4957 が消した旧い代理ログインを main 側のテストがまだ参照していて、Unit test (vitest) が落ちた",
      "fixPr": 6614,
      "fixCommitSha": "8555ecf00ba1d838a6a475eed7ced045fb6aa153",
      "mainFailedRunId": 52436315785,
      "mainSuccessRunId": 52752589749,
      "approvedDate": "2026-12-31",
      "approvalQuote": "<マスターの回答の文言をそのまま>"
    }
  ]
}
```

（`Type check` も外すなら、`check`・`checkRunId`（162108700327）・`reason` を変えた要素をもう1つ足す。列挙しない check は外さない。）

- 形（`validateEvidence` が検査）: 1件以上の配列。各要素は次の11の欄をすべて持ち、ほかのキーは拒否する。
  - `check`: 外す check run の名前（空でない）。
  - `checkRunId`: 外す check run の ID（正の整数。GitHub Actions ではジョブ ID と同じ）。配列内で重複しない。
  - `failedRunId`・`failedRunUrl`: 失敗した run の ID（正の整数）と URL（`https://github.com/<repo>/actions/runs/<failedRunId>`。ID が一致する）。
  - `reason`: 理由（自由記述、空不可）。
  - `fixPr`・`fixCommitSha`: 修正PRの番号（正の整数）と、その修正が main に入ったコミット（merge commit。40桁の小文字16進）。
  - `mainFailedRunId`: 修正前の main で同じ check が failure だった run の ID（正の整数。実装PRの merge commit を含み、`fixCommitSha` を含まない main への push run）。
  - `mainSuccessRunId`: 修正後に同じ check が main で success になった run の ID（正の整数）。`failedRunId`・`mainFailedRunId`・`mainSuccessRunId` は互いに別の run である。
  - `approvedDate`: 裁可の日付（JST、`YYYY-MM-DD`、実在する日付）。
  - `approvalQuote`: 裁可の文言（マスターの回答の引用、空不可）。
- 照合（Task-List PR Gate が、申告のある実装PRについてだけ `actions.getWorkflowRun`・`actions.listJobsForWorkflowRun`（`filter: 'latest'`）・`pulls.get`・`repos.compareCommitsWithBasehead` で取得し、trusted validator の `verifyMasterApprovedCheckWaivers` で照合する。実装PRの merge commit（`pulls.get` の `merge_commit_sha`）を `implementationMergeSha` として渡す）。比較はすべて `base...head`（base が head の祖先か）の向きで問う。「含む」は `status` が `ahead` か `identical` で `behind_by` が0、「含まない」は `status` が `behind` か `diverged` で `behind_by` が正の整数のときだけとみなす。比較の応答が想定外の形（応答が無い・欄の欠落・`ahead` なのに `behind_by` が0でない等の矛盾）なら、含む・含まないのどちらにもみなさず不合格にする（「含まない」を「祖先でない」の否定で代えない）。取得の失敗（404・権限不足・APIエラー）や、1つでも満たさない条件があれば例外にし、ゲートを失敗させる。
  1. 外す check run: 実装PRの head SHA の check 一覧に `checkRunId` があり、名前が `check`、app が github-actions、`completed`・`failure`、マージ前に完了している。マージ時点の同名の最新の完了である（後に同名の別の結果があれば外さない）。check suite が失敗 run の `check_suite_id` と一致し、`details_url` が失敗 run のそのジョブ（`…/actions/runs/<failedRunId>/job/<checkRunId>`）か check run 自身の URL である。
  2. 失敗 run: `html_url` が `failedRunUrl`、同一リポジトリ・実装PRの head SHA・`completed`・`failure` で、作成（`created_at`）も最新試行の開始（`run_started_at`）も実装PRのマージ以前（マージ後の再実行なら拒否。`baseFailureWaivers` の 1. と同じ理由）。最新試行のジョブに、ID が `checkRunId`・名前が `check`・`failure` のジョブがある。
  3. 修正PR: 実装PR自身ではなく、同一リポジトリの `main` 向けで merged、`merged_at` が失敗 run の作成より後で、**実装PRのマージより後**、`merge_commit_sha` が `fixCommitSha`。
  4. 修正コミットが main に入っている: `fixCommitSha...main` の比較が `ahead` か `identical` で `behind_by` が0（`fixCommitSha` が main の祖先）。
  5. 修正前の main の故障: `mainFailedRunId` の run が、失敗 run と同じ workflow（`workflow_id` と `path`）、同一リポジトリ（head も同一リポジトリ）、`main` への `push`、`completed`・`failure`。`implementationMergeSha...<run の head SHA>` の比較で run の head が実装PRの merge commit を含み、`fixCommitSha...<run の head SHA>` の比較で修正コミットを**含まない**。最新試行に `check` と同名の `failure` のジョブがある。実装PRが main に入ってから修正までの間、main でも同じ check が落ちていたこと（修正が直した故障）を確かめる。
  6. 修正後の main の run: `mainSuccessRunId` の run が、5. と同じ条件（同じ workflow・同一リポジトリ・`main` への `push`・`completed`）で `success`、作成が修正PRのマージ以降。`fixCommitSha...<run の head SHA>` と `implementationMergeSha...<run の head SHA>` の比較で、run の head が修正コミットと**実装PRの merge commit の両方**を含む（実装を含まない main の緑で代えさせない）。最新試行に `check` と同名のジョブが1つ以上あり、そのすべてが `success`（`skipped` も不可）。
  7. 裁可の日付: `approvedDate` が、外す check run の完了日（JST）以降で、ゲートを実行した日（JST）以前。
- 照合できた要素だけが `summarizeImplementationChecks` の `masterApprovedCheckWaivers`（`{check, checkRunId}`）になり、名前と ID の両方が一致する `conclusion=failure` の check run だけを `waived-master-approved` に置き換える。同名でも別の check run の failure、`cancelled`・`timed_out` など、commit status の failure は置き換えない。列挙していない check の失敗は従来どおり拒否する。
- `validateEvidence` は `waived-master-approved` を、証拠JSONが `masterApprovedCheckWaivers` を申告している場合に限って受け付ける。申告した `{check, checkRunId}` の集合が、ゲートの照合結果（`implementations[pr].masterApprovedCheckWaivers`）と一致することも求める。同じ実装PRを指す証拠が複数あれば、申告のある最初の証拠で照合し、照合結果が無い申告や集合が違う申告は受け付けない。従来どおり成功checkが別に1つ以上必要である。
- 機械照合しないもの: 裁可が本当にあったか（`approvedDate`・`approvalQuote` が事実か）、`reason` が事実か、修正PRが本当にその失敗の原因を直したか。これらは検分で、マスターの回答の記録と突き合わせて確かめる。照合は「修正が main に入り、修正以降の main で同じ check が緑に戻った」ことまでを保証する。
- 根治: 実装PRは緑にしてからマージする規則は変えない。この例外は、すでに赤のままマージされた実装PRの戦役を、マスターの裁可のもとで完了にするための救済である。

### scope

scopeは `app` / `tooling` / `test-only` / `db-only` の4値（`db-only` は 2026-12-18 マスター裁可で新設。CMP-261218-1101）。実装PRの変更ファイルを1件ずつ次の順（先勝ち）で分類する。改名ファイルは `previous_filename` も同じ規則で分類する。

1. 不正path（文字列でない、filename欠落、`..` セグメント、`/` か `\` で始まる、`\` を含む、`path.posix.normalize` で変わる）→ app
2. `backend/src/main/resources/db/migration/` 配下の `*.sql`（`rollback/` などの下位ディレクトリを含む）→ migration。同じディレクトリでも SQL 以外のファイル、`db/` の他のディレクトリの SQL は app
3. `scripts/`、`backend/scripts/`（CI・シード用スクリプト）、`.github/`、`.claude/`、`docs/` または既知の開発規約ファイル（`backend/.claudecode.md` を含む） → tooling。ルートの `.gitattributes` は、PR の差分（`pulls.listFiles` の `patch`）で追加・削除・変更された属性行のパターンがすべて台帳パス（`docs/task-list.md`・`docs/task-list/` 配下）にだけ作用する場合に限り tooling（台帳の merge・eol 設定は実行時に関与しない）。ハンクから数えた追加・削除行数が `additions`・`deletions` と一致しない（`patch` が切り詰められた）場合や欠落も app。`.gitattributes` は一般のパス分類（`docs/` 等）より先に判定し、ルート以外（`docs/.gitattributes` など任意階層・改名前パス）は常に app。それ以外の `.gitattributes` の変更（アプリ素材に作用する属性、`backend/.gitattributes` などの階層違い、差分を取得できない場合を含む）は従来どおり app。`.gitignore` も従来どおり app
4. 次のいずれか（大文字小文字を区別）→ test
   - `backend/src/test/` 配下
   - `frontend/tests/` 配下
   - `frontend/{app,server,scripts,eslint-rules}/` 配下の `*.spec.ts` / `*.test.ts` / `*.spec.mjs` / `*.test.mjs`（同居spec）
5. その他 → app

appが1件でもあれば `app`。migrationが1件でもあれば、ほかが `backend/src/test/` 配下のテストと `docs/` 配下（ER 図 `docs/architecture/er/` を含む。API 契約の `docs/openapi.json` は除く）だけのとき `db-only`、それ以外（`scripts/`・`.github/`・`.claude/` などの tooling、FE のテスト、`docs/openapi.json` が混じる）は `app`。migrationが無ければ、testが1件でもあれば `test-only`、それ以外は `tooling`（db-only の追加でこの判定は変わらない）。Java の main コード・FE・設定（`application*.yml` 等）は分類 5 で app になるので、migration と同居すれば `app` のまま。テスト設定（`vitest.config.ts`、`playwright*.config.ts`、`package.json`、`build.gradle`）はテストの実行範囲や合否を変えうるため app のまま扱う。ArchUnitのfreezeストアなどテスト側の基準を緩める変更が test-only に入りうる点は、自動判定では区別できないためreviewで確認する。

申告scopeは推定scopeと一致するか、より厳しい `app` であれば認める。`app` は実機検証と探索がどちらも `passed` でなければ完了できない。reviewは常に`passed`必須。`not-applicable`には理由が必要で、reviewには使えない。realの`not-applicable`は、scopeが `tooling` か `test-only` で、かつstageの `scope` が証拠の `scope` と一致する場合だけ使える。exploratoryの`not-applicable`は、scopeが `tooling` / `test-only` / `db-only` で、かつstageの `scope` が証拠の `scope` と一致する場合だけ使える。`db-only` のrealは `passed` 必須で、証跡は実 MySQL に migration を適用した記録（適用した版、`flyway_schema_history` の該当行、スキーマを確かめたクエリとその結果）を置いたリポジトリ内ファイルへのパスとする（GitHub URL だけでは適用を示せないため拒否する）。`db-only` のexploratoryは理由付きの `not-applicable`（画面・APIに触れないため）か `passed`。review など他の扱いは app と同じ。db-only の導入前に記録された完了証拠（migration だけの PR を `app` で締めたもの）には遡及適用しない（申告 `app` は推定 `db-only` より厳しいので、そのまま通る）。成功stageにはGitHub URLまたは存在するリポジトリ内ファイルの参照が必要。

test-onlyの例:

```json
{
  "schemaVersion": 1,
  "cmpId": "CMP-261013-0000",
  "scope": "test-only",
  "implementation": { "pr": 3841, "sha": "40桁の実装PR head SHA" },
  "acceptanceCriteria": [
    {
      "id": "AC-1",
      "description": "受け入れ条件",
      "tests": [{ "name": "対象テスト名", "evidence": "backend/src/test/.../FeatureScopeContractIT.java" }]
    }
  ],
  "ci": [{ "runId": 123456789 }],
  "stages": {
    "review": { "status": "passed", "evidence": "https://github.com/OWNER/REPO/pull/3841" },
    "real": { "status": "not-applicable", "scope": "test-only", "reason": "テストコードだけの変更で画面・APIの挙動を変えない" },
    "exploratory": { "status": "not-applicable", "scope": "test-only", "reason": "テストコードだけの変更で導線を変えない" }
  },
  "regressions": []
}
```

db-onlyの例（画面・APIに触れない migration と、そのテスト・ER 図だけの PR）:

```json
{
  "schemaVersion": 1,
  "cmpId": "CMP-260924-0012",
  "scope": "db-only",
  "implementation": { "pr": 4540, "sha": "40桁の実装PR head SHA" },
  "acceptanceCriteria": [
    {
      "id": "AC-1",
      "description": "受け入れ条件",
      "tests": [{ "name": "対象テスト名", "evidence": "backend/src/test/.../ArchiveTableColumnParityTest.java" }]
    }
  ],
  "ci": [{ "runId": 123456789 }],
  "stages": {
    "review": { "status": "passed", "evidence": "https://github.com/OWNER/REPO/pull/4540" },
    "real": { "status": "passed", "evidence": "docs/evidence/CMP-260924-0012/mysql-migration-applied.md" },
    "exploratory": { "status": "not-applicable", "scope": "db-only", "reason": "画面・API に触れない DB だけの変更で、探索する導線が無い" }
  },
  "regressions": []
}
```

real の証跡ファイル（上の例の `docs/evidence/CMP-260924-0012/mysql-migration-applied.md`）には、少なくとも次を書く。

- 適用先（開発用 MySQL のコンテナ名・ポートなど）と確認日時
- 適用した版と、`SELECT installed_rank, version, description, success FROM flyway_schema_history WHERE version = '…'` の結果（`success = 1`）
- スキーマを確かめたクエリ（例: `information_schema.COLUMNS` で対象表の列を本体と比べる）とその結果

証拠参照は `https://github.com/<同一owner>/<同一repo>/...` または相対リポジトリファイルとする。絶対パス、別リポジトリURL、`..`を含むパスは拒否する。リポジトリは `kenta-0420/mannschaft` から `Mannschaft2026/mannschaft` へ移管されたため、同一リポジトリの判定は現在名と旧名を同一とみなし（旧名の一覧は `scripts/completion-evidence.mjs` の `REPOSITORY_FORMER_NAMES` の1か所）、大文字小文字は区別しない。回帰を修正した場合は `regressions` に説明、テスト名、red/green両方の証拠を記録する。該当する回帰が無い場合は空配列でよい。

過去の完了行は移動や注記の編集ができるが、行そのもの、既存の証拠JSON、証拠リンクを削除・差替えできない。証拠JSONを編集するPRでは、その完了行の証拠全体を再検査する。

### mainの前進とPR自身の変更の区別

workflowは固定したbase SHA・head SHAの比較APIから共通祖先SHAを取得し、3時点の台帳をデータとして読む。mainでのみ追加された完了行・完了状態・証拠リンクは、headの行内容が共通祖先と同一（両方に行が無い場合を含む）で、参照する証拠JSONにもPR自身の変更が無い場合に限り、PRによる削除と判定しない。行の位置だけの違いは内容の変更に含めない。

head側でも行を変更した場合はこの免除を適用せず、mainの過去完了行・リンクの保護を維持する。行が共通祖先から無変更でも、PRによる証拠JSONの変更・削除・改名があれば免除しない。改名は旧pathも検査する。PR自身の新規完了化・証拠リンク追加は共通祖先から検出し、mainも独立に完了化済みの場合でも検査する。比較APIの失敗、共通祖先SHAの不正、台帳の取得失敗は拒否する。現在PRの変更ファイル一覧も `changed_files` の非負整数と取得件数の一致を要求し、欠測・不正・一覧不足からJSON操作を見逃さない。

この判定は `ready_for_review`・`edited`・`synchronize` で共通であり、実行するvalidatorは引き続きtrusted baseのものだけである。ローカルCLIの明示的な `--base` / `--head` 比較は従来どおり指定した2時点を比較する。CLIの `git show` 読取は台帳・証拠JSON・参照ファイルそれぞれに有限の16 MiB上限を設ける。head の参照先の存在確認に使う `git show` は、同一のパス文字列ごとに一度だけ実行する。読み取れない参照先は従来どおり欠落として扱う。証拠JSON本体の読み取りは別に行う。

## 検証限界

GitHub API照合はPRのmerge状態、head SHA、GitHubが返すマージ時点のcheck/statusとCI runの状態を確認する。これはbranch protectionに設定された必須check名そのものを読み取って完全一致を証明するものではない。JSONに書かれたACや証拠参照が真実であること、テストが説明どおりの契約を検査すること、実機操作や探索が実際に行われたことまでは証明しない。申告された内容の妥当性は検分と実機証跡を確認する担当者が判断する。ローカルCLI (`node scripts/completion-evidence.mjs --base <ref> --head <ref>`) はgit上の台帳・JSON構造と参照ファイルを確認するが、GitHub API上のPR/CI状態は検証しないと明示する。

## 実行

```sh
node --test scripts/completion-evidence.test.mjs
node scripts/completion-evidence.mjs --base origin/main --head HEAD
```
