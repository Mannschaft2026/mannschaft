# merge queue 運用（main の必須チェック・凱旋・物見の前提）

> 正本: 本書。`/凱旋`・`/物見`・`/手助け`・`/手助けモーダル`（deepseek 版含む）はここに従う。Ruleset の変更は殿（マスター）が行う。**queue が有効か無効かは都度 Ruleset で確認し、両方で正しく動く手順を使う**（移行前・障害で無効化した間は「queue 無効時」節）。

## なぜ導入したか

旧運用は main の strict（up-to-date 必須）で、並行 PR が着地するたび自分の PR が BEHIND に落ち、追従→CI 再走（数十分）→また BEHIND の「追いかけっこ」になった。これを `--admin` で越える運用は検証を素通りする。merge queue は、各 PR を「直前までのエントリを取り込んだ合成コミット」で検証してから main へ入れるため、strict を解除しても main の健全性を保ったまま直列にマージできる。

## 設定値

2026-12-16 に実測から決め直した（CMP-261126-1645 (2)。根拠と測定方法は [実測記録](../evidence/CMP-261126-1645-merge-queue-settings-measurement-20261216.md)）。

| 項目 | 値 | 理由 |
|---|---|---|
| merge_method | SQUASH | |
| grouping | ALLGREEN | |
| max_entries_to_build | 2 | queue の1エントリは同時に最大15枠（構成上。BE CI が最大11枠、ER・OpenAPI・PR 軽量検査・台帳ゲートが各1枠。実測の最大は12、BE CI の run の間の平均は約6枠）を使う。実行枠60は混雑時間帯にほぼ常に埋まり、その約77%は PR 時の CI。3件以上にすると増えた分がランナー待ちに回り、処理量はほとんど上がらないと見込む（推定。3件での実測は無い）（2026-11-26 に 5→2 へ暫定変更し、2026-12-16 に正式化） |
| max_entries_to_merge | 5 | 検証済みの連続エントリをまとめてマージするだけで、追加のジョブを使わない |
| min_entries_to_merge | 1 | |
| wait | 5 分 | |
| check_response_timeout | 360 分 | 2026-11-23 に 150 分から延長（混雑時の BE PR の `checks_timed_out` 脱落対策）。2026-12-11〜16 の最大所要は 170 分。queue に入った PR 226 件の脱落 105 件はどれも投入から 222 分以内で、時間切れは0件。下げると脱落→全再構築の悪循環が戻る危険があるため維持。最大所要が1か月 180 分未満で推移したら 240 分を検討 |
| strict（up-to-date 必須） | **解除** | |

見直しの合図: 実行枠の上限が上がる（プラン変更・大型ランナー）か PR 時 CI の使用割合が50%を下回ったら `max_entries_to_build` を3〜4へ上げる余地がある。queue の BE CI の最大所要が300分を超える、または `checks_timed_out` の脱落が出たら、ランナー待ちかテストの伸びかを先に調べる。

孤児 run と落ちたグループの後始末（CMP-261126-1645 (1)）: キューから外れたグループの run は `.github/workflows/merge-queue-sweep.yml` が取り消し、数分で終わる必須チェックが赤になったら同じグループの他の run も止める。merge queue 内の BE CI は shard が1つ落ちたら残りを止める（PR 時は最後まで流す）。

一時ブランチの削除時（CMP-261231-1431）には、次の定期実行を待たずに同じ掃除をそのブランチに限定して行う。

- 対象は `gh-readonly-queue/main/pr-<PR番号>-<40桁のSHA>` の削除イベント。該当する `merge_group` の待機中・実行中の run だけを調べる。PR 本体の run や別グループは対象外。
- 正常にマージされても一時ブランチは消える。消失だけで止める対象は、マージに完了が必須の Backend CI、ER 図照合、OpenAPI 照合、台帳ゲートに限る。削除通知と通常の掃除の両方でこの制限を適用する。
- `pr-light-checks.yml` では、必須の秘密情報スキャンが終わっても合成コミットの軽量検査が続くことがある。ブランチの消失だけではこの検査を取り消さない。必須チェックの失敗が確定したグループに対する従来の早期打ち切りは維持する。
- GitHub API で一時ブランチの消失（HTTP 404）を確認してから取り消す。ブランチが再作成されている場合や、権限・通信などの理由で確認できない場合は止めない。
- 削除イベントが届かない場合にも備え、Backend CI の開始要求・完了時と10分ごとの定期実行で全体を確認する。手動実行は従来どおり既定で dry-run にする。
- 台帳ゲート、OpenAPI・ER 図照合の開始要求と成功時は、重複する掃除ジョブにランナーを割り当てない（CMP-261231-2033）。検査本体はすべて実行する。成功以外の完了時は全体を確認し、`failure` のときだけ同じ合成 SHA の早期打ち切りも行う。
- 削除時の掃除はブランチごと、早期打ち切りの通知は合成 SHA ごとに並行実行グループを分け、別グループや通常の掃除に実行待ちを置き換えられないようにする。
- 運用確認では Actions の `Merge Queue — Sweep` をイベント `delete` で絞り、削除時刻、取り消した run とその終了時刻、掃除自体の実行時間を確認する。正常なマージ後にも短い確認処理が発生する。

必須チェック5本（Compile & Test / OpenAPI Drift Check / Task-List PR Gate / ER Diagram Drift Check / Secret Scan (gitleaks)）は `merge_group` イベントに対応済み。Secret Scan (gitleaks) は `.github/workflows/pr-light-checks.yml` のジョブ `secret-scan`（2026-12-16 に必須化。PR 軽量検査の他の検査は非必須のまま）。Task-List PR Gate の merge_group 経路は `.github/workflows/task-list-pr-gate-merge-group.yml`（合成コミットの `docs/task-list.md` 構造検査）。merge group の差分は「そのエントリ自身の変更」で判定する（先行エントリは各自の group で検証済み。失敗時は queue が再構築する）。

## 差分の重複を調べるとき（queue 有効・無効共通）

旧 `wait-merge.sh` は比較失敗を `overlap=[]` と誤認するため使わない（CMP-261108-1105）。

1. 予約前に PR の head と比較対象（main など）の ref を `git fetch` し、取得した各コミットの SHA を GitHub 上の最新の SHA（PR は `headRefOid`）と照合する。
2. 照合した SHA を固定して双方の変更パスを調べる。**差分取得と重複抽出の全工程が成功し、重複が 0 件のときだけ「重複なし」**と判定する。出力が空でも各コマンドの終了コードを確認する。
3. 予約・投入・マージの直前に両 SHA を再確認する。取得・照合・比較・抽出の失敗や SHA の変化があれば、**auto-merge の予約・queue 投入・マージを止める**。原因を解消し、fetch からやり直す。

## 投入とマージ（queue 有効時）

```bash
# PR を出したら予約する。必須チェック未完了なら auto-merge が予約され、緑になると自動で queue へ入る。緑なら直接 queue へ入る
gh pr merge <PR> --repo Mannschaft2026/mannschaft --squash
```

- **予約は PR の全チェック（必須でない検査を含む）が完了し失敗 0 になってから打つ**。FE の「Install」ジョブ（`frontend-ci.yml`。lint・型検査の番人・vitest を含む）、型検査の分割ジョブ `Type check (app-1)` などと集約ジョブ `Type check`（CMP-261224-2242）は main の必須チェックではないため、完了前に `gh pr merge --squash` で auto-merge を予約すると、必須チェックだけが緑になった時点でこれらが赤や未完了でも queue に入りマージされる（2026-12-09 に #5530・#5521 がこの形で main の FE 単体テストを約1日赤にした）。「Install を必須チェックに加える」案は、merge_group で走らない・paths 絞りで FE 外の PR が止まる・CI 枠を食うため退け（2026-12-10 マスター裁可）、マージ手順側で防ぐ。判定は `gh pr view <PR> --repo Mannschaft2026/mannschaft --json statusCheckRollup` で失敗 0・未完了 0 を確認する（`gh pr checks` のテキスト要約に頼らない）。`Task-List PR Gate` は commit status なので `status`/`conclusion` が無い。`state` を読む（SUCCESS＝合格、PENDING/EXPECTED＝未完了、FAILURE/ERROR＝失敗）。
- **auto-merge はリポジトリで有効**（2026-11-23 `allow_auto_merge=true`）。予約後は追従も投入も不要で、queue が最新 main との合成で検証してからマージする。
- `gh pr merge` が失敗したときの代替として、GraphQL で直接投入できる（必須チェック緑の後）:
  ```bash
  PR_ID=$(gh pr view <PR> --repo Mannschaft2026/mannschaft --json id -q .id)
  gh api graphql -f query='mutation($id:ID!){enqueuePullRequest(input:{pullRequestId:$id}){mergeQueueEntry{state position}}}' -f id="$PR_ID"
  ```
  2026-11-22 は auto-merge が無効だったため、`gh pr merge` が `Auto merge is not allowed` で失敗した（#4758）。
- **queue 有効時は `--delete-branch` を付けない**（gh 2.92 は拒否する。cli/cli v2.92.0 `pkg/cmd/pr/merge/merge.go`）。ブランチ削除は MERGED（`state=MERGED` かつ `mergedAt` 非 null）確認後に別手順で行い、CLAUDE.md の事前許可条件（PR が MERGED で main 反映済み・HEAD/所有者/他 worktree 未使用を削除直前に確認）を満たすときだけ実施する。
- **コマンド成功＝マージ済みではない**。必ず下記の状態判定で確認する。
- queue 有効時に限り、`gh pr update-branch` / main 取り込みの追従は**不要**（strict 解除済み。BEHIND でも queue が合成コミットで検証する）。コンフリクト（`mergeable=CONFLICTING`）のときだけ main を取り込んで解消する。
- **`--admin` は使えない**（2026-11-23 Ruleset の bypass を空にした）。queue の外で main を動かすと queue 内の全 group が作り直されて詰まるため（#4720・#4796・#4799 の bypass で #3655 が7時間 queue を出られなかった）。

## 状態判定（4 状態）

```bash
gh pr view <PR> --json state,mergedAt,mergeStateStatus,autoMergeRequest,mergeable
gh api graphql -f query='query{repository(owner:"Mannschaft2026",name:"mannschaft"){pullRequest(number:<PR>){state mergedAt isInMergeQueue autoMergeRequest{enabledAt} mergeQueueEntry{state position}}}}'
```

`gh pr view --json` に merge queue 専用フィールドは無い（gh 2.92 で確認）。脱落判定は timeline を使う（`timelineItems(last:5,itemTypes:[ADDED_TO_MERGE_QUEUE_EVENT,REMOVED_FROM_MERGE_QUEUE_EVENT]){nodes{__typename ... on RemovedFromMergeQueueEvent{reason createdAt}}}`。実 API で取得できることを確認済み）。queue 内の判定は GraphQL の `isInMergeQueue` / `mergeQueueEntry`（`state`: QUEUED / AWAITING_CHECKS / MERGEABLE / UNMERGEABLE / LOCKED、`position`）を使う。

| 状態 | 判定 | 次の動き |
|---|---|---|
| (a) PR 側必須チェック待ち | state=OPEN・`isInMergeQueue=false`・`autoMergeRequest` 非 null（予約済み） | 待つ（低頻度の単発確認のみ）。緑になると自動で queue へ入る |
| (b) queue 内で検証中 | state=OPEN・`isInMergeQueue=true`（`mergeQueueEntry` 非 null） | 待つ。`position` で順番を把握 |
| (c) queue から脱落 | 投入記録（自分で投入した事実）または timeline の `AddedToMergeQueueEvent` があり、その後 `RemovedFromMergeQueueEvent`（`reason`）が出て、state=OPEN・`isInMergeQueue=false`・未マージ | **完了扱いにしない・worktree を撤去しない**。merge_group の失敗 run を確認して原因を直し、再投入する |
| (e) queue 外（未投入／脱落未確定） | state=OPEN・auto-merge 無し・queue 外で投入履歴が不明 | 脱落と断定しない。投入済みか確認する |
| (d) MERGED | **`state=MERGED` かつ `mergedAt` 非 null** | 完了。ここで初めて後片付け |

`gh pr merge` の終了コードやコマンド出力だけでは (d) を判定しない。脱落（c）の原因は `gh run list --event merge_group --limit 5` で merge_group の run を探し、`gh run view <runId> --log-failed` で要点を取る（全ログ取得は禁止）。

## 脱落時の扱い

1. 完了扱いにせず、worktree・ブランチを残す。
2. merge_group の失敗 run から原因を特定し、根治する（rerun だけで済ませない。flaky と判断する場合も証拠を残す）。
3. 修正を push し、`gh pr merge <PR> --squash` で予約し直す（緑になると自動で queue へ入る）。
4. 先行エントリの失敗による巻き添え（自分の変更に原因が無い）は、queue が再構築するため通常は自動で再検証される。脱落したときだけ再投入する。
5. **台帳の行は変更申告で足すので、台帳が原因の脱落は原則起きない。旧手順の PR と台帳（`docs/task-list.md` と月別 `docs/task-list/YYYY-MM.md`）だけの衝突は自動修復される**（CMP-261124-1222 ④: 行の追加・更新は `node scripts/task-list-ledger.mjs add` / `update` で `docs/task-list/changes/` に PR ごとに別ファイルの申告を作るため、PR どうしが台帳で衝突しない。月別ファイルの直接編集は段3 から PR ゲートが赤にする。月別ファイルへの反映は台帳 bot の畳み込み PR〔`task-list-fold.yml`〕だけが行い、畳み込み PR が脱落しても実効台帳は変わらないので次の起動で作り直される）（CMP-261124-1222。`.github/workflows/task-list-conflict-autofix.yml`、本体 `scripts/task-list-conflict-autofix.mjs`）。main への push ごと（取りこぼしは30分毎の schedule）に、GitHub App（`vars.LEDGER_BOT_APP_ID`・`secrets.LEDGER_BOT_PRIVATE_KEY`、権限は contents:write・pull_requests:write・workflows:write の3つ）が次を行う。
   - **merge_group 版ゲートの扱い**（`.github/workflows/task-list-pr-gate-merge-group.yml`）: 検査コードは確定した main の先端（`merge_group.base_ref`）から読み、台帳のデータは `base_sha`・`head_sha` から取る（`base_sha` は未マージの先行 PR を含みうる合成コミットなので、検査器の取得元にしない）。PR の作者は見ない（権限は contents: read のみ）。行の中身を変える月別ファイルの直接編集は等式検査で赤、人による申告の削除（畳み込み形を含む）は PR 側の作者検査で既に赤なので、merge_group で作者を見ないために通るのは月別ファイル内の行の並べ替えと索引 `docs/task-list.md` の前文の編集だけで、行順は意味を持たない（P1-2）ため無害（殿の判断）。月別ファイルの前文（見出し・表ヘッダ・案内文）の編集は施行後は等式検査で赤（編集してよい前文は索引のものだけ）。実行するのは構造検査の CLI だけなので、段3 より前の検査器を持つ main でもそのまま動き、施行は検査器（段3 の PR）のマージで効き始める。**施行の切替時**（段3 の PR と同じ merge queue のバッチで旧手順の PR が入る場合）には、施行前の検査器で判定された旧手順の直接編集が1回だけ main に入りうる（行の内容自体は正当で台帳は壊れない。殿の判断でコード対策はしない）。施行後の最初の main で次を確認する。(1) `node scripts/task-list-structure-check.mjs docs/task-list.md` が「台帳構造検査: OK」で終わる（行の内容の重複・列数・優先度・配置と、申告の形式・連鎖〔fork・孤児・重複〕に違反が無い）。(2) `node scripts/task-list-structure-check.mjs docs/task-list.md --base <施行前の main の SHA>` を流し、出た違反を読む。段3 の PR 自身が月別・legacy ファイルの前文（案内文の1行）を変えているため、「月別ファイルの行以外の変更（direct-edit）」でそれらのファイル（`docs/task-list/*.md`）が並ぶのは**想定内**で、exit 1 でも問題ない。問題なのは「実効台帳が変わる ID」を挙げる direct-edit・change-modified・change-deleted・fork・孤児・重複が出た場合で、施行前の検査器で入った旧手順の直接編集なので、その行を申告に直す PR を出す。
   - **対象条件**: open・base=main・同一リポジトリの head（fork は除外）・`no-ledger-autofix` ラベルなし・作者が台帳 bot（`mannschaft-ledger-bot`）でない PR のうち、次のどちらか。(a) `mergeable=CONFLICTING` で、マージ待ちの意思がある（auto-merge 予約済み、または timeline の最新の merge queue イベントが `RemovedFromMergeQueueEvent` で `reason` が `merge_conflict`）。予約が無く、`manual`（人が外した）や `failed_checks` で脱落した PR は (a) の対象にしない（`reason` は GraphQL では String。実測値は `merge_conflict` / `failed_checks` / `manual` / `merged`）。(b) 段3: head が月別ファイル・索引を変えている（PR の files に `docs/task-list.md` か `docs/task-list/*.md`〔`changes/` を除く〕がある。100件超で一覧が欠けるときも対象にして git で確かめる）。(b) は `mergeable`・予約に関係なく対象。merge queue に入っている PR は (a)(b) とも触らない。
   - **修復**: `.git/info/attributes` に `docs/task-list.md merge=text` と `docs/task-list/*.md merge=text` を書き（**union は使わない**。PR 側・リポジトリ側の `.gitattributes` に古い `merge=union` が残っていても上書きする。リポジトリの `.gitattributes` も台帳に union を付けない）、`git merge-tree --write-tree` で head と main を通常の三者マージにする（作業木を使わず PR のコードは実行しない。失敗時は何も書かないので `merge --abort` 相当の後始末は不要）。台帳以外にも衝突が残る・merge 失敗場合はスキップしてログに残す。main の取り込みで `.github/workflows/` が変わる merge も push を試みる（App に workflows:write があるため）。push が workflows 権限不足で拒否された場合だけ `skip-workflow-permission` としてログに残す。
   - **索引の衝突は人手**: 索引 `docs/task-list.md`（新配置では CMP 行が無く規約の前文だけ）が三者マージで衝突した（同じ規約行を PR と main の両方で変えた）ときは、月別ファイルの直接編集があっても push せず、PR にコメントする（同じ head には1回だけ）。どちらの規約を採るかは人が決める（8回目の検分 P2。union で両方の行を残して push していた不具合の根治）。月別ファイルの衝突は、申告へ変換して月別ファイルを main の内容に戻すので解消する。
   - **構造検査**: マージ・変換後の台帳を main 側の `scripts/task-list-structure-check.mjs` で検査し（両配置対応。新配置では索引と月別・legacy の全ファイルを横断し、配置違反も見る）、合格したときだけ merge commit を fast-forward で push する（force しない。先に head が動いていれば次回に回す）。push は取得時の head を lease にした `--force-with-lease`（巻き戻し・ブランチ削除・先行 push で拒否）。push の直前に PR の状態（head・ブランチ・queue・予約）を取り直し、取り直せない・queue に入った・head が動いた場合は push しない。**予約し直すのは、申告への変換を伴わない台帳衝突の解消（三者マージ）だけ**で、push 後に予約が消えていれば `enablePullRequestAutoMerge(SQUASH, expectedHeadOid=作成した merge commit)` で予約し直し（push 後に誰かが head を進めていたら予約せず、その旨をコメントする）、PR に merge commit SHA を書いたコメントを1件残す（予約失敗もそのコメントに書く）。
   - **構造検査 NG は人手**: マージ・変換後の台帳が構造検査に合格しないときは push せず PR にコメントする（同じ head には1回だけ）。main を取り込んで（施行前に分かれたブランチは、先に `git checkout origin/main -- .gitattributes` で台帳の `merge=union` を消して commit し、`git check-attr merge -- docs/task-list.md` で union でないことを確かめてから）手で解消し、`gh pr merge <PR> --squash` で予約し直す。
   - **除外と上限**: 自動修復させたくない PR には `no-ledger-autofix` ラベルを付ける。暴走防止に、同じ PR を直近24時間で3回直したらそれ以上は直さず、その旨をコメントする（以後は人手）。回数はコメントではなく PR の commit 履歴で数える（作者/コミッタが App の bot、またはメッセージに固定印 `Ledger-Autofix: task-list-conflict-autofix` がある commit）。コメント投稿の失敗は握りつぶさず run を赤にする。
   - **旧手順の PR の申告への変換**（段3。`planChangePort`）: 月別ファイル・legacy.md、または旧単一ファイル配置の `docs/task-list.md` に行を直接書いた PR は、分岐点（merge-base）の行→head の行の差分を PR の編集とみなし、行追加を `add` 申告、行更新を `update` 申告（`base` は分岐点の実効行の sha256）へ変換して、月別ファイル（旧単一ファイル配置なら索引も）を main の内容に戻した merge commit を同じ手順（構造検査・施行後の等式検査・lease 付き push・push 直前の状態の取り直し・24時間3回の上限・固定印）で push する。**申告へ変換した PR は予約しない**（作者が変換結果を確かめてから `gh pr merge <PR> --squash` で予約する）。変換前から予約済みなら、push の前に予約を解除し（disablePullRequestAutoMerge）、解除を確かめられなければ push しない。三者比較: main の実効行が分岐点と同じなら申告へ変換 / main が既に PR と同じ結果なら申告不要（月別ファイルを戻すだけ）/ 分岐点・main・PR の三者が異なれば push せずコメントのみ。行の削除・月別ファイルの行以外（見出し・表ヘッダ）の変更・旧単一ファイルの前置きの変更・分岐点で未畳み込みの申告がある行の直接編集も変換せず、PR に「`add` / `update` の申告で手で直して」とコメントする（同じ head には1回だけ）。新配置の PR の索引 `docs/task-list.md` の前文の変更（規約文書の変更）は変換の対象外でそのまま残す（編集してよい前文は索引のものだけで、月別ファイルの前文の編集は施行後は赤）。
   - **手元で直すとき**: 直接編集してしまったときの直し方: ① `git add -N docs/task-list/`（未追跡の新しい月別ファイルも差分に含める）のあと `git diff $(git merge-base HEAD origin/main) -- docs/task-list/ ':!docs/task-list/changes/' > ../台帳の直接編集.diff` で分岐点からの月別ファイルの差分（未コミットの編集も含む。申告は除く）を作業木の外へ保存し、`test -s ../台帳の直接編集.diff` で保存できたことを確かめる → ② PR で新設した（分岐点に無い）月別ファイルだけ `git rm -f -- docs/task-list/<新設した YYYY-MM>.md` で消す → ③ 既存の月別ファイル・legacy は分岐点の版に戻す: `git checkout $(git merge-base HEAD origin/main) -- docs/task-list/<既存の YYYY-MM>.md docs/task-list/legacy.md`（分岐点にある月別ファイルだけ。`docs/task-list/` 全体は戻さない。手元の申告まで消える。索引 `docs/task-list.md` は CMP 行を含まないので戻さず、前文の編集は残す）→ ④ `.gitattributes` を main の版に揃える（施行前に分かれたブランチには台帳の `merge=union` が残っていて、そのまま取り込むと索引の同じ規約行の両方の版が黙って残る。PR で `.gitattributes` を変えているなら台帳の `merge=union` の指定だけを消す）: `git checkout origin/main -- .gitattributes` のあと `test -z "$(git check-attr merge -- docs/task-list.md docs/task-list/legacy.md | grep union)"` で union でないことを確かめる → ⑤ 取り消すコミット済みの差分・`.gitattributes` の変更がある場合だけ commit する: `git diff --cached --quiet || git commit -m "台帳の直接編集を取り消す"`（どちらも無ければ何も commit しない） → ⑥ `git merge --no-edit origin/main` で最新 main を取り込む（main の月別ファイルを直接 checkout すると、分岐後に main が畳み込んだ行まで PR の差分になり赤のまま）→ ⑦ 保存した差分の行を申告にする。行ごとに三者（分岐点＝保存した差分の `-| CMP-…` 行、main＝取り込み後の現在行〔`node scripts/task-list-ledger.mjs effective` の出力で見る〕、PR＝保存した差分の `+| CMP-…` 行）を比べる: main と PR が同じ結果なら申告不要／main が分岐点のままなら PR の値で申告／三者が異なるなら main の変更を落とさないよう手で統合した値で申告。申告は `node scripts/task-list-ledger.mjs add "<7列行>"`（新しい ID）/ `update <CMP-ID> --set <列名>=<値>`（現在行から変える列だけ）で申告にする。旧単一ファイル配置のブランチの直し方（`docs/task-list/` に月別ファイルが無い、月別移行より前に分かれたブランチ。自動修復の対象になれば bot が申告へ変換する）: ① `git diff $(git merge-base HEAD origin/main) -- docs/task-list.md > ../台帳の直接編集.diff` で分岐点からの `docs/task-list.md` の差分（未コミットの編集も含む）を作業木の外へ保存し、`test -s ../台帳の直接編集.diff` で確かめる → ② `git checkout $(git merge-base HEAD origin/main) -- docs/task-list.md` で分岐点の版に戻す（旧配置の索引の前文の編集は、取り込み後の新しい索引へ手で移す）→ ③ `.gitattributes` を main の版に揃える（施行前に分かれたブランチには台帳の `merge=union` が残っていて、そのまま取り込むと索引の同じ規約行の両方の版が黙って残る。PR で `.gitattributes` を変えているなら台帳の `merge=union` の指定だけを消す）: `git checkout origin/main -- .gitattributes` のあと `test -z "$(git check-attr merge -- docs/task-list.md docs/task-list/legacy.md | grep union)"` で union でないことを確かめる → ④ `git diff --cached --quiet || git commit -m "台帳の直接編集を取り消す"` → ⑤ `git merge --no-edit origin/main` で新配置の main を取り込む → ⑥ 保存した差分の行（行内の相対リンク `evidence/` は `../evidence/` に直す）を申告にする。行ごとに三者（分岐点＝保存した差分の `-| CMP-…` 行、main＝取り込み後の現在行〔`node scripts/task-list-ledger.mjs effective` の出力で見る〕、PR＝保存した差分の `+| CMP-…` 行）を比べる: main と PR が同じ結果なら申告不要／main が分岐点のままなら PR の値で申告／三者が異なるなら main の変更を落とさないよう手で統合した値で申告。申告は `node scripts/task-list-ledger.mjs add "<7列行>"` / `update <CMP-ID> --set <列名>=<値>` で申告にする。申告が fork・孤児で赤なら （施行前に分かれたブランチは、先に `git checkout origin/main -- .gitattributes` で台帳の `merge=union` を消して commit し、`git check-attr merge -- docs/task-list.md` で union でないことを確かめてから）`git merge origin/main` で最新 main を取り込んでから `node scripts/task-list-ledger.mjs rebase <自分の申告>` で base を取り直す（git の rebase ではない。古い作業木のまま rebase しても直らない）。続けて `node scripts/task-list-structure-check.mjs docs/task-list.md --base origin/main` を通してから push する。
   - 手動実行は Actions の workflow_dispatch（`dry_run` 既定 true。判定だけ出す）。App の設定が無い環境では失敗させずにスキップする。

## Task-List PR Gate が合格しているのに Expected のままになるとき

PR 側の Task-List PR Gate は、PR の head に **commit status**（context `Task-List PR Gate`）で結果を報告する（CMP-261226-0135）。開始時は `pending`、終了時は `success` / `failure`、取り消しは `error` で、最新の1件が結果になる。失敗理由の全文は、status のリンク先の run の job summary にある。merge queue 側は従来どおりジョブのチェックランである。

**原因（旧方式）**: 以前は checks API でチェックランを作っていた。`GITHUB_TOKEN` で作ったチェックランは同じ commit の任意の check suite に付き、付き先を選べない。受付 workflow（`task-list-pr-gate-trigger.yml`）の古い run の suite に付いた場合、説明文の更新で受付の新しい run ができると、古い suite が隠れ、合格したチェックランも一緒に隠れた。REST ではすべて success なのに、PR 画面では `Expected — Waiting for status to be reported` のまま blocked になる（実例: #6348 の head `224bbc375`、#6274、#6362）。GitHub Docs の「Troubleshooting required status checks」もこの原因を挙げ、対策として commit status での報告を示している。commit status は suite に属さないので隠れない。

**合格の条件**（検証 PR #6384 の実測。必須チェックの発行元は GitHub Actions のまま）:

| commit status | 同名のチェックラン | 結果 |
|---|---|---|
| 無し・`pending`・`failure` | — | blocked |
| `success` | 無し、または success | 必須チェックを満たす |
| `success` | failure | blocked（両方の成功が要る） |

**見分け方**: status とチェックランの両方を見る。`check-runs` だけでは、新方式の結果は見えない。

```bash
gh api "repos/Mannschaft2026/mannschaft/commits/<head SHA>/status?per_page=100" --jq '.statuses[] | select(.context=="Task-List PR Gate") | {state,description,target_url}'
gh api "repos/Mannschaft2026/mannschaft/commits/<head SHA>/check-runs?filter=all&per_page=100" --jq '.check_runs[] | select(.name=="Task-List PR Gate") | {id,status,conclusion,suite:.check_suite.id}'
```

**対処**:

- status が `failure`: リンク先の run の job summary で理由を読んで直す。説明文だけの修正なら、保存すると再評価される。
- status が `error`、または run が終わっているのに `pending`: 説明文を更新して再評価させる。
- status が無い、または `success` なのに blocked で、**切り替え前（旧方式）のチェックラン**が head に付いている:
  - 旧チェックランが失敗している head は、status が `success` になっても通らない（両方の成功が要る）。main の取り込みなど、新しい push が1回要る。
  - 切り替え前に Expected のまま止まった PR は、再評価（説明文の更新）か新しい push で直る見込みである。ただし、隠れた旧チェックランと `success` の status の組み合わせは実測していない。再評価で直らなければ新しい push をする。

## queue 無効時（移行前・障害で無効化している間）

旧来の `--admin` 自動許可は**廃止**した。

1. worktree で `git merge origin/main` → push。
2. CI（必須4本）が緑になるのを待つ。
3. 通常マージ `gh pr merge <PR> --squash --delete-branch`（`--admin` を付けない。queue 無効時のみ `--delete-branch` 可）。

strict が復元されている間は BEHIND になり得る。追いかけっこになる場合は admin で越えず、マスターへ報告して queue 再有効化を待つ。

## `--admin` の格下げ

Ruleset の bypass は空なので、`--admin` は通常は失敗する。**merge queue 自体の障害時に限り、マスター確認のうえで** Ruleset の `bypass_actors` に OrganizationAdmin（`bypass_mode: always`）を一時的に戻し、対処が終わったら直ちに空へ戻す（どちらも GET で照合する）。承認なしの自動許可はしない。使った場合は上奏に理由と承認を明記する。

## queue を無効化するとき（復旧手順）

queue 自体が障害で動かないとき、マスター（殿）が Ruleset を変更する。

1. **queue を無効化するときは必ず strict（up-to-date 必須）を同時に復元する**。strict なしで queue だけ外すと、合成検証が無いまま並行 PR が main に入り、main が壊れうる。
2. 無効化中は上記「queue 無効時」の手順で運用する。
3. 復旧したら queue を再有効化し、同時に strict を解除する（両者を同じ変更で切り替える）。
4. 無効化・再有効化の日時と理由を台帳または PR に残す。

関連: `.claude/commands/凱旋.md` / `.claude/commands/物見.md`
