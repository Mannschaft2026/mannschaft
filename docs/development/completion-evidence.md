# 完了証拠ゲート

台帳の行の状態を新たに「完了」へ変えるPRは、同じPRで `docs/evidence/<CMP-ID>.json` を追加し、証拠列へ `[完了証拠](evidence/<CMP-ID>.json)` の形でリンクする。リンク先は台帳ファイルからの相対pathである（台帳の新配置の月別・legacy ファイル `docs/task-list/*.md` からは `[完了証拠](../evidence/<CMP-ID>.json)`。検査器は `evidence/X` と `../evidence/X` を同じ証拠として扱い、配置の移行を証拠の差し替えとは判定しない）。台帳の行は月別ファイルを直接編集せず、変更申告で変える（CMP-261124-1222 ④）。完了への遷移は `node scripts/task-list-ledger.mjs update <CMP-ID> --set 状態=完了 --set 証拠="[完了証拠](../evidence/<CMP-ID>.json)"` で update 申告（`docs/task-list/changes/`）を作り、同じ PR に証拠 JSON を入れる。Task-List PR Gate は申告を適用した実効台帳（古い枝の PR は最新 base の月別＋base の申告＋PR が足した申告の仮想 head）で完了遷移を選び、完了 update 申告は証拠 JSON が無ければ赤・あれば検証する。台帳 bot の畳み込み PR（申告を月別ファイルへ反映して消す）は実効台帳が変わらないので証拠の選定は0件。索引 `docs/task-list.md` には CMP 行を置かない。台帳は従来どおり7列で、セル内の `|` は `\|` にする。

台帳の配置（CMP-261124-1222）: 旧配置は `docs/task-list.md` 1ファイル、新配置は索引 `docs/task-list.md`（前置きのみ）＋ `docs/task-list/YYYY-MM.md`（ID `CMP-YYMMDD-HHMM` の YYMM の月）＋ `docs/task-list/legacy.md`（旧形式 ID）。`docs/task-list/` に `YYYY-MM.md` か `legacy.md` があれば新配置と判定する。読む側（Task-List PR Gate・merge_group 検査・完了証拠 CLI・台帳衝突の自動修復・Java 番人・β棚卸し）はすべて共通の読み取り（`scripts/task-list-ledger.mjs` の `readLedger`、Java は `TaskListLedger`）で両配置を同じ行集合として読み、base・head・分岐点の配置が異なっていても判定は変わらない。取得失敗は空とみなさず、行0件は赤にする。

PR 側の Task-List PR Gate は2段構成である（CMP-261203-1110。GitHub が public リポジトリでの `pull_request_target` を既定で止め、2026-12-02T23:22Z 以降 startup_failure になったため作り直した）。受付 `.github/workflows/task-list-pr-gate-trigger.yml`（name `Task-List PR Gate (trigger)`、`on: pull_request`、`permissions: {}`、checkout もコード実行もしない）が合図を出し、その完了を `.github/workflows/task-list-pr-gate.yml` が `on: workflow_run` で受ける。`workflow_run` は常に既定ブランチ（main）の workflow 定義で動き、validatorは main（`github.sha`）からcheckoutしたtrusted版だけを実行する。対象 PR は `workflow_run.pull_requests`（fork の PR では空）→ `head_sha` に関連付いた PR → head ブランチの open PR の順で特定し、`pulls.get` で取り直した最新の PR（題名・本文・base・head）で判定する。PR の現在の head が `workflow_run.head_sha` と違えば古い起動なので何もしない。結果は checks API で PR の head に `Task-List PR Gate` のチェックランとして報告する（開始時 `in_progress`、終了時 `success` / `failure` と要約。PR の特定・checkout・検査中の例外も `failure` として報告し、取り消された起動は `cancelled` で閉じて `in_progress` を残さない）。必須チェックは integration_id 15368（GitHub Actions）なので `GITHUB_TOKEN` で作ったチェックランで満たせる。ジョブ自身の名前は `Task-List PR Gate (evaluate)` で、そのチェックランは main の SHA に付く（必須チェック名と重ねない）。チェックラン名と作成元の app（github-actions）は従来と同じなので、下記の実装PRのcheck集計（`summarizeImplementationChecks`）と legacy backfill の「既存の `Task-List PR Gate` の success」判定は変わらない。PR の head に付く受付のジョブ `Task-List PR Gate trigger` は合図だけで必ず success になり、集計に加わっても結果を変えない。PR headから取得するのは台帳とJSONなどのデータだけで、PR由来のソースをcheckout・import・実行しない。証拠JSONだけのdocs PRはコード登録対象から除外する一方、完了遷移と証拠変更は検査する。validatorがbaseにまだ無い初回導入PRはbootstrapとして登録検査だけ行い、このPRがmainへ入った後に完了証拠検査が有効になる。mainからvalidatorを削除・改名するPRはTask-List PR Gateが`pulls.listFiles`の`removed` / `previous_filename`で拒否し、bootstrap経由で検査を無効化できないようにする。

### merge queue（`merge_group`）経路

PR 側ゲート（受付の `pull_request` → `workflow_run`）は `merge_group` で発火しないため、merge queue 用に別 workflow `.github/workflows/task-list-pr-gate-merge-group.yml`（`on: merge_group` の `checks_requested` のみ）を置き、同名ジョブ `Task-List PR Gate` を報告させる。PR 側の `task-list-pr-gate.yml` には `merge_group` を入れない。同一 workflow 内でジョブ単位の `if` で分けると skipped の同名チェックが PR 側にも報告され、必須チェックの判定に混ざるためである。

- PR 側（受付の `pull_request` → `workflow_run`。CMP-261203-1110 より前は `pull_request_target`）: CMP-ID 登録・完了証拠の検査。判定ロジック・権限は不変で、checkout は main（`github.sha`）の検査器だけ。
- merge_group 側: PR 本文検査・完了証拠検査は各 PR の PR 側ゲートで済んでいるため行わない。合成コミット（`merge_group.head_sha`）の台帳（`docs/task-list.md`、新配置では `docs/task-list/*.md` も横断）の構造だけを `scripts/task-list-structure-check.mjs` で検査する。新配置のときだけ配置違反（ID の月以外のファイル・旧形式 ID が legacy 以外・legacy に新形式・ファイル名が YYYY-MM.md / legacy.md 以外・索引に CMP 行）もファイル名付きで fail にする。CMP-ID（新旧両形式）の重複、列数≠7、未完行の状態セル先頭の優先度 `P1`〜`P5` 欠落、ファイル不在・空・CMP 行0件・緩い走査と厳密抽出の件数不一致はいずれも理由を出力して fail にする。判定規則は Java 番人 `TaskListCmpIdDuplicateGuardTest` の移植で、行終端（LF・CRLF・CR・NEL・U+2028・U+2029）や空白・trim の扱いも Java に合わせている。規則を変えるときは両方と共有 fixture `scripts/fixtures/task-list-ledger-cases.json`（Node・Java の両方が読む）を同時に直す。
- 検査器は確定した main の先端（`merge_group.base_ref`）からワークスペース直下へ checkout したものだけを実行し（`base_sha` は queue で先行する未マージのエントリを含みうる合成コミットなので検査器の取得元にしない。CMP-261124-1222 ④）、`base_sha`・`head_sha` からは台帳（索引と `docs/task-list/`）だけを sparse checkout で別ディレクトリ（`.merge-group-base/`・`.merge-group-head/`）へ取得する。キュー内の PR が改変した検査器で自己承認することはできない。main に検査器が無い場合は合格にせず fail する（本 workflow を入れた PR が main に入るまでは merge queue を有効化しないこと）。権限は `contents: read` のみ、`persist-credentials: false`。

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

実装PRの `head.sha` を記録する。完了状態を記録する台帳更新PR自身のSHAは使わない。GitHub APIで同一リポジトリの実装PRがmerge済みで、PR head SHAがJSONと一致すること、マージ時点の世代のcheck/status（マージ時点で実行中だったcheckは最終結果。下記「checkの世代規則」）に失敗・未完了がなく少なくとも成功checkを含むことを検査する。GitHubが明示する `skipped` / `neutral` は許容する。`ci[].runId` は各runが同一リポジトリ・実装head SHA・`conclusion=success` であることを個別に照合する。404、権限不足、APIエラーは成功扱いにしない。通常のコードPRでは過去の全証拠JSONを取得せず、新規完了と今回変更された完了証拠だけを取得する。

### checkの世代規則

check runとcommit statusはhead SHA単位でしか取得できず、`check_run.pull_requests` はopenのPRしか返さないため、PR番号では絞れない。マージ後に同じhead SHAから別PRが開かれると、その別PRのcheck（例: 重複PRのTask-List PR Gateのfailure）が同じSHAに積まれる。そこでworkflowは `checks.listForRef` を `filter: 'all'` と `github.paginate` で全件取得し、実装PRの `merged_at` とともに `summarizeImplementationChecks` へ渡す。規則は次のとおり。

- `mergedAt` が欠落・不正なら拒否する。
- check runは `completed_at <= mergedAt` のものから、名前ごとに最新の1件（`completed_at` 降順、同時刻なら `id` 降順）を採る。
- マージ時点で実行中だったcheck（`started_at <= mergedAt` で、未完了またはマージ後に完了）は、実装PRの世代のcheckとして最終結果で判定する（CMP-261204-1619）。merge queue では、PR自身のcheck（PR 軽量検査・Install・Smoke E2E など）が完了する前に `merge_group` のCIだけでマージされうるためである（実例: #5255 は 01:44:42Z にマージされ、PR自身のcheckは 01:46〜02:20 に success で完了した）。
  - 完了済みなら、その `conclusion` を判定に加える。success / skipped / neutral 以外（failure・cancelled・timed_out など）なら拒否される。
  - 未完了なら拒否する。完了後にゲートを再実行すれば最終結果で判定される。
  - 同じ名前でマージ前に完了したcheck（最新の1件）とマージ時点で実行中だったcheckがあれば、両方の結果を判定に加え、どれかが失敗なら拒否する。
  - `started_at` が無く `completed_at <= mergedAt` でもないcheckは、世代を判定できないため拒否する。
- マージ後に開始したcheckは無視する（同じhead SHAから後で開かれた別PRのcheckを除くため。マージ前にfailure、マージ後に開始した再実行でsuccessなら、failureが採られて拒否される）。
- `merge_group` のCI成功を実装PRの証拠に代えることはしない。merge_group のrunは合成コミット（`gh-readonly-queue/...`）に付き、実装PRとの対応はブランチ名の慣習でしか取れず、キュー内の先行PRも含みうるため、APIで確実に対応づけられない。
- commit statusは `created_at <= mergedAt` のものだけを使い、contextごとに最新を採る。
- 候補が0件なら拒否する。

あわせて `pulls.get` の `changed_files` と `pulls.listFiles` で取得した件数が一致しなければ拒否する（listFilesの上限で一覧が欠けたままscopeを推定しない）。

### scope

scopeは `app` / `tooling` / `test-only` の3値。実装PRの変更ファイルを1件ずつ次の順（先勝ち）で分類する。改名ファイルは `previous_filename` も同じ規則で分類する。

1. 不正path（文字列でない、filename欠落、`..` セグメント、`/` か `\` で始まる、`\` を含む、`path.posix.normalize` で変わる）→ app
2. `scripts/`、`backend/scripts/`（CI・シード用スクリプト）、`.github/`、`.claude/`、`docs/` または既知の開発規約ファイル（`backend/.claudecode.md` を含む） → tooling。ルートの `.gitattributes` は、PR の差分（`pulls.listFiles` の `patch`）で追加・削除・変更された属性行のパターンがすべて台帳パス（`docs/task-list.md`・`docs/task-list/` 配下）にだけ作用する場合に限り tooling（台帳の merge・eol 設定は実行時に関与しない）。ハンクから数えた追加・削除行数が `additions`・`deletions` と一致しない（`patch` が切り詰められた）場合や欠落も app。`.gitattributes` は一般のパス分類（`docs/` 等）より先に判定し、ルート以外（`docs/.gitattributes` など任意階層・改名前パス）は常に app。それ以外の `.gitattributes` の変更（アプリ素材に作用する属性、`backend/.gitattributes` などの階層違い、差分を取得できない場合を含む）は従来どおり app。`.gitignore` も従来どおり app
3. 次のいずれか（大文字小文字を区別）→ test
   - `backend/src/test/` 配下
   - `frontend/tests/` 配下
   - `frontend/{app,server,scripts,eslint-rules}/` 配下の `*.spec.ts` / `*.test.ts` / `*.spec.mjs` / `*.test.mjs`（同居spec）
4. その他 → app

appが1件でもあれば `app`、無くてtestが1件でもあれば `test-only`、それ以外は `tooling`。テスト設定（`vitest.config.ts`、`playwright*.config.ts`、`package.json`、`build.gradle`）はテストの実行範囲や合否を変えうるため app のまま扱う。ArchUnitのfreezeストアなどテスト側の基準を緩める変更が test-only に入りうる点は、自動判定では区別できないためreviewで確認する。

申告scopeは推定scopeと一致するか、より厳しい `app` であれば認める。`app` は実機検証と探索がどちらも `passed` でなければ完了できない。reviewは常に`passed`必須。`not-applicable`には理由が必要で、reviewには使えない。real/exploratoryの`not-applicable`は、scopeが `tooling` か `test-only` で、かつstageの `scope` が証拠の `scope` と一致する場合だけ使える。成功stageにはGitHub URLまたは存在するリポジトリ内ファイルの参照が必要。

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

証拠参照は `https://github.com/<同一owner>/<同一repo>/...` または相対リポジトリファイルとする。絶対パス、別リポジトリURL、`..`を含むパスは拒否する。リポジトリは `kenta-0420/mannschaft` から `Mannschaft2026/mannschaft` へ移管されたため、同一リポジトリの判定は現在名と旧名を同一とみなし（旧名の一覧は `scripts/completion-evidence.mjs` の `REPOSITORY_FORMER_NAMES` の1か所）、大文字小文字は区別しない。回帰を修正した場合は `regressions` に説明、テスト名、red/green両方の証拠を記録する。該当する回帰が無い場合は空配列でよい。

過去の完了行は移動や注記の編集ができるが、行そのもの、既存の証拠JSON、証拠リンクを削除・差替えできない。証拠JSONを編集するPRでは、その完了行の証拠全体を再検査する。

### mainの前進とPR自身の変更の区別

workflowは固定したbase SHA・head SHAの比較APIから共通祖先SHAを取得し、3時点の台帳をデータとして読む。mainでのみ追加された完了行・完了状態・証拠リンクは、headの行内容が共通祖先と同一（両方に行が無い場合を含む）で、参照する証拠JSONにもPR自身の変更が無い場合に限り、PRによる削除と判定しない。行の位置だけの違いは内容の変更に含めない。

head側でも行を変更した場合はこの免除を適用せず、mainの過去完了行・リンクの保護を維持する。行が共通祖先から無変更でも、PRによる証拠JSONの変更・削除・改名があれば免除しない。改名は旧pathも検査する。PR自身の新規完了化・証拠リンク追加は共通祖先から検出し、mainも独立に完了化済みの場合でも検査する。比較APIの失敗、共通祖先SHAの不正、台帳の取得失敗は拒否する。現在PRの変更ファイル一覧も `changed_files` の非負整数と取得件数の一致を要求し、欠測・不正・一覧不足からJSON操作を見逃さない。

この判定は `ready_for_review`・`edited`・`synchronize` で共通であり、実行するvalidatorは引き続きtrusted baseのものだけである。ローカルCLIの明示的な `--base` / `--head` 比較は従来どおり指定した2時点を比較する。CLIの `git show` 読取は台帳・証拠JSON・参照ファイルそれぞれに有限の16 MiB上限を設ける。

## 検証限界

GitHub API照合はPRのmerge状態、head SHA、GitHubが返すマージ時点のcheck/statusとCI runの状態を確認する。これはbranch protectionに設定された必須check名そのものを読み取って完全一致を証明するものではない。JSONに書かれたACや証拠参照が真実であること、テストが説明どおりの契約を検査すること、実機操作や探索が実際に行われたことまでは証明しない。申告された内容の妥当性は検分と実機証跡を確認する担当者が判断する。ローカルCLI (`node scripts/completion-evidence.mjs --base <ref> --head <ref>`) はgit上の台帳・JSON構造と参照ファイルを確認するが、GitHub API上のPR/CI状態は検証しないと明示する。

## 実行

```sh
node --test scripts/completion-evidence.test.mjs
node scripts/completion-evidence.mjs --base origin/main --head HEAD
```
