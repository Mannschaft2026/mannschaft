# CLAUDE.md 詳細（経緯・実例・運用細目）

リポジトリ直下の `CLAUDE.md` は全セッション・全サブエージェントの文脈に毎回載るため、毎回守る命令形の規則と参照先だけを残している。規則そのものは `CLAUDE.md` が正本で、本書は経緯・実例・細目の置き場（規則の新設・変更はしない）。

## 1. 実行フロー ⑥⑦ を飛ばした事例

「⑥⑦を飛ばして戦役を閉じてはならない」の経緯。2026-09-09、戦役 CMP-260901-1538 を実機E2E・アリシゼーション未実施のまま閉じかけた。UI を含む PR で検分が導線欠陥を5件出していた。単体・IT・CI がすべて緑でも「画面から到達できない」類の欠陥は原理的に検出できない。

## 2. 費用の実測（文脈を短く保つ）

実測では費用の98%がプロンプトキャッシュで、出力は3%にすぎない。費用を決めるのはモデル単価や effort より「文脈の長さ × 往復回数」である。

## 3. 台帳 `docs/task-list.md` の編集規則の細目

要点は `CLAUDE.md`「台帳 `docs/task-list.md` の扱い」。台帳は索引 `docs/task-list.md`（前置き・規約のみ）＋月別 `docs/task-list/YYYY-MM.md`（ID の YYMM の月）＋ `docs/task-list/legacy.md`（旧形式 ID）の構成（CMP-261124-1222 で月別へ移行。旧配置は1ファイルの末尾追記が全 PR の衝突点だった）。さらに CMP-261124-1222 ④ で、行の追加・更新は月別ファイルを直接編集せず変更申告 `docs/task-list/changes/` で行う形へ移した（月別ファイルへの末尾追記どうしも merge queue では必ず衝突・脱落したため）。

- **worktree + PR で扱う理由**: 本陣の作業木は全セッションで共有されており、そこでの編集は隔離されない。別セッションが自分の版を先に commit すると、git の競合すら起こさずに自分の編集が消える（2026-08-14、CMP-028 の完了記録が実際にこの経路で消失した）。
- **採番手順**: ID は日時形式 `CMP-YYMMDD-HHMM`（JST）。`date '+%y%m%d-%H%M'` で生成し（例: `CMP-260819-2131`）そのまま使う。`git fetch` して最大番号を調べる手順は不要で、採番の衝突は原理的に起きない。旧・連番形式（`CMP-001`〜）の行はそのまま残すため台帳には両形式が共存する（既存行の ID は書き換えない）。
- **方式を変えた理由**: 旧方式（`origin/main` 上の最大 CMP 番号 +1）は、採番からマージまでの時間差の間に並行セッションが同じ番号を取るため衝突が常態化していた。2026-08-19 には1行の追加に対して採番を3度やり直した（CMP-050 → 102 → 110。いずれも待っている間に他セッションに取られた）。
- **変更申告にした理由**（追加は `node scripts/task-list-ledger.mjs add "<7列行>"`、更新は `update <CMP-ID> --set <列名>=<値>`。索引には CMP 行を置かない）: GitHub のサーバー側マージ（merge queue を含む）は `.gitattributes` の `merge=union` を尊重しないため、月別ファイルへ行を足す PR どうしは queue で必ず衝突し脱落していた。申告は PR ごとに別ファイル（`<CMP-ID>--<UTC>--<6桁乱数>.md`）なので衝突しない。台帳 bot の App で main へ直 push する案は、直 push のたびに merge queue の全 group が組み直されるおそれがあり採らなかった。月別ファイルへの反映は台帳 bot の畳み込み PR（`task-list-fold.yml`）だけが行い、人や足軽が月別ファイル・索引を直接編集すると PR ゲートと merge_group ゲートが赤にする（段3 から。旧手順の PR は台帳の自動修復が申告へ変換する）。
- **重複・食い違いの扱い**: 同じ ID への add は重複、同じ base からの update 2件は fork、base が実効行と合わない update は孤児で、いずれも構造検査・番人 `TaskListCmpIdDuplicateGuardTest`（`backend/src/test/java/com/mannschaft/app/common/architecture/`。新旧両形式・申告適用後）が CI で検出する。後から merge される側が直す: 孤児・fork は （施行前に分かれたブランチは、先に `git checkout origin/main -- .gitattributes` で台帳の `merge=union` を消して commit し、`git check-attr merge -- docs/task-list.md` で union でないことを確かめてから）`git merge origin/main` で最新 main を取り込んでから `node scripts/task-list-ledger.mjs rebase <自分の申告>` で base を現在の実効行に取り直し（古い作業木で rebase しても自分の木の上では連鎖して見えるため直らない。git の rebase ではない。内容が main 側の更新を消していないかは作者が確かめる）、ID の重複は新しい ID を採って add し直す。月別ファイル内の行の並びに意味は無い（実効台帳は ID→行 の対応で比べる）。
- **7列**: ID / 戦役 / 状態 / 依存 / 完了条件 / 証拠(PR/テスト) / 台帳。補足事項は新しい列を増やさず既存列（多くは「証拠(PR/テスト)」）へ畳み込む。セル内で本物の `|` を使う場合は `\|` へエスケープする（コードスパン内でも必要。GFM の表仕様ではコードスパン内の未エスケープ `|` も列区切りとして扱われる）。列数のズレは同じ番人クラスの `cmpIdの行は列数が7である()` が CI で検出する。
- **優先度**: 未完の行は状態セルの先頭に `P1`〜`P5` を必須とする（例: `P1 未着手`。完了・取り下げの行は不要。付け忘れは番人が CI で検出する）。基準は利用者への被害の大きさ: P1 認可漏れ・情報漏えい・データ破損/消失・課金誤り / P2 主要機能が動かない・到達不能 / P3 機能の不備・誤表示（回避策あり） / P4 技術負債・番人・性能・基盤・CI / P5 軽微な見た目・将来構想・調査メモ。P1 から順に片付ける。詳細は `docs/task-list.md` 冒頭「優先度」節。

## 4. 横展開型の戦役における担当重複の実例

行動規則は `CLAUDE.md`「横展開型の戦役における担当重複の防止」。実例: CMP-056 で2度発生。①第1群3ドメインを実装したが並行セッションが先に着地しており最新 main 取込みで差分ゼロ、②第2群4バッチは着手宣言前に他 PR が完了済みで断念。移設元クラスへの `publishEvent` grep で「未変換」と誤判定したことも一因。足軽2体ぶんの実装と CI 数周を空費した。

## 5. 障害対応の原則の実例

2026-04-10: loading止まりをタイムアウト追加で誤魔化さず、実機再現→Flyway SQLバグ発見→未実装API追加まで遡って根治した。

## 6. Stripe 公式スキル（`.agents/skills/` 配下）

Stripe が公式に配布している Agent Skills をリポジトリに同梱している。**決済・Connect・サブスクリプション・税・Webhook 署名に関わる実装やレビューの際は、記憶や推測に頼らずこれらを引くこと。**

| スキル | 用途 |
|---|---|
| `stripe-best-practices` | 統合方針の判断（API 選定・Connect 構成・課金・税・セキュリティ）。`payments` / `connect` / `billing` / `security` / `tax` / `treasury` の分野別参照資料を持つ |
| `stripe-docs` | Stripe ドキュメント・API リファレンスの検索（`curl` や WebFetch より優先） |
| `upgrade-stripe` | API バージョン・SDK の移行手順 |
| `connect-recommend` | Connect の課金パターン・ダッシュボード構成の選定 |
| `connect-required-verification-information` | Connect アカウントの本人確認（KYC）必要項目 |
| `stripe-apps` | Stripe App（ダッシュボード拡張）の開発 |
| `stripe-directory` / `stripe-projects` | 外部サービスの選定・払い出し |

スキルの実体は `.agents/skills/` に入っているが、**クローン直後は `.claude/skills/` のリンクが無いため呼び出せない**（リンクは `core.symlinks=false` の都合でコミットしていない）。必要になったら `npx skills add https://docs.stripe.com` を再実行してリンクを張り直すこと。

## 7. DeepSeek 用スキル（`deepseek:` 名前空間）

DeepSeek プロバイダでセッションを起動している場合、`/deepseek:軍議` `/deepseek:出陣` 等の `deepseek:` プレフィックス付きスキルが使える。

- 本文中のモデル名が **Pro**（Opus相当）/ **Flash**（Sonnet/Haiku相当）表記に置き換わっている
- Agent ツールの `model` パラメータは tier 識別子（`opus`/`sonnet`）のままで、MulmoTerminal の provider 機能が環境変数経由で DeepSeek の実モデルに自動解決する
- 元の `/軍議` `/出陣` もそのまま使える（プロバイダ自動変換のため）。`deepseek:` 版は人間向けの可読性向上が目的

## 8. WSL検証資産の完了ゲート

新たなLinux/WSL検証コピーは `node scripts/verification-run.mjs --source <clean Git root> --evidence-dir <新規外部dir> -- <command>` を共通入口とする。完了時は `--check` の要処置を確認し、自身のコピー・専用cache・配布物・起動プロセス・検証コンテナ/専用volumeを所有確認して撤去する。必要証跡は正本へ確定し、ローカル重複raw・全量archiveを残さない。中断保持は所有者・用途・理由・再確認期限・再開条件を記録する。SIGKILL/ホスト障害の残存、管理外の既存コピーは無差別削除しない。詳細は [worktree運用](worktree_operations.md#wsl検証コピーの寿命管理)。

## 9. ポート規約の表

本陣と検証・E2E 用 worktree でポートを分ける（奪い合い事故防止。worktree=ディレクトリ隔離、ポート=リソース隔離）。

| サービス | 本陣 | 検証用 worktree | 備考 |
|---|---|---|---|
| Spring Boot API | 8080 | 8081 | 検証用は `--args='--server.port=8081'` |
| Nuxt dev server | 3000 | 3001 | 検証用は `npm run dev -- --port 3001` |
| MySQL 8.0 | 3306 | — | コンテナ名: `mannschaft-mysql` |
| Valkey (Redis互換) | 6379 | — | コンテナ名: `mannschaft-valkey` |

## 10. カスタムスキル一覧（CLAUDE.md から削除した旧表・逐語）

スキル一覧はハーネスが別途文脈に載せるため CLAUDE.md からは削除した。旧表を用途欄ごとそのまま記録する。

| スキル | 用途 |
|---|---|
| `/陣立て` | 開発環境の起動（WSL2 + Docker + ビルド確認）|
| `/月番` | 指定月（`YYYY-MM`）の未着手 CMP を選び、軍議からアリシゼーションまで通して台帳を「完了」にする |
| `/陣触れ` | フロントエンド（Nuxt）開発サーバー起動 |
| `/伝令` | Spring Boot起動 + swagger.json取得 |
| `/軍議` | 設計・タスク分解＋受け入れ条件の列挙 |
| `/試練` | テスト先行（受け入れ条件から red テスト作成） |
| `/出陣` | 実装実行（試練を green 化） |
| `/検分` | コードレビュー・品質チェック＋トレーサビリティ照合 |
| `/大賢者` | 頼まれた作業の実行、繰り返し役立つ手順のスキル化、わかりにくいことの解説、設計判断・原因特定・合否判定の論証と検算（軍議・検分では毎回） |
| `/早馬` | 緊急バグ修正 |
| `/巡回` | ビルド・テスト監視 |
| `/撤収` | 開発環境の終了 |
| `/実機` | 実機E2E（ユーザー視点・モックなし。ロール横断必須） |
| `/アリシゼーション` | 住民として触り回り、決めたシナリオでは出ない欠陥（導線欠落）を掘る。実機E2E の後に必ず実施 |
| `/凱旋` | 検分→CI緑裏取り→merge queue 投入→MERGED 確認を一気通貫（`--admin` は queue 障害時のみ・マスター確認必須。[merge_queue_operations.md](merge_queue_operations.md)） |
| `/物見` | CI/PR 戦況の低頻度・単発確認（ポーリング枯渇回避） |
| `/陣払い` | 古い足軽 worktree の一括掃除 |
| `/OpenJDK整理` | メモリ常駐JVM（Gradleデーモン等）の実測→残骸のみ停止 |
| `/統一` | デザイン統一（共通コンポーネントへ直書きUIを寄せる） |
| `/手助け` | 指定ページに「使い方モーダル」を作成 |
| `/手助けモーダル` | ダイアログ画面に使い方ガイドを付与 |
| `/引継` | セッション引き継ぎ書を生成（中断時の引き渡し） |
| `/絵図` | 設計書の要否精査→作成/修正→2度精査 |

## 11. 再配置の対応（2026-11 圧縮時）

- 「本陣で直接作業しない／main 直接コミット禁止」は旧 CLAUDE.md の5か所（作業開始前の必須確認・大名システム・Git運用ルール・禁止事項・本陣保護フック）に重複していたため、`CLAUDE.md`「作業開始前の必須確認」に一本化し、他は参照に置換した。
- 「worktree クリーンアップ」節は「例外」節の末尾へ統合した。

## 12. よく使うコマンド（旧 CLAUDE.md の節）

```bash
cd frontend && npm run dev          # フロントエンド開発サーバー
cd backend && ./gradlew build       # バックエンドビルド（テスト込み）
cd backend && ./gradlew test        # バックエンドテストのみ
docker-compose up -d                # Docker起動
cd frontend && npm run test:unit    # フロントエンド ユニットテスト
cd frontend && npm run test:e2e     # フロントエンド E2Eテスト
cd frontend && npm run lint         # フロントエンドlint
```

`docs/features` の手描き E-R 図は設計意図、`docs/architecture/er/` は現実のスキーマ（自動生成）。テーブル設計・ドメイン境界・既存テーブル把握の前に後者を見る。
