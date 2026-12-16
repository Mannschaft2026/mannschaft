# CMP-261001-1032 Billing Center の390px検証

[実装PR #5487](https://github.com/Mannschaft2026/mannschaft/pull/5487) は 2026-12-08 18:08 JST にマージキュー経由で main に反映された。検証対象は PR head `2bd0201797ff2f71d13a2402b756d729771f4c3d`、main 上のマージコミットは `6b025acb73a50d3fad6f087288c9061b3b71a47e`。本番への反映は本記録に含めない。

## 正本と対象差分

[2026年10月台帳の CMP-261001-1032](../task-list/2026-10.md) は、390×844で「使い方」が1行、Billing Center の操作要素が44px以上（例外があれば根拠明記）を要求する。元報告は共通アイコン2つ、プラン一覧リンク、ガイドボタンの4点を挙げていた。

このPRで直したのは、組織スコープのプラン一覧リンクのタップ領域のみ。差分は `BillingManagePanel.vue` のリンククラスと、`BillingManagePanel.spec.ts` の対応回帰。既存の共通ヘッダー、ガイド、支払い・契約の導線、API・認可実装の変更はない。既存の他操作は現行候補の実機で再測定した。全幅・全言語・全権限のアクセシビリティ監査を意味しない。

## 回帰と通常CI

- 旧・新のリンク単体を390pxのChromiumで比較し、ja/de とも高さ16px→44px。これは幾何の対照で、Nuxt設定が不足した初期Vitestの実行失敗を機能REDとしては扱わない。
- Vitest 1ファイル6件成功。新規回帰は組織スコープとslugを維持したhref、および領域用クラスを確認。対象ESLint・差分チェック成功はPR記録による。
- exact head の attempt 1 / success を確認。[Frontend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47850486277)・[Frontend E2E smoke](https://github.com/Mannschaft2026/mannschaft/actions/runs/47850486370)・[Backend PR Check](https://github.com/Mannschaft2026/mannschaft/actions/runs/47850486464)・[軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47850486556)・[OpenAPI Drift](https://github.com/Mannschaft2026/mannschaft/actions/runs/47850486409)・[ER Drift](https://github.com/Mannschaft2026/mannschaft/actions/runs/47850486482)・[Lighthouse](https://github.com/Mannschaft2026/mannschaft/actions/runs/47850486254)・[最新Task-List Gate trigger](https://github.com/Mannschaft2026/mannschaft/actions/runs/47953543409)。PR集約では10成功、4条件skip（Backend shards / ArchUnit / Non-JST / main push専用Docker）。通常CIを以下の課題専用実機の代わりにはしない。

## 実機と受け入れ条件

同じSHAの実Nuxt・Java、隔離MySQL Community 8.0.46／Valkey、実API／Chromium、合成専用データ。旧PR記載の合成APIだけの試験とは別。日本語とドイツ語を390×844で測定した。

| 操作または確認 | ja | de |
| --- | ---: | ---: |
| `使い方` / `Anleitung` | 1行、86×44 | 1行、99.28×44 |
| プラン一覧リンク | 130.41×44 | 134.03×44 |
| グローバル・組織メニュー、通知 | 各44×44 | 各44×44 |
| ベータ特典ガイド | 128×44 | 99.28×44 |
| プラン変更 | 134×44 | 110.70×44 |
| プラン解約・アドオン解約 | 各78×44 | 各81.17×44 |
| 戻る | 60.02×44 | 73.80×44 |
| ガイド閉じるアイコン（静止後） | 44×44 | 44×44 |
| ガイドのフッター閉じる（静止後） | 98.03×44 | 117.61×44 |
| document clientWidth / scrollWidth | 390 / 390 | 390 / 390 |

測定した操作に44px未満の例外はない。ガイド入場途中の矩形は最終判定から除外し、別試験の安定時矩形・恒等transform・computed minWidth/minHeight 44pxを採用した。先行の実ブラウザは1件合格、安定時検査は別に1件合格。リンクは組織スコープを維持したまま正規プラン一覧へ遷移し、課金サマリとカタログの実GETは200。空の投影と契約ありの表示を区別。

再試行を含む。初回はコールド起動中に権利GETまで到達せず、2回目はPrimeIconsの字形を含むアクセシブル名とテストの完全一致条件だけが合わなかった。実hrefと表示翻訳を照合するようテストを直し、製品コードは変更せず最終合格を得た。

## 3役の独立探索と認可

| 役 | 独立した閲覧で確認 | 補足実API・範囲 |
| --- | --- | --- |
| 対象組織の管理者 | 別コンテキストで課金を閲覧し、ガイド開閉・プラン一覧への通常遷移を確認。 | ja/de 実機でサマリ200、契約内容と管理操作を表示。操作は実行していない。 |
| 対象組織の一般会員 | 別コンテキストで課金を閲覧し、ガイドの静止後操作を確認。 | 同じ契約の閲覧は200。プラン変更・プラン解約・アドオン解約はDOMに存在しない。 |
| 別組織の管理者 | 本人管理の組織で設定から課金・プラン管理へ進み、リンクを確認。自身の組織一覧からは対象組織へ辿れなかった。 | 既知の公開入口による補足では公開情報200、請求メニューなし。保護された請求GETは403、契約投影と管理操作は非表示。自組織の課金200、対象組織管理者の陽性対照あり。別テナントの自動実ブラウザ確認も1件合格。 |

外部決済鍵・本番データを使っていない。決済SDK・外部フォントは接続前に遮断。課金系書込み要求は0、先行環境では契約レコードの前後同一を確認。実支払い・実際の変更／解約は未実施。

先行・後発それぞれの撤収記録で、専用FE/BEの待受停止、隔離MySQL/Valkey、資格ファイル、専用コピーとJARの撤収を確認した。原資料のハッシュは証拠JSONに保持し、ローカル資格・合成レコードの生値・画面画像は転載しない。
