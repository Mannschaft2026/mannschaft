# 横断課題正本（task-list.md）

## 位置づけ（二層構造）

Mannschaft の「タスクの地図」は二層で構成する。

- **戦役台帳**（`.claude/campaigns/*.md`）＝ 1戦役内の詳細地図（受け入れ条件・隊ごとの branch/worktree/PR進捗）。`.gitignore` 済みでローカル限定・**戦役が完全に完了したら削除**する揮発的なファイル。雛形は `.claude/campaigns/_TEMPLATE.md`。
- **台帳（`docs/task-list.md` の索引＋ `docs/task-list/` の月別ファイル）** ＝ 戦役をまたぐ横断の正本。git 追跡・永続。**行の粒度は戦役単位**（1戦役＝1行）。本ファイルは索引（前置きのみ）で、表の行は持たない。

戦役台帳が「今この瞬間の詳しい地図」だとすれば、本台帳は「全戦役を見渡す目次」にあたる。**タスク単位（AC単位・隊単位）までは書かない**こと。それは戦役台帳の役割であり、ここに書くと二重管理になり必ずどちらかが陳腐化する。

### 更新タイミング

1. **戦役の開始時**（`/軍議` で御裁可が下りたタイミング）— 新しい行を **申告で追加する**: `node scripts/task-list-ledger.mjs add "| CMP-YYMMDD-HHMM | 戦役 | P3 未着手 | … |"`（7列行を1つ渡す。`docs/task-list/changes/` に申告ファイルが1つできるので、それをコミットする）。
2. **`/検分`・マージ時** — 該当行の「状態」「証拠(PR/テスト)」を **申告で更新する**: `node scripts/task-list-ledger.mjs update <CMP-ID> --set 状態="P2 実装中" --set 証拠="…"`（列名は ID / 戦役 / 状態 / 依存 / 完了条件 / 証拠(PR/テスト)〔別名 証拠〕/ 台帳）。
3. **戦役が完全に完了したら** — 状態を「完了」にして、行はその月のファイルに残す（移動も削除もしない。横断の履歴として残す。旧「完了アーカイブ」節は月別移行で廃止した）。
4. **作業中に新しい問題を発見したら** — 既存行への追記でごまかさず、**必ず新しい行として登録する**。発見の経緯がわからなくなるため。

### ID の採番（日時形式）

新しい行の ID は**日時形式 `CMP-YYMMDD-HHMM`（JST）**とする。`date '+%y%m%d-%H%M'` で生成し（例: `CMP-260819-2131`）、そのまま使う。**`git fetch` して最大番号を調べる手順は不要**であり、採番の衝突は原理的に起きない。

旧方式（`origin/main` 上の最大 CMP 番号 +1）は、採番からマージまでの時間差の間に並行セッションが同じ番号を取るため衝突が常態化していた（2026-08-19 には1行の追加に対して採番を3度やり直した）。**旧・連番形式（`CMP-001`〜）の既存行は一切書き換えない**ため、本ファイルには両形式が共存する。

**行の追加・更新は、月別ファイルを直接編集せず、CLI で変更申告を作ること**（`node scripts/task-list-ledger.mjs add` / `update`。CMP-261124-1222 ④）。申告は `docs/task-list/changes/<CMP-ID>--<UTC yyyymmddThhmmssZ>--<6桁乱数>.md` の2行ファイル（1行目 `<!-- ledger-change v1 op=add|update id=… base=none|sha256:… -->`、2行目 完全な7列行）で、PR ごとに別ファイルになるため merge queue で衝突しない。update の `base` は更新前の実効行の sha256 で、同じ行への更新は base の連鎖でつながる。読む側（構造検査・PR ゲート・Java 番人・render 等）は月別ファイルに未畳み込みの申告を適用した**実効台帳**を読む。申告は**追加のみ**（作った申告の改変・削除は PR ゲートが赤にする。内容を変えるなら新しい update 申告を足す）。行の削除の申告は無い（行は消さない）。

- **月別ファイルの直接編集は禁止**（段3 から PR ゲートと merge_group ゲートが赤にする。月別ファイルを変えてよいのは台帳 bot `mannschaft-ledger-bot[bot]` の畳み込みだけ）。本ファイル（索引）は前文（規約）なら編集してよいが、CMP 行は置けない（構造検査が赤）。直接編集してしまったときの直し方: ① `git add -N docs/task-list/`（未追跡の新しい月別ファイルも差分に含める）のあと `git diff $(git merge-base HEAD origin/main) -- docs/task-list/ ':!docs/task-list/changes/' > ../台帳の直接編集.diff` で分岐点からの月別ファイルの差分（未コミットの編集も含む。申告は除く）を作業木の外へ保存し、`test -s ../台帳の直接編集.diff` で保存できたことを確かめる → ② PR で新設した（分岐点に無い）月別ファイルだけ `git rm -f -- docs/task-list/<新設した YYYY-MM>.md` で消す → ③ 既存の月別ファイル・legacy は分岐点の版に戻す: `git checkout $(git merge-base HEAD origin/main) -- docs/task-list/<既存の YYYY-MM>.md docs/task-list/legacy.md`（分岐点にある月別ファイルだけ。`docs/task-list/` 全体は戻さない。手元の申告まで消える。索引 `docs/task-list.md` は CMP 行を含まないので戻さず、前文の編集は残す）→ ④ `.gitattributes` を main の版に揃える（施行前に分かれたブランチには台帳の `merge=union` が残っていて、そのまま取り込むと索引の同じ規約行の両方の版が黙って残る。PR で `.gitattributes` を変えているなら台帳の `merge=union` の指定だけを消す）: `git checkout origin/main -- .gitattributes` のあと `test -z "$(git check-attr merge -- docs/task-list.md docs/task-list/legacy.md | grep union)"` で union でないことを確かめる → ⑤ 取り消すコミット済みの差分・`.gitattributes` の変更がある場合だけ commit する: `git diff --cached --quiet || git commit -m "台帳の直接編集を取り消す"`（どちらも無ければ何も commit しない） → ⑥ `git merge --no-edit origin/main` で最新 main を取り込む（main の月別ファイルを直接 checkout すると、分岐後に main が畳み込んだ行まで PR の差分になり赤のまま）→ ⑦ 保存した差分の行を申告にする。行ごとに三者（分岐点＝保存した差分の `-| CMP-…` 行、main＝取り込み後の現在行〔`node scripts/task-list-ledger.mjs effective` の出力で見る〕、PR＝保存した差分の `+| CMP-…` 行）を比べる: main と PR が同じ結果なら申告不要／main が分岐点のままなら PR の値で申告／三者が異なるなら main の変更を落とさないよう手で統合した値で申告。申告は `node scripts/task-list-ledger.mjs add "<7列行>"`（新しい ID）/ `update <CMP-ID> --set <列名>=<値>`（現在行から変える列だけ）で申告にする。旧単一ファイル配置のブランチの直し方（`docs/task-list/` に月別ファイルが無い、月別移行より前に分かれたブランチ。自動修復の対象になれば bot が申告へ変換する）: ① `git diff $(git merge-base HEAD origin/main) -- docs/task-list.md > ../台帳の直接編集.diff` で分岐点からの `docs/task-list.md` の差分（未コミットの編集も含む）を作業木の外へ保存し、`test -s ../台帳の直接編集.diff` で確かめる → ② `git checkout $(git merge-base HEAD origin/main) -- docs/task-list.md` で分岐点の版に戻す（旧配置の索引の前文の編集は、取り込み後の新しい索引へ手で移す）→ ③ `.gitattributes` を main の版に揃える（施行前に分かれたブランチには台帳の `merge=union` が残っていて、そのまま取り込むと索引の同じ規約行の両方の版が黙って残る。PR で `.gitattributes` を変えているなら台帳の `merge=union` の指定だけを消す）: `git checkout origin/main -- .gitattributes` のあと `test -z "$(git check-attr merge -- docs/task-list.md docs/task-list/legacy.md | grep union)"` で union でないことを確かめる → ④ `git diff --cached --quiet || git commit -m "台帳の直接編集を取り消す"` → ⑤ `git merge --no-edit origin/main` で新配置の main を取り込む → ⑥ 保存した差分の行（行内の相対リンク `evidence/` は `../evidence/` に直す）を申告にする。行ごとに三者（分岐点＝保存した差分の `-| CMP-…` 行、main＝取り込み後の現在行〔`node scripts/task-list-ledger.mjs effective` の出力で見る〕、PR＝保存した差分の `+| CMP-…` 行）を比べる: main と PR が同じ結果なら申告不要／main が分岐点のままなら PR の値で申告／三者が異なるなら main の変更を落とさないよう手で統合した値で申告。申告は `node scripts/task-list-ledger.mjs add "<7列行>"` / `update <CMP-ID> --set <列名>=<値>` で申告にする。旧手順で月別ファイル・索引に行を書いた PR は、台帳の自動修復（`task-list-conflict-autofix`）が行の追加・更新を申告へ変換し、月別ファイルを main の内容に戻す merge commit を push する（行の削除・月別ファイルの行以外の変更・main と三者で食い違う更新は変換せず PR にコメントする）。
- **重複・食い違いの扱い**: 同じ行への update が同じ base から2件以上あると **fork**、base が実効行と合わない update は **孤児**、既にある ID への add は **重複** で、いずれも構造検査が赤にする（ファイル名つきで報告）。後から main に入る側が直す: 孤児・fork は、まず `git fetch origin` → （施行前に分かれたブランチは、先に `git checkout origin/main -- .gitattributes` で台帳の `merge=union` を消して commit し、`git check-attr merge -- docs/task-list.md` で union でないことを確かめてから） `git merge origin/main` で最新 main を取り込み、それから `node scripts/task-list-ledger.mjs rebase <自分の申告>` で base を現在の実効行に取り直し（古い作業木のままでは自分の木の上で連鎖して「取り直し不要」と出るが、PR ゲートは最新 main との仮想マージで判定するので赤のまま。rebase は最新 main と食い違えば警告する）、内容（2行目）が main 側の更新を消していないか作者が確かめる（rebase は申告の取り直しで、git の rebase ではない）。ID の重複は新しい ID を採って add し直す。
- **置き場所**: 申告の add は ID の月（`CMP-YYMMDD-HHMM` の YYMM）の月別ファイル `docs/task-list/YYYY-MM.md` に入り（無ければ畳み込み時に雛形で作る）、旧形式 ID（`CMP-003` 等）の行は `docs/task-list/legacy.md`。本ファイル（索引）には CMP 行を置かない（置くと構造検査が赤になる）。月別ファイル内の行の並びに意味は無い（実効台帳は ID→行 の対応で比べる）。
- **畳み込み**: 台帳 bot（`.github/workflows/task-list-fold.yml`・`scripts/task-list-fold.mjs`）が未畳み込みの申告を月別ファイルへ反映し申告を消す畳み込み PR を作る（開いている畳み込み PR は常に1本。fork を含む行は畳み込まない）。畳み込みの前後で実効台帳は変わらない。重複 ID は番人 `TaskListCmpIdDuplicateGuardTest` が CI で検出する（新旧両形式・全ファイル横断・申告適用後）。

### 優先度（P1〜P5・状態列の先頭に必須）

**未完の行は、状態セルの先頭に優先度 `P1`〜`P5` を必ず付ける**（例: `P1 未着手`、`P3 保留（理由…）`）。完了・取り下げ・重複・不要の行には付けなくてよい。新規起票でも必須で、付け忘れると番人 `TaskListCmpIdDuplicateGuardTest` が赤になる。基準は**利用者への被害の大きさ**。

| 優先度 | 基準 |
|---|---|
| P1 | 認可漏れ・情報漏えい（存在オラクルを含む）・データ破損や消失・課金や金額の誤り |
| P2 | 主要機能が動かない、または画面から到達できない（回避策なし） |
| P3 | 機能の不備・誤表示・未実装（回避策あり） |
| P4 | 技術負債・番人テスト・性能・開発基盤・CI・運用インフラ |
| P5 | 文言や見た目の軽微な崩れ・将来構想・調査メモ・方針の検討 |

**重要なもの（P1）から順に片付ける。** 着手する行を選ぶときは、P1 → P2 → … の順に取る。

---

## 状態の語彙（戦役単位）

戦役台帳側の隊単位語彙（未着手/実装中/commit済/PR作成/CI緑/MERGED）とは別に、本ファイルは**戦役単位**で以下の語彙を使う。

| 状態 | 意味 |
|---|---|
| 未着手 | まだ着手していない |
| 設計中 | 軍議・設計書作成中。実装コードはまだ無い |
| 実装中 | コーディング中（PR未マージ含む） |
| 実機検証待ち | CI は緑だが、実機（ユーザー視点・モックなし）での動作確認がまだ済んでいない |
| 完了 | 実機検証まで済み、証拠（差分・テスト件数・実機ログ等）で裏取り済み |
| 保留 | 外部前提・承認・法務整備待ちにより、未完了の残作業を再開条件付きで待機。理由と再開条件を証拠欄に明記する |
| 凍結 | 方針判断により意図的に一時停止。放棄ではない |

**「実装済み」と「実機検証待ち」を混同しないこと。** CI が緑であることは、コードがコンパイルでき単体/結合テストを通過した証拠にはなるが、実機で実際に動く証拠にはならない（本プロジェクトでは FE の CI は vitest を実行していない等、CI 緑と実質緑が乖離するケースが実際に存在する）。実機確認前の戦役を「完了」と書かないこと。

**完了は自己申告で判定しない。** 「終わったはず」という報告だけで「完了」に書き換えず、差分（PRのdiff）・テスト件数（シャードXMLなどの実測値）・実機ログ（スクリーンショット・実APIレスポンス等）のいずれかの証拠を「証拠(PR/テスト)」列に記録できて初めて「完了」とする。

### 台帳の置き場（月別ファイル）

- 行は `docs/task-list/YYYY-MM.md`（月は ID の YYMM。例: `CMP-261124-1222` → `docs/task-list/2026-11.md`）と `docs/task-list/legacy.md`（旧形式 ID）にある。索引（本ファイル）には月の一覧を置かない（月が変わるたびに共有ファイルを書き換えないため）。`docs/task-list/` を見ること。
- 全体を表で見る: `node scripts/task-list-ledger.mjs render [--open] [--priority P1] [--month 2026-11]`（全ファイル合わせた表を標準出力へ。0件は空表）。
- 未畳み込みの申告を含めた実効台帳を見る: `node scripts/task-list-ledger.mjs effective [--json]`（`render` も実効台帳を表にする）。
- 旧手順（本ファイルや月別ファイルに行を直接書く形）で書かれた PR: 台帳の自動修復 Action が、月別ファイル・索引を直接編集した bot 以外の PR を（衝突やマージ待ちの意思に関係なく）選び、行追加・行更新を申告へ変換して月別ファイル・索引を main の内容に戻す。`no-ledger-autofix` ラベル付き・自動で変換できない差分（行削除・前置き変更・三者相違）は、PR のコメントに従って手で `add` / `update` の申告に直す。
- 月別ファイル内の相対リンクは `../evidence/<CMP-ID>.json` の形にする（`docs/task-list/` から見た相対 path）。
- 台帳列（各行の最終列）はローカル限定（`.gitignore` 済み）のファイル名を指すため、clone 直後の環境や worktree には存在しない。`—` は「まだ台帳を作っていない」の意。戦役の再開時に台帳ファイルを作成したら、この列にファイル名を書き足すこと。

---
