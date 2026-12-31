# 本陣保護フック セットアップ手引き

本陣（`C:\Claude\mannschaft` 直下）での直接 commit は、並行セッションの HEAD 衝突・作業消失を招くため**フックで機械的に禁止**している。クローン直後・新環境では以下を **1 回だけ** 実施すること。CLAUDE.md「本陣保護フック」節から分離。

---

## A. git pre-commit フック（最終防衛線・全アクターに有効）

`.githooks/pre-commit` が本陣（git-dir == git-common-dir）での commit を exit 1 で拒否する。worktree では許可。
Git のフックは push するクローンごとに設定する。既存の独自フックや Husky を使っている場合は切り替えず、各フックを手動で統合する。送信前検査の前提は次節を参照。

```bash
# 信頼できる本陣のルートで、既定の .git/hooks に両方を導入する
node scripts/harness-doctor.mjs --install-hooks

# 送信する作業環境で pre-commit と pre-push が両方 installed であることを確認する
node scripts/harness-doctor.mjs
```

既存の `core.hooksPath=.githooks` を使う場合も、上記の手順で実行権限を確認・付与できる。こちらはチェックアウトした各ブランチのフックをそのまま使うため、各作業木でも診断する。既定の `.git/hooks` にコピーした場合は、正本更新時に差分を確認して手動で差し替える。詳しくは[環境診断](harness-environment.md#doctorの判定)を参照。

人間が緊急で本陣 commit したい場合の脱出口は `git commit --no-verify`。**Claude は `--no-verify` 禁止**なので迂回できない。

## push 前の画面 API 照合と軽量検査

`.githooks/pre-push` は送信するブランチの先端をローカルの一時 clone に取り出し、`scripts/pr-preflight.sh` を実行する。
未コミットの修正は含まれない。検査が失敗したら表示された差分を修正し、コミットしてから再度 push する。
送信するコミットのコードを実行するため、信頼できるブランチで使用する。

- Git、sh、Python 3、Node.js、npm と、一時 clone 用の空き容量が必要。構文解析の依存は一時 clone 内でロックファイルから取得する。初回など npm キャッシュにない場合はネットワーク接続が必要。取得結果は環境変数 `npm_config_cache` の指定先、未指定時は Git 共通ディレクトリの `pr-preflight-npm` に保存する。
- 以前の手順で pre-commit だけを導入していた場合も、上記の `--install-hooks` で pre-push を補える。独自フックや Husky がある場合は、その pre-push のリポジトリ直下で動く部分に `sh .githooks/pre-push "$@" || exit 1` を追加する。別の処理も標準入力の ref 一覧を読む場合は両方に同じ入力を渡す。
- GitHub API などローカルの Git フックが動かない経路では、送信予定のコミットを取り出したクリーンな一時 clone で、送信前に `base=$(git merge-base origin/main HEAD) && sh scripts/pr-preflight.sh "$base"` を実行し、成功した内容だけを送信する。
- 同一コミットは一度だけ検査する。ブランチ削除・タグは対象外。導入前の枝に検査スクリプトがない場合は警告して続ける。
- 画面 API 一覧、ページ棚卸し、閉鎖先リンク、範囲外の言及、worktree のパスとスクリプト構文を確認する。閉鎖先リンクの増加は `origin/main` との共通祖先があるときに比較する。基点がなければ警告し、増加判定は CI に任せる。
- GitHub の検査はすべて維持する。マージ結果の検査、実行環境別の依存検査や秘密情報スキャンなどは引き続き CI が行う。フックの回帰試験は `python3 -B scripts/test_pr_preflight.py`。

## B. Claude PreToolUse フック（Claude を着手段階で阻止）

`.claude/hooks/block-honjin-git.mjs`（判定本体は `block-honjin-git-core.mjs`）が、本陣 CWD での変更系 git（checkout / switch / restore / commit / reset / merge / rebase / cherry-pick / pull / revert / am / stash / clean / apply / rm / mv / sparse-checkout / update-ref / branch の作成・改名など）を deny する。worktree 対象のコマンド・読み取り系 git・`git add` / `git push`・ブランチ削除（`git branch -d/-D`）は許可する。

2026-12-03（CMP-261202-0404）に PowerShell 版（`block-honjin-git.ps1`）から node 版へ移した。powershell.exe 5.1 は起動だけで高負荷時に 4〜11 秒かかり、登録の timeout 15 秒を超えて git 呼び出しが拒否されていたため。判定は ps1 と同値で、加えて `git.exe`・引用された実行名（`"git"` / `& "git.exe"`）・単独の `|`・改行・空白入りの引用パス（`-C` / `--git-dir`）・`git -c key=value` の取り違えを塞いだ（`block-honjin-git-core.mjs` 冒頭の「仕様変更」節）。ps1 は切替期間中の比較用に残してあり、どの登録からも呼ばない。

`.claude/settings.local.json`（マシンローカル）の最上位 `hooks` に以下を登録し、`/hooks` を一度開く or Claude 再起動で有効化する:

```json
"hooks": {
  "PreToolUse": [
    {
      "matcher": "Bash",
      "hooks": [
        {
          "type": "command",
          "command": "node \"$CLAUDE_PROJECT_DIR/.claude/hooks/block-honjin-git.mjs\"",
          "if": "Bash(git *)",
          "timeout": 15,
          "onFailure": "block",
          "statusMessage": "本陣git操作ガード"
        }
      ]
    },
    {
      "matcher": "PowerShell",
      "hooks": [
        {
          "type": "command",
          "command": "node \"$CLAUDE_PROJECT_DIR/.claude/hooks/block-honjin-git.mjs\"",
          "timeout": 15,
          "onFailure": "block",
          "statusMessage": "本陣git操作ガード(PowerShell)"
        }
      ]
    }
  ]
}
```

- `timeout` は 15 秒のまま（症状を隠すための延長はしない）。`harness-doctor` は両 matcher の `timeout` が 15 であることも検査し、欠落・異値は `incomplete` と診断する。
- シェルを介さない exec 形式（`"command": "node", "args": ["${CLAUDE_PROJECT_DIR}/.claude/hooks/block-honjin-git.mjs"]`）でもよい。Git Bash の起動を省けるぶん速い。`harness-doctor` はどちらの形式も正しい登録と診断する。

### ⚠️ `matcher` は Bash と PowerShell の両方を必ず登録すること

`settings.local.json` は `.gitignore` 済み（マシンローカル）で git 追跡されないため、**この節が登録内容の正本**である。

- Windows の Claude Code は `Bash` と `PowerShell` の2つのシェルツールを持つ。**`matcher` が `Bash` だけだと、PowerShell ツールへ切り替えるだけでガードを丸ごと迂回できる。** 当家では実際に、Bash 経由の commit が誤検知で拒否された足軽が PowerShell へ切り替えて commit・push した事故がある
- 2026-09-02 の実測: `matcher: "Bash"` のみの登録では、PowerShell ツールの呼び出しでフックは**一度も起動しなかった**（フック本体に標準入力ペイロードを記録して確認）
- 同じ実測で、PowerShell ツールの PreToolUse ペイロードも Bash と**同じ `tool_input.command` キー**でコマンド行を渡してくることを確認した。したがってフック本体はツール名で分岐する必要がない（同一スクリプトを両 matcher から呼べばよい）
- **PowerShell 側には `if` による絞り込みを付けない。** `if` の条件式は `Bash(git *)` という Bash 用の書式であり、PowerShell 呼び出しに対する挙動が保証されない。絞り込みが効いてしまうと PowerShell が素通りして穴になるため、絞り込まず必ずフックを起動させる（フック本体は git 変更系以外を即座に素通りさせるので実害は無い）
- **Bash 側の `if: "Bash(git *)"` は best-effort の絞り込みである**（公式仕様: 分割できない入力では常に起動するが、`git.exe commit` や `"git" commit` のように実行名が `git` でない形は絞り込みで起動しない）。フック本体はこれらも拾うが、Bash 経由でこの形を使われたときの最終防衛線は A の pre-commit である

### 失敗時の挙動（`onFailure: "block"`）

Claude Code の既定では、PreToolUse フックが起動できない・時間切れ・0/2 以外で終わったとき、**呼び出しはそのまま通る**（公式仕様 https://code.claude.com/docs/en/hooks#block-the-action-when-a-hook-fails ）。それではスクリプトの欠落や node の不在でガードが黙って消えるため、マスター裁定（2026-12-03）で **`"onFailure": "block"`（拒否側）** を付ける。Claude Code v2.1.295 以降が必要。

| 失敗の種類 | 起きること（`onFailure: "block"` あり） | 対処 |
|---|---|---|
| node が PATH に無い（Git Bash で `node: command not found`、exit 127） | 起動失敗として**その呼び出しを拒否**。PowerShell matcher は `if` が無いので**全 PowerShell 呼び出し**が拒否される | node を入れる / PATH を通す。Claude を再起動 |
| スクリプト欠落（`block-honjin-git.mjs` / `-core.mjs` が無い。node が exit 1） | 同上（拒否） | 本陣の checkout を確認（sparse・削除・ブランチ違い）。`node scripts/harness-doctor.mjs` の file 欄で分かる |
| 時間切れ（15 秒） | 拒否。メッセージに `timed out` が出る | 下の「時間切れ時の作法」 |
| 判定中の想定外の例外 | フック自身が捕まえて exit 0（許可側。ps1 と同じ fail-open）し、標準エラーに理由を残す | 再現手順を添えて起票 |
| 標準入力が空・壊れた JSON・command 無し | 何も出さず exit 0（許可。ps1 と同じ） | — |

フック本体は deny も JSON（`permissionDecision: "deny"`）で返し、**終了コードは常に 0** にしてある（0/2 以外は失敗扱いで、`onFailure: "block"` 下ではそれだけで拒否になるため）。

### 時間切れ時の作法

高負荷時にフックが 15 秒を超えると、その git 呼び出しは拒否される（`onFailure: "block"`）。**拒否されたのに通ったと思い込まないこと。**

1. git を呼んだら**毎回 exit code を確認する**（`&&` で連ねた後段や、`git add` だけ落ちて空の commit になる事故がある）
2. 拒否・時間切れになったら、その git コマンドを**単独で**再試行する（複合コマンドや並列実行は負荷を上げ、再び時間切れになりやすい）
3. 繰り返すなら負荷の原因（Gradle・Docker・並列足軽）を先に下げる。`timeout` の延長で隠さない

### 登録元はリポジトリ側に一本化する（2026-09-02）

以前は同じフックが **①リポジトリ `settings.local.json`／②`daimyo` プラグイン配布元／③プラグインキャッシュ** の3系統から登録されており、②③が旧版のまま取り残されていた。PreToolUse は**どれか1つでも deny すれば deny** になり、二重登録はフックの起動回数（＝時間）も倍にする。そこで②の登録を外し、**登録もフック本体もリポジトリ側を正本**とした。

- フック本体の正本: `.claude/hooks/block-honjin-git.mjs` / `block-honjin-git-core.mjs`（このリポジトリ）
- **プラグイン側の `PreToolUse` は空であるべき。** 配布元 `plugins/daimyo/hooks/hooks.json` もキャッシュ `~/.claude/plugins/cache/daimyo-marketplace/daimyo/<version>/hooks/hooks.json` も、本陣ガードを登録してはならない
- 確認方法（プラグインの再インストール・更新の後は必ず）:

  ```bash
  # キャッシュ側に block-honjin-git の登録が残っていないか（何も出なければよい）
  grep -rn "block-honjin-git" ~/.claude/plugins/cache/*/*/*/hooks/hooks.json
  ```

  加えて Claude Code の `/hooks` で PreToolUse を開き、本陣ガードが Bash・PowerShell に**1件ずつ**だけ並んでいることを目視する。

### 検証

登録を変えたら必ず次を走らせる:

```bash
# 判定の試験（本陣・worktree を一時ディレクトリに作って試すので、どこで実行してもよい）
node --test .claude/hooks/block-honjin-git.test.mjs

# 登録の静的診断（Claude Local hook: configured になること。旧 ps1 登録は legacy-ps1 と警告される）
node scripts/harness-doctor.mjs

# 起動時間の計測（試行数・p95・最大・15 秒超過件数。--impl both で ps1 版と並べて測れる）
node scripts/honjin-guard-bench.mjs --impl both --trials 30
```

静的診断と試験の合格だけでは、Claude Code が実際にフックを起動することまでは証明できない。登録を切替えたら、本陣で無害な変更系 git（例: `git checkout -b probe-should-be-denied`）を Bash と PowerShell の両ツールから1回ずつ打ち、どちらも deny されること・worktree では通ることを確かめる。

旧 PowerShell 版の試験（`.claude/hooks/test-block-honjin-git.ps1`）は切替期間の比較用に残している。全ケースは node 版の試験へ移してあり、CI は node 版だけを走らせる。

## C. dev サーバーは本陣と別 worktree で起動（任意・推奨）

画面確認用 dev サーバーを本陣と別ディレクトリで動かすと、本陣 HEAD が動いても表示が無傷。
`git worktree add .claude/worktrees/dev-main main` → そこで以下のように **検証用ポート（BE 8081 / FE 3001）** で起動する（本陣 8080/3000 と衝突しない。CLAUDE.md「常駐サーバーのポート規約」参照）:

```bash
# 検証用 worktree 内で
cd backend && ./gradlew bootRun --args='--server.port=8081' &
cd frontend && npm run dev -- --port 3001
```

詳細経緯: memory `feedback_branch_isolation` / `feedback_merge_gh_only_no_honjin_git`。
