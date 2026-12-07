# CMP-261022-0924 広告キャンペーン詳細の共有指標・表の検証

実装 [PR #5378](https://github.com/Mannschaft2026/mannschaft/pull/5378) は 2026-12-06 16:18 JST にマージキュー経由で main に反映された。検証対象の PR head は `538443a4d481187313f02569eef3a05d2c51466a`、マージコミットは `f8ee42980376d179a846a686ac98dfb36686ea47`。本記録は本番への反映を示さない。

## 正本と受け入れ条件

正本は [2026年10月タスク台帳の CMP-261022-0924](../task-list/2026-10.md)。親 CMP-261014-2035 から切り出した共有部品だけが対象。PRの変更9ファイルは `CampaignMetricsCards.vue`、`CampaignDataTables.vue`、`CampaignPerformanceLocale.spec.ts`、および ja/en/de/es/ko/zh の `advertising.json`。親のヘッダーやページ固有表示、別課題の LINE/SNS には変更なし。

| 条件 | 確認結果 |
| --- | --- |
| 共有2部品の可視固定文言を6言語化し、チームと組織で切替に追従 | 24キーを6言語で突合し、補間パラメータも一致。stub ではなく実際のカード・表を一度マウントして言語を切り替える回帰試験。両経路で実子を実機表示。 |
| 0・null・空配列・CPM/CPC・コンバージョン・ベンチマーク有無 | 実子部品の回帰で確認。表示条件、動的APIデータと勝者表示の既存挙動も確認。 |
| 長い翻訳で360/390pxの欠け・横パンなし | 合成データを実APIから取得する Chromium でチーム・組織各5組、計10組。全組で3表・見出し・日付と金額を確認。 |
| 既存数値・通貨・API契約・認可を維持 | 数値と円の表記は実子の回帰と実機で確認。APIや認可実装に差分なし。一般メンバー・別所属管理者 × 両経路の4試験すべて403。 |

## 回帰・通常CI

`CampaignPerformanceLocale.spec.ts` の RED は修正前の期待した3件失敗。英語へ切替後も `インプレッション` や日次／クリエイティブ／セグメント見出しが日本語のままだった。最終候補の GREEN は Vitest v4.1.11、4ファイル104件成功。対象の ESLint も成功。Nuxt の既存重複import警告はあったが試験失敗はない。

PR head 完全一致の通常ワークフローはいずれも attempt 1 / success。[Frontend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47590653107)・[Frontend E2E（smoke）](https://github.com/Mannschaft2026/mannschaft/actions/runs/47590653019)・[Backend PR Check](https://github.com/Mannschaft2026/mannschaft/actions/runs/47590653024)・[軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47590653067)・[OpenAPI Drift](https://github.com/Mannschaft2026/mannschaft/actions/runs/47590653043)・[ER Drift](https://github.com/Mannschaft2026/mannschaft/actions/runs/47590653069)・[Lighthouse](https://github.com/Mannschaft2026/mannschaft/actions/runs/47590653185)・[Task-List Gate trigger](https://github.com/Mannschaft2026/mannschaft/actions/runs/47594541472)。PRに出た実行10チェック成功、条件付き4チェックskip。Backendの sharded test／ArchUnit／Non-JST と main push 専用のDocker検証は未実行で、通常CIは以下の課題専用実機や探索の代用ではない。

## 課題専用の実機（2026-12-05 JST）

同じ SHA を転記した隔離チェックアウトの FE/BE と合成専用 MySQL/Valkey を使用。実際の認証・API・Chromium で確認。ロケールとページ遷移を試験側で設定した再現可能なマトリクスであり、下段の自然導線探索とは別。

| 経路 | ja | de | es |
| --- | --- | --- | --- |
| TEAM | 390px | 360px / 390px | 360px / 390px |
| ORGANIZATION | 390px | 360px / 390px | 360px / 390px |

10組すべてで viewport / document / body 幅が一致。全3表の scroll/client 幅は360pxで286/286、390pxで316/316。各組で見出しのクリップは0、日付と円金額は各1行。合成キャンペーンのデータを表示し、一般メンバーと別所属管理者は各2経路で403、キャンペーン見出しなし。ランナーの exact-head レシートは exit 0 / checkout removed。

## 4役の独立探索（2026-12-06 JST）

同じ head の別隔離環境で、役ごとに独立したブラウザーコンテキストを使った。自然導線と補足確認を分ける。下の ja/de/es は画面表示の実測であり、試験前の設定値を画面表示とみなさない。

| 役 | 通常の操作・メニューで観測 | 補足・限界 |
| --- | --- | --- |
| 対象チームの管理者 | de/360px の詳細で固定ラベル・表・CSVを確認。一覧の詳細アイコンは名称がなく発見しづらく、長い独語見出しは折り返した。 | 発見性は別範囲。ドイツ語の折返しとクリップ／横パンは区別。 |
| 対象組織の管理者 | 組織メニューの広告主管理→キャンペーン→詳細で指標・表を観測。認証前ログイン画面に es が出たが、認証後の自然導線の詳細は ja/390px。 | 補足の合成fixture直URLで詳細を再確認したが、独立探索で es の組織詳細を達成したとは数えない。組織 de/es の詳細表示は別の Chromium プロファイル設定試験で検証。 |
| 一般メンバー | ja の通常メニューに広告統計入口なし。 | 補足の直URLはチーム・組織の両方で汎用取得エラー。広告名・統計なし。 |
| 別所属の管理者 | 対象スコープへの正規導線・表示成功を証拠にはしていない。 | 補足の対象両scopeで performance / creatives / breakdown が各403（計6応答）。組織側で共通取得エラーを観測し、広告名は表示されなかった。 |

2回目は4役のコンテキスト閉鎖後、専用FE/BE、MySQL/Valkeyを停止。4ポートの待受・所有コンテナは0、認証用envとfixtureは削除済み。ランナーの子処理は exit 0。実行後に出現した同UIDプロセスの参照確認が権限拒否となったため、外側ランナーは専用コピー2.4 GiBを保持し、`--check` 再確認も「要処置」。当該プロセスや他所有資産には触れていない。外側ランナーの完全撤収成功とは扱わない。

## 証拠の来歴

原資料は作業中のアクセス制限付きローカル証跡。合成データやログイン画面の未加工スクリーンショット、URL、資格情報は公開用ファイルへ転載しない。参照すべき原資料を区別するため、本記録の JSON の `localEvidenceDigests` にハッシュを収録した。GitHub の CI は head SHA まで照合している。マージ後に PR head と main のマージコミットを確認した。
