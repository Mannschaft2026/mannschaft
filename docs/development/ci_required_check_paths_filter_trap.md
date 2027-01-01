# CI の罠: required status check × `on.pull_request.paths` は永久 pending を生む

**対象**: `.github/workflows/*.yml` を書く / 直す全員
**初出**: 2026-07-28（PR #2484 が BLOCKED になった事故の根治にあたり整理）

---

## 結論（先に守るべきルール）

> **main の Ruleset に required status check として登録されている workflow に、
> `on.pull_request.paths` フィルタを付けてはならない。**
>
> 実行対象の絞り込みは **「全 PR で起動 → ステップの `if:` で重い処理を skip」** で行う。

---

## なぜ罠になるのか

GitHub の required status check は **「その名前の結果が報告されるまで待つ」** 仕様である。
一方 `on.pull_request.paths` は **「workflow をそもそも起動しない」** フィルタで、
起動しなかった workflow は success も failure も報告しない。

この 2 つが噛み合うと:

```
paths に当たらない PR
  → workflow が起動しない
  → 「OpenAPI Drift Check」という名前の check-run が 1 件も生成されない
  → required check が永久 pending
  → 他の全チェックが緑でも mergeStateStatus = BLOCKED
```

となり、**マージ不能になる**。しかも PR 画面上は「pending のチェックがある」としか出ず、
`Failed 0 / 全緑` に見えるため原因の特定が難しい。

### 実例: PR #2484

- 12 チェック全緑・Failed 0 なのに `mergeStateStatus=BLOCKED`
- `gh api repos/<owner>/<repo>/commits/<sha>/check-runs` に
  **`OpenAPI Drift Check` の check-run が一件も存在しなかった**
- 変更ファイルは `common/GlobalExceptionHandler.java` / `auth/service/*.java` /
  `frontend/**` / `docs/**` で、`paths` の 6 パターンいずれにも当たらなかった
- やむなく `--admin` で越える運用事故になった

影響範囲は広い。**Service / Repository / Entity / common だけ触る BE の PR、
FE だけの PR、ドキュメントだけの PR がすべて足止め**される。

---

## 正しい形（本リポジトリの定石）

`.github/workflows/backend-ci.yml` が 2026-05-25 に同じ理由で全 PR トリガー化しており、
`.github/workflows/openapi-drift-check.yml` も 2026-07-28 にこの形へ揃えた。

1. **`on.pull_request` から `paths:` を削除**し、必ず起動させる
2. **ジョブ名 / チェック名は絶対に変えない**
   （Ruleset の required 登録名と一致しなくなると、今度は全 PR が恒久ブロックされる）
3. **ジョブに `if:` は付けない**
   ジョブごと skip すると「skipped な required check を Ruleset がどう扱うか」という
   曖昧な挙動に依存してしまう。**常に走って常に success を報告する**形にする
4. 代わりに **判定ステップを先頭に置き、各ステップに `if:` を付ける**
5. 無関係な PR では「関連変更が無いため skip した」旨を echo するステップだけ走って緑で終わる

### 判定ステップの書き方（`backend-ci.yml` / `openapi-drift-check.yml` 共通の流儀）

```yaml
- name: Checkout source
  uses: actions/checkout@v4
  with:
    fetch-depth: 0          # 差分を取るため必須

- name: 関連変更パス検出
  id: changes
  working-directory: ${{ github.workspace }}   # defaults.run が別ディレクトリの場合は必須
  run: |
    set -e
    if [ "${{ github.event_name }}" != "pull_request" ]; then
      # workflow_dispatch 等は PR コンテキストが無いので安全側（実行する）へ倒す
      echo "xxx_changed=true" >> "$GITHUB_OUTPUT"
      exit 0
    fi
    BASE_SHA="${{ github.event.pull_request.base.sha }}"
    HEAD_SHA="${{ github.event.pull_request.head.sha }}"
    # 3 ドット（merge-base...head）= PR が実際に加えた純変更のみ。
    # 2 ドットだと base が分岐後に進めた変更まで拾い、無関係 PR でも重い処理が走る。
    CHANGED=$(git diff --name-only "${BASE_SHA}...${HEAD_SHA}")
    if echo "${CHANGED}" | grep -E '<パターン>' > /dev/null; then
      echo "xxx_changed=true"  >> "$GITHUB_OUTPUT"
    else
      echo "xxx_changed=false" >> "$GITHUB_OUTPUT"
    fi
```

### ER 図・OpenAPI の取得範囲

両ドリフト検査は `fetch-depth: 0` で共通祖先を含む履歴を残し、`actions/checkout@v4` の
`sparse-checkout`（非 cone、取得時のフィルタは `blob:none`）で最初は `.github/scripts/` と、
OpenAPI 検査では `docs/openapi.json` も展開する。変更一覧は作業ツリーの外も含むコミット間の
3 点比較で求める。operationId は従来どおり毎回照合し、比較元の JSON が異なる場合は
`git show` で対象の blob を取得する。比較元を取得できなければ失敗させる。

関連変更あり・判定不能・常時全件照合のイベントでは、Gradle の準備前に
`git sparse-checkout disable` で全ファイルを復元する。展開前とスキップ時のシェルは
`backend/` がないため `github.workspace` で実行する。

### 落とし穴

| # | 罠 | 対処 |
|---|---|---|
| 1 | `defaults.run.working-directory` が `./backend` 等になっていると、判定ステップの `git diff` がそのディレクトリ基準になり誤判定する | 判定ステップに `working-directory: ${{ github.workspace }}` を明示 |
| 2 | `fetch-depth` 既定（=1）だと base...head 差分が取れない | `fetch-depth: 0` |
| 3 | 2 ドット差分は base 側の進行分まで拾う | 必ず 3 ドット（`BASE...HEAD`） |
| 4 | 重量ステップに `if:` を付け忘れる | 30 分級のステップ（`generateOpenApiDocs` 等）は必ず条件付きに。ここがコスト設計の要 |
| 5 | glob の `**` を正規表現に落とすとき `.*/` にすると 0 セグメントを取りこぼす | `(.*/)?` を使う（例: `backend/src/main/java/(.*/)?controller/`） |

---

## 現状の required status checks（main Ruleset）

| チェック名 | 定義元 | 形 |
|---|---|---|
| `Compile & Test` | `.github/workflows/backend-ci.yml`（集約ゲートジョブ `gate`） | 全 PR・全 merge group 起動 + detect ジョブ + shard skip |
| `OpenAPI Drift Check` | `.github/workflows/openapi-drift-check.yml`（ジョブ `drift-check`） | 全 PR・全 merge group 起動 + ステップ `if` skip |
| `ER Diagram Drift Check` | `.github/workflows/er-diagram-drift-check.yml`（ジョブ `drift-check`） | 全 PR・全 merge group・main push 起動 + ステップ `if` skip |
| `Secret Scan (gitleaks)` | `.github/workflows/pr-light-checks.yml`（ジョブ `secret-scan`） | 全 PR・全 merge group 起動（paths フィルタ・job-level `if` 無し）。PR 差分は PR の base..head、merge group は `merge_group.base_sha..head_sha` を走査。2026-12-16 マスター裁可で必須化（#5721 が赤のまま main に入った事故の再発防止） |
| `Task-List PR Gate` | PR: `.github/workflows/task-list-pr-gate.yml`（`workflow_run`。受付は `task-list-pr-gate-trigger.yml`）／merge queue: `task-list-pr-gate-merge-group.yml` | 台帳ゲート。PR 側はジョブではなく commit status で PR の head に報告する（context `Task-List PR Gate`。CMP-261226-0135。それより前は checks API のチェックラン）。`check-runs` の一覧には出ないので、`gh api repos/{owner}/{repo}/commits/<sha>/status` を見る。merge queue 側はジョブ。改名するときは、スクリプト内の context 名と `scripts/completion-evidence.mjs` の名前も直す |

**この 5 つのジョブ名 / workflow 名は Ruleset 登録名と結び付いている。改名は全 PR の恒久ブロックを意味する。**
どうしても改名する場合は、先に Ruleset 側の required 登録を新名で追加してから workflow を変えること。
（2026-11-21 時点で `gh api repos/{owner}/{repo}/rules/branches/main` の required_status_checks を実測して更新。2026-12-16 に `Secret Scan (gitleaks)` を追加し5本）

---

## merge queue（merge_group）対応の注意（CMP-261121-1114）

GitHub merge queue を使うと、queue に入った PR ごとに「対象ブランチの先端 + queue の先行エントリ + 自エントリ」を
積んだ一時 commit（ref は `gh-readonly-queue/main/pr-N-<sha>`）が作られ、その commit に対して必須チェックが
要求される。**`on: merge_group` を持たない workflow の必須チェックは queue で永久 pending になり、queue が止まる**
（paths フィルタの罠と同じ構造）。必須チェック3本（`Compile & Test` / `OpenAPI Drift Check` / `ER Diagram Drift Check`）は
次の形で対応済み。

| # | 注意点 | 対処 |
|---|---|---|
| 1 | `on:` に `merge_group` が無いとチェックが報告されない | `merge_group: { types: [checks_requested] }` を追加。ジョブ名・required ジョブの `if: always()`（または job-level `if` 無し）は PR と同じに保つ |
| 2 | `concurrency.group` を `github.event.pull_request.number` だけで作ると、merge_group / workflow_dispatch では空文字になり全 run が同じ group に入って互いをキャンセルする | `${{ github.event.pull_request.number \|\| github.ref }}` でフォールバックする（merge_group の ref はエントリごとに一意） |
| 3 | merge_group には `pull_request.base.sha` / `head.sha` が無い。旧来の「pull_request 以外はフル実行」分岐のままだと queue で毎回フル実行になる | `github.event.merge_group.base_sha...head_sha` で差分を取る。`base_sha` は queue で先行するエントリの合成コミット（先頭なら対象ブランチ先端）を指すので、この差分は **このエントリ自身の差分** になる（先行エントリの変更は含まない）。先行エントリは各自の merge group で検証済みで、先行が落ちればキューが後続を再構築して検証し直すため、自身の差分だけで判定してよい |
| 4 | 差分取得の失敗（SHA 空・`git diff` 失敗）を「変更なし」に倒すと検査が黙って skip される | 共通スクリプト `.github/scripts/detect-changed-files.sh` が非0で終了し、呼び出し側は全実行（`migrations_changed=true` を含む）に倒す |
| 5 | 改名・削除で旧パスを見落とす | `git diff --no-renames` で旧パス・新パスの両方を拾う |
| 6 | 判定スクリプト・パターンファイル自体の変更で検査が走らない | `detect-changed-files.sh`・`detect-migration-changes.sh`・`migration-sensitive-paths.regex` を各検査の実行条件に入れている（backend-ci では `backend_changed=true` かつ `migrations_changed=true`） |
| 7 | `pull_request_target`・`workflow_run` は merge_group では発火しない | merge queue の必須チェックにしたい workflow は `merge_group` を明示する。なお public リポジトリでは `pull_request_target` が既定で止められる（2026-12 から）。Task-List PR Gate は `pull_request` の受付と `workflow_run` の2段構成に移した（CMP-261203-1110） |
| 8 | `workflow_run` などから checks API（`checks.create`）で必須チェックを作ると、チェックランは同じ commit の任意の check suite に付き、付き先を選べない。付き先の suite が別 workflow の古い run のもので、その workflow の新しい run ができると、suite ごと隠れて必須チェックが Expected のまま残る | commit status（`repos.createCommitStatus`）で報告する。Task-List PR Gate は CMP-261226-0135 で移した。見分け方と対処は [merge_queue_operations.md](merge_queue_operations.md#task-list-pr-gate-が合格しているのに-expected-のままになるとき) |

共通スクリプトの終了コード: `0`=一覧出力 / `2`=SHA・イベント名が空（判定不能）/ `3`=`git diff` 失敗（判定不能）/ `10`=差分判定の対象外イベント（workflow_dispatch・push 等。フル実行）。
回帰は `scripts/detect-changed-files.test.mjs`（一時 git リポジトリで各分岐を検証）と
`scripts/ci-merge-group-workflows.test.mjs`（3本の YAML の静的検査）・
`scripts/ci-change-detection-steps.test.mjs`（3本の判定ステップの `run:` を YAML から抜き出し、一時 git リポジトリで実行して `GITHUB_OUTPUT` の値を検証）が `pr-light-checks.yml` の `[Harness]` で検出する。

---

## 軽量 PR 検査は1ジョブに統合している（CMP-261120-1301）

CI の遅さの主因は、実行数秒のジョブが GitHub ランナーの順番待ちで 30〜100 分止まることである。
ジョブ本数そのものが待ち行列を長くするため、軽い PR 時検査は `.github/workflows/pr-light-checks.yml` の
**1ジョブ（`light-checks`）** にまとめた。統合前の対応は次のとおり。

| 旧 workflow / ジョブ | 現在 | 起動範囲 |
|---|---|---|
| `harness-ci.yml`（Harness CI） | `[Harness]` step 群（Node 24） | main 向け PR |
| `worktree-cleanup.yml`（Worktree cleanup guard） | `[Worktree guard]` step 群（Node 22） | main 向け PR |
| `frontend-lockfile-verify.yml`（変更検出 / 内容検査 / glibc / musl） | `[lockfile]` step 群（musl は `docker run node:22.23.2-alpine`） | main 向け PR かつ `frontend/package-lock.json`・`package.json` に変更あり |
| `secret-scan.yml` の PR 差分スキャン | 独立ジョブ `secret-scan`（check 名 `Secret Scan (gitleaks)`。必須チェック）の `[gitleaks]` step 群。2026-12-16 に `light-checks` から切り出した | 全 PR・全 merge group |

- 旧3 workflow は PR 以外の trigger が無かったため削除した。`secret-scan.yml` は main push 差分と週次全履歴のために残している（PR 起動のみ外した）。
- 起動範囲は step の `if`（ジョブの `env.TARGETS_MAIN`・lockfile 変更判定 step の出力）で従来と同じに保つ。対象外は step を skip しジョブは成功する。`TARGETS_MAIN` は pull_request なら `github.base_ref == 'main'`、merge_group なら `merge_group.base_ref == 'refs/heads/main'` で真になる（merge_group で `github.base_ref` を見ると空になり、main 限定の検査が skip のまま緑に化けるため直接参照しない）。
- 各 step は `!cancelled()` 付きで、1つ失敗しても残りを走らせ、最後にジョブが赤になる。lockfile の変更判定 step が失敗した場合も、判定 step 自身が赤のままジョブを失敗させる。
- 初回の PR 軽量検査は checkout 後と構文解析前に PR の現在の head を確認する。イベントの head から先に進んだことが比較 API で確定したときだけ、旧コミットの軽量検査を理由付きで失敗にして残りを止める。API 取得不能・履歴の分岐や巻き戻し・再実行・merge group では打ち切らない。
- `cancel-in-progress: false` を維持し、PR ごとに head SHA でも分ける。後から届いた旧イベントが別の head の検査を取り消すことはない。独立した秘密情報スキャンは、後続の push で範囲から外れうるコミットも走査する。
- 旧4 workflow のチェック名（`Harness CI` 等）は main の必須チェックではなかった。新ジョブ名は `PR 軽量検査`。
- 新しい軽量検査は、ここへ step として足す（別 workflow・別ジョブを増やさない）。例外は必須チェックにする検査で、`PR 軽量検査` 全体を必須にせず独立ジョブにする（`Secret Scan (gitleaks)`）。重い検査（backend-ci・frontend-ci 等）は従来どおり別 workflow。
- `scripts/test-secret-scan.py` は、PR 差分は `pr-light-checks.yml` のジョブ `secret-scan`、main push 差分と全履歴は `secret-scan.yml` を読んで3経路を検証する。

### 範囲内画面 API 一覧の照合は Compile & Test に同居（CMP-261212-1245）

`docs/features/early_release/scope-in-screen-apis.tsv` の照合（`test_screen_api_deps.py`）は、必須でない `PR 軽量検査` では素通りして API の追加・移動の PR が一覧を再生成せず main に入る事故が繰り返されたため、必須チェック `Compile & Test`（`backend-ci.yml` の detect ジョブの step `screen_api_list`）へ移した（Ruleset は変えない）。一覧は FE の画面・composable と BE の Controller の両方から作るので、パス条件・`backend_changed` 条件を付けず全 PR・全 merge group で常に走らせる（抽出は 10 秒程度）。step 自体は失敗させず（他の同居検査・shard 等の下流ジョブを止めない）、合否を outputs.result に出す。gate は `SCREEN_API_LIST_OUTCOME` が success 以外（skipped・空文字を含む）なら、backend 無変更でも赤にする。失敗したら `python3 docs/features/early_release/scripts/extract_screen_api_deps.py --tsv --out docs/features/early_release/scope-in-screen-apis.tsv` で再生成する。`PR 軽量検査` 側の同じ step は二重になるので外した。

### PR 軽量検査の merge queue 対応（CMP-261207-0917）

`on: pull_request` だけだったため、「PR 単独ではそれぞれ緑だが、合わさった main で赤」の組み合わせを捕まえられなかった。実例: FE ページ棚卸し #5407 の後に #5176 がページを追加し、両方とも緑のまま main に入って、合わさった main で `docs/features/early_release/scripts/test_page_inventory.py` が赤になった（#5440 で修正）。その間に出ていた PR（#5392 など）は main 由来の失敗に巻き込まれ、完了証拠ゲートで永久に拒否された（救済は `docs/development/completion-evidence.md` の「main 側の故障に巻き込まれた失敗の許容」）。

そこで `merge_group: { types: [checks_requested] }` を足し、合成コミット（`merge_group.head_sha`）でも同じ検査を走らせる。上の表の注意点 1〜3 に従い、次の形にした。

| 項目 | pull_request | merge_group |
|---|---|---|
| check 名 | `PR 軽量検査`（ジョブ名。job-level `if` 無し） | 同じ |
| concurrency | `pr-light-checks-<PR番号>-<head SHA>` | `pr-light-checks-<github.ref>`（エントリごとに一意） |
| main 向け判定（`env.TARGETS_MAIN`） | `github.base_ref == 'main'` | `merge_group.base_ref == 'refs/heads/main'` |
| gitleaks の走査範囲 | `pull_request.base.sha..head.sha` | `merge_group.base_sha..head_sha`（このエントリ自身の差分）。どちらも40桁 SHA でなければ赤 |
| lockfile 変更判定の基点 | `git merge-base origin/<base_ref> HEAD` | `merge_group.base_sha`（存在しなければ赤） |
| base の lockfile の取り出し元 | `origin/<base_ref>` | `merge_group.base_sha` |
| `ALLOW_LOCKFILE_SHRINK` を引く PR 番号 | `pull_request.number` | `merge_group.head_ref`（`refs/heads/gh-readonly-queue/main/pr-<番号>-<sha>`）から取り出す。取り出せなければ赤 |

回帰は `scripts/pr-light-checks-merge-group.test.mjs`（静的検査に加え、走査範囲・lockfile 判定・PR 番号の取り出しの `run:` 本体を一時 git リポジトリで実行して出力値を検証）が `[Harness]` で検出する。

**必須チェックへの登録はコードでは変えられない（管理者の作業）。** 2026-12-07 時点で main の Ruleset `protect-main` の required status checks は `Compile & Test` / `OpenAPI Drift Check` / `Task-List PR Gate` / `ER Diagram Drift Check` の4本で、`PR 軽量検査` は含まれていない（merge queue は有効、ブランチ保護（classic）は未設定）。`merge_group` で走らせるだけではキューの合否に効かないため、管理者が次を行う。

1. この変更が main に入り、`merge_group` で `PR 軽量検査` が報告されることを1回確認する（`on: merge_group` が無い状態で required にするとキューが永久 pending で止まる）。
2. GitHub の Settings → Rules → Rulesets → `protect-main` → 「Require status checks to pass」→ Add checks で `PR 軽量検査` を追加する（GitHub Actions のアプリ、integration_id 15368 を選ぶ）。
3. 確認: `gh api repos/Mannschaft2026/mannschaft/rulesets/16642016 --jq '.rules[] | select(.type=="required_status_checks") | .parameters.required_status_checks'` に `PR 軽量検査` が出ること。

---

## 参考

- `.github/workflows/backend-ci.yml` 冒頭コメント（2026-05-25 の項）
- `.github/workflows/openapi-drift-check.yml` 冒頭コメント（2026-07-28 の項）
