# CMP-261006-1342 の移行検証

実装は [PR #7068](https://github.com/Mannschaft2026/mannschaft/pull/7068) の `f7b4c9fcebf83dde876c2af194d10084b8346885`。先行する台帳登録 [PR #7045](https://github.com/Mannschaft2026/mannschaft/pull/7045) の main 反映後に作成した。別担当が本番コードの最終差分の依存範囲、optional 依存の各プラットフォーム向け解決、補正の撤去範囲、JSON-LD のエスケープ、型検査とテストを検分した。その後のテストと CI 設定の差分も別担当が検分した。追加の修正指摘はなかった。

## 依存とビルド

- Node 22.23.2 / npm 10.9.8。Nuxt 4.7.1、DevTools 4.4.0、Vite 8.4.6、Nitro 2.14.0。Linux glibc と Docker Alpine でクリーンインストールから `nuxt prepare` まで成功した。本番相当と通常の開発起動で DevTools は無効。設定を有効化した一時検証環境では公式 DevTools が起動した。
- DevTools の simple-git 向け補正を、スクリプト・postinstall・Docker・専用 CI テストから外した。Nitro の Windows 向け補正は上流修正を確認して撤去し、MLly の版・ハッシュ検証付き補正を残した。既存の監査ゲートは high/critical 0 件。optional 依存は 236 項目（うちプラットフォーム指定 230）を照合し、欠落・版の不一致は 0 件。軽量 CI が検出した旧パス 64 件の内訳は配置変更 54、依存撤去 10。PR 本文に確認結果を記載して、この PR に `ALLOW_LOCKFILE_SHRINK` を付けた。Alpine と glibc の検査を再実行した。[軽量 CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/53038905663)
- Windows でクリーンインストール、補正の回帰テスト、本番 SSR ビルド、`/login` の HTTP 200 とメール欄、DevTools の 2 ルートの HTTP 404 を確認した。Windows ワークフロー撤去後の `f4628a088` は検証時の frontend / backend tree と git オブジェクト ID が一致する。`f4628a088` から実装最終 SHA までの差分は Playwright spec 3 ファイル、単体テスト 11 ファイル、Vitest 設定、CI 設定のみ。[Windows CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/53000072205)
- Alpine の本番 SSR イメージは、ranch 配布ファイル 6,750 件の検査を通過し、非 root の `nuxtuser` で起動した。`/login` が HTTP 200、コンテナが healthy になった。[フロントエンド CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/53038905616)・[E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/53038905682)・[Lighthouse](https://github.com/Mannschaft2026/mannschaft/actions/runs/53038905666)

## 正式実機

2026-12-31 UTC。ローカル隔離環境の Chromium と、本番用 Dockerfile から作成した Alpine SSR イメージを使用した。実機イメージをビルドした frontend tree は `9823b1bdcd4d13408bed75496cbe3179b58e927f`。実装最終 SHA との frontend 差分は Playwright spec 3 ファイル、単体テスト 11 ファイル、Vitest 設定のみ。両方の `frontend/app` tree は `8249cd2fb54ef995627462f74bddba1ab4003d6c`。イメージの ID は `sha256:f21003868383c5d0c1b69042def4cd431d3a83d8f323342b1de5e8a1c1a219d0`。先行 PR の main 反映時点の backend tree `724a43cc62fec0bb6b624f87502940fc63661135` で作成した Spring Boot の実 JAR、専用 MySQL と Valkey、テストデータを使用した。HTTP API は同一オリジンのループバックプロキシを通した。

| 確認 | 結果 |
| --- | --- |
| 公開チームの SSR | HTTP 200。canonical はフロントエンドのオリジン、JSON-LD の `@graph` はパース可能、バックエンドのポートは出力されなかった |
| 公開設定へのアクセス | チーム管理者は直接 URL と管理画面経由で到達。メンバーと他チームのアカウントは直接 URL から保護データを見られず、チーム画面にも管理設定への入口が出なかった。未ログイン時はログインへ遷移 |
| ログイン・ロケール | 既存の認証 8 件、i18n 7 件が成功。6 言語と Cookie を確認 |
| ヘッダー・hydration | /login の SSR スクリプトと CSP の nonce が一致。script-src に unsafe-inline/eval がなく、起動時の script/style の CSP 違反と pageerror が 0 件。トークン用の 2 経路は no-store、no-referrer、noindex/nofollow |
| ダッシュボードとカレンダー | 同月の時計条件で既存 DAY-001 の作成・表示・編集・後片付けが成功。権限と配布物などの追加確認 8 件、通常画面からの権限制御 2 件も成功 |
| DevTools と PWA | DevTools のリクエストとパネル用の公開資産を検出せず、2 ルートが HTTP 404。PWA の manifest と生成済み service worker は取得できた |

この実機のプロキシは HTTP API を扱った。WebSocket は検証範囲外。PWA キャッシュの初回有効化については基準との比較結果も参照。

## 修正前後の記録

### 開発時 SSR

初期 Nuxt 4 候補で Tailwind の既定 CSS と既存の `main.css` が両方処理され、ログイン SSR が Vite の IPC タイムアウトで HTTP 500 になった。既定 CSS の自動注入を止めた `3d4dd8ba6` 以後は、固定 Node の通常 dev でログイン SSR が HTTP 200 になり、認証とロケールのブラウザー確認が通過した。

### JSON-LD と型検査

移行候補 `503c83215` は app 型検査で `useSeoPublicPage.ts` の `TS2322`（Unhead の JSON-LD script に `innerHTML` が必要）になった。`767b0dbf5` 以後の app 型検査、Unhead SSR のエスケープと JSON の往復検査、公開チームの正式 SSR が通過した。

同じ候補の unit 型検査で `LandingScopeClosure.spec.ts` の `TS2339` と `teamBillingDocument.spec.ts` の `TS2353` が出た。`45fb05fc3` で Unhead の公開 API と実際の Nuxt の request context にテストを合わせ、該当 Vitest 48 件と型検査が通過した。[最終 SHA の全 5 分割](https://github.com/Mannschaft2026/mannschaft/actions/runs/53038905616)

## 基準との差分確認

Nuxt 3 の基準 frontend tree `60b4b757165646a074000b3f3f6605ec5cf6406b` と候補の正式 frontend tree を使用した。基準の tree ID は承認済み先行変更の main 反映時点と一致する。ローカル Docker は Node 22.23.2 Alpine。依存インストールにはローカル環境の CA を BuildKit の一時シークレットで渡した。

| Docker 測定 | Nuxt ビルド | Docker 全体 |
| --- | ---: | ---: |
| Nuxt 3 基準（ローカル） | 68 分 40 秒 | 77 分 20 秒 |
| Nuxt 4 正式実機イメージ（ローカル） | 10 分 57 秒 | 16 分 35 秒 |
| Nuxt 4 の同ランタイム再ビルド（ローカル、builder のキャッシュ無効） | 14 分 05 秒 | 24 分 49 秒 |

ローカルの基準ビルドは Nuxt プロセスの RSS を少なくとも約 7.45 GiB、候補では正式実機イメージで最大約 6.02 GiB、再ビルドで約 6.16 GiB を観測した。再ビルドも配布物 6,750 件の検査、非 root 起動、ログイン HTTP 200、DevTools の 2 ルートの HTTP 404 を確認した。ローカル測定にはキャッシュの有無や並行処理の差がある。別環境である GitHub Actions の同じ基準 frontend tree の Docker ジョブも 17 分 08 秒で完走した。これらの計測から一定の高速化率は算出していない。[基準の GitHub Actions](https://github.com/Mannschaft2026/mannschaft/actions/runs/52985963764/job/164056443153)

開発起動は同じホスト、固定 Node、同じループバックのテスト用 API 応答で、基準 → 候補 → 候補 → 基準の順に測定した。ready は Nitro のビルド完了ログ、初回応答はその後の最初の `/login` の TTFB。いずれも HTTP 200 でメール欄を含んだ。Docker ビルドやテスト用バックエンド起動との並行があり、計測値は観測した範囲を示す。

| 版 | ready（秒） | 初回応答 TTFB（秒） |
| --- | --- | --- |
| Nuxt 3 基準 | 104、157 | 61.79、96.92 |
| Nuxt 4 候補 | 196、72 | 97.94、82.48 |

ready 以降の初回応答は候補の試行で遅い値も出た。同時処理が重い試行では、起動から初回応答までの合計が Playwright の 240 秒に相当する時間を上回った。試行間でも値はばらついた。開発時の確定した性能差としては扱っていない。

本番用の両イメージを各 2 回起動し、待受開始後の初回 `/login` も同じテスト用 API 応答で計測した。どちらも 2 回とも HTTP 200 とメール欄を確認した。初回応答の TTFB は基準が 5.04 秒と 3.52 秒、候補が 4.04 秒と 4.38 秒だった。これは埋め込みのデータ条件をそろえるための計測で、正式実機の実バックエンドとの試験は別に実施した。

### Nuxt 4 の開発用 SSE と Smoke E2E

最初の候補 SHA の Smoke E2E 1/2 では、閉鎖リンクを巡回する複数画面が、業務 API の応答と描画のあとに `networkidle` を待ったまま 120 秒に達した。GitHub の Playwright トレースで、Nuxt 4 の同一オリジンの `/__nuxt_dev__/error/events`（クエリには `path` と `requestId`）の応答が `text/event-stream` であることを確認した。調整は閉鎖リンク巡回 spec に絞り、そのパスだけに 204 を返して SSE の再接続を止めた。業務 API のモック、画面の検査、`networkidle` の条件は既存のまま。同じ開発サーバーに Chromium で接続した切り分けでは、修正前の HTTP 200 の SSE で待機がタイムアウトし、修正後の HTTP 204 では待機が成立した。[打ち切られたジョブ](https://github.com/Mannschaft2026/mannschaft/actions/runs/53002977185/job/164113686424)

### 配布物と既存条件の比較

同じ実バックエンドに Nuxt 3 と Nuxt 4 の本番イメージを順に接続し、最初の `/login` は両版とも HTTP 200 だった。初回 TTFB は基準 1.24 秒、候補 0.83 秒。

- PWA は両版とも HTTP 200 で、SSR DOM の manifest link が 0 件だった。明示登録すると両版とも Workbox が `navigateFallback: '/'` の `non-precached-url` を報告し、worker は有効化しなかった。比較に使った両版の観測 JSON は同一だった。
- カレンダーのテストは、Node が東京で 1 月・Chromium がロサンゼルスで 12 月とみなす同じ時計の条件で、両版とも 2027/01/12 を期待して 2026/12/12 になった。アプリはブラウザーの現地月を使う。両方を同じ月に合わせると日付付き予定の一連の操作が成功した。候補は比較中の初回にダイアログの表示待ちでタイムアウトし、同じ環境での再試行と先に実施した正式実機では成功した。
- ダッシュボードのウィジェット設定では、基準も候補も、16 個のスイッチの読み上げ名が空だった。画面コンポーネントと PrimeVue 4.5.5 は両版で同じだった。

### NuxtLink のインライン描画と単体テスト

全量 Vitest では Nuxt 4 のインラインリンク描画が Vue Test Utils のコンポーネントスタブを迂回し、テスト用コンテキストや `route.matched` の不足で未処理例外になった。公開された failure 注釈で、初回は `ScopeDeniedEntry.cmp1128-alicization.spec.ts` と `shift-request.spec.ts`、次の実行は `[slug].cmp1128-focus.spec.ts` と `subscribe.spec.ts` を確認した。両 run とも注釈は 10 件まで取得できた。

Vitest の解決済み設定で `nuxt:nuxt-link-client` だけを外し、Vue Test Utils がスタブできる通常のコンポーネント描画を使う。移行前からある 4 spec の元のコードを隔離環境で使い、対象プラグインが 1 件であること、167 件全件が未処理例外なしで成功することを確認した。実 SSR と本番用イメージの Playwright は出荷時の NuxtLink 実装を使用した。全量 Vitest が失敗した際は、CI の注釈上限を補うため、実行ログ末尾を失敗時の artifact として保存する。[最初の Vitest 失敗](https://github.com/Mannschaft2026/mannschaft/actions/runs/53002977262/job/164113764705)・[後続の Vitest 失敗](https://github.com/Mannschaft2026/mannschaft/actions/runs/53010883336/job/164140129910)


### ダッシュボードのテストデータと E2E 分割

SSE 対応後、GitHub Actions で閉鎖リンク巡回 54 件はすべて通過した。その後のダッシュボード群で 3 種類のケースが失敗し、180 件のある前半が 30 分で打ち切られた。Nuxt 3 の同時期の CI では、該当の容量カード・ドイツ語 QR・ドット 3 幅は同一 spec で成功していた。[移行前の E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/53000970797/job/164106780102)・[修正前の移行後 E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/53010883323/job/164140261355)

ローカル dev の再現では `items` が必要な複数の API に空配列のモックを返し、Nuxt 4 のエラー表示が容量警告ダイアログと混在し、カルーセルのドットへのクリックを遮った。容量ケースのモックの認証リフレッシュも 460 回発生した。対象 API の空レスポンスを REST 契約に揃えた。個人パネルの集計に加え、チーム・組織パネルのタイムラインも空の投稿・ページ情報を返す。認証 fixture に期限を設定し、ドイツ語 QR のクリックは遷移先 URL を待ってから見出しを検査する。容量ケースは検査対象のダイアログ名を指定し、警告・フォーカス復帰・プランへの遷移の検査を維持した。同じ候補の本番イメージで、容量・ドイツ語 QR・ドット 3 幅はすべて通過した。容量とドイツ語 QR は fixture 修正後の公式 CI でも成功し、ドットについては次の公式トレースでタイムラインの配列不足も識別した。

E2E は同じモック・画面境界・テスト対象のまま 3 分割にした。Playwright の `--list` の一覧を照合し、2 分割の 180/180 と 3 分割の 120/140/100 は、全 360 ケースの集合が一致した。I18N-004 は末尾の分割で 1 回実行する。

### モバイル・招待操作の確認

招待画面の CI では、作成ダイアログと開発用エラー表示が同時に role=dialog を使い、対象の特定が複数要素に当たって 11 件が失敗した。招待再発行の一覧 fixture は、実 API の `data.content` と `data.totalElements` を持つ応答に合わせた。作成ダイアログを日・独・英それぞれの見出しで特定し、PDF 保存、通知と再操作、寸法、遷移、作成リクエストとその結果の検査は維持した。実機候補の本番 Alpine イメージで、360 px の日・独・英の代表 3 ケースが成功した。[修正前の E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/53019397953/job/164168734112)

### 360 px のドットと開発用警告バッジ

候補 `ead55af47` の Smoke E2E 第 1 分割は 119 件成功し、360 px の「組織」ドットのクリックだけが失敗した。3 回のトレースでクリック先を覆ったのは `nuxt-error-overlay-badge` だった。`/__nuxt_dev__/error/problems` が返した 64 件はすべて Nuxt の import スキャンによる重複警告で、例外の報告は 0 件。タイムラインの空データは修正済み API 契約と一致した。ドットの寸法と操作を確認する 3 ケースのブラウザーに限り、Nuxt のバッジが読み取る設定で表示位置を左上に移した。開発用エラーの取得・通知と表示を維持した。実クリック、44 px の操作領域、選択状態、視覚上の寸法に関する既存の検査に加え、ブラウザーの未処理例外がないことを確認する。[119 件成功・1 件失敗の CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/53023762031/job/164183219852)

同じ Nuxt 開発サーバーと Chromium で 360・390・1024 px の 3 件が再試行なしで成功した。各トレースで左上の配置と `badge.js`・`problems`・`events` の HTTP 200 を確認した。

候補 `ff9ad1551` の公式 Smoke E2E では、360 px のドット操作が初回で成功した。第 1・第 2・第 3 分割の成功件数は 120・140・100 件。第 3 分割で続けて実施した I18N-004 も 1 件成功した。[公式 Smoke E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/53029531581)

### Vite 8 と Nuxt 4 による単体テストの追加修正

`ff9ad1551` の全量 Vitest は 1,690 ファイルと 26,305 件が成功し、5 件を既定どおりスキップした。残る 11 ファイルは 5 ファイルの読込エラーと 9 ケースの失敗に分かれた。Actions の失敗時ログと再現結果から、次のテスト側の調整を行った。[修正前の全量 Vitest](https://github.com/Mannschaft2026/mannschaft/actions/runs/53029531679/job/164202437594)

- コルクボードの 5 spec は、Vite がモックを先頭へ移したコードで隣接する文が連結していた。モック文の区切りを明記し、読込・実行を回復した。
- 招待 PDF とエラー報告では、Nuxt が自動 import する `$fetch` をフレームワークのテスト API で差し替えた。招待 PDF の POST・平文を含まない URL とエラー報告の送信条件を引き続き検査する。
- 招待画面は PDF ダウンロードの開始を確認し、テスト DOM が Blob URL に遷移して後続ケースの参照元 URL を変えないようにした。
- 認証の先回りリフレッシュは実関数のサーバー向け分岐を実行し、ブラウザー API とタイマーを使わないことを確認する。

修正後、対象 11 ファイルの 144 件が成功した。認証タイマーのテストは、サーバーガードを取り除いた対照で失敗することも確認した。Vitest 後に実行する ranch の別スイートも、クリップ 28 件、配布物検証 4 件が成功した。

最終 SHA の公式 Smoke E2E は、現行 main が追加した 4 件を含め、第 1・第 2・第 3 分割で 122・142・100 件が成功した。第 3 分割の追加 I18N-004 も成功した。Actions は base `b31af1fa7` へ合成した `a5a23abd` を使用した。[最終 SHA の Smoke E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/53038905682)

### 現行 main と合成した実機

CI が checkout した合成コミット `a5a23abd` の frontend tree は `ac307e2dfc1777dce582dbe7b8dcd36f1069c30e`、backend tree は `724a43cc62fec0bb6b624f87502940fc63661135`。CI の base と手元の合成 base の差は台帳等の文書で、両ツリーは一致した。合成 frontend から作った Alpine のイメージ `sha256:63742c0f10159d12a11aa88d4bb1b5d600c27bdfa93781f4b44d21c18c3bc997` はクリーンインストール、Nuxt の SSR ビルド、ranch 6,750 ファイルの検査を通過した。

同じ実 Spring Boot JAR と新規の専用 MySQL・Valkey データで起動し、非 root の実行、コンテナの healthy、ログイン SSR の HTTP 200 を確認した。Chromium の権限・通常画面からの導線・CSP・hydration・配布物の 8 件と、言語表示・SSR・再読込後の Cookie 保持の 7 件が成功した。fixture の準備時は保存していた backend の作業コピーに CI 用設定が欠けていたため、同じ backend tree の追跡済み設定を戻してから seed を実行した。

### 最終 CI

最終 SHA の Frontend CI は Install と型検査全 5 分割を含めて成功した。標準 Vitest は 1,708 ファイル、26,545 件成功・5 件既定スキップ・失敗 0 件。後続の ranch クリップ 28 件と配布物検証 4 件も成功した。全 PR チェックの完了後にマージキューへ入れた。[最終 SHA の Frontend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/53038905616)

### main への反映

実装 PR は 2026-12-31 22:51:58 UTC にマージキュー経由で main に反映された。実際のマージコミット `ce58091690697b399e5a715a6820cee7b6198313` の frontend tree は、合成実機で使った `ac307e2dfc1777dce582dbe7b8dcd36f1069c30e` と一致した。実機試験後に先行 PR が入ったため、マージ時の backend tree は `b89c978402a329d5181237c6832bfb02b7a114d9`。実機で使った backend からの製品コード差分は募集詳細・キャンセル料の認可に限られ、今回検証した認証、ダッシュボード、ロケール、公開設定のエンドポイントとの重複はなかった。[main のマージコミット](https://github.com/Mannschaft2026/mannschaft/commit/ce58091690697b399e5a715a6820cee7b6198313)
