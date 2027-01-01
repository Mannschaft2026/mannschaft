# NAV-GEOMETRY の先行修正と残る検証

確認日: 2026-12-28。対象 main は `c49269bcaba5d44c7e3312dcda04e0b02e05cd5c`。リポジトリの読み取り結果を照合した。製品変更・実機実行・探索実行はしていない。

## 既存修正

[PR #4360](https://github.com/Mannschaft2026/mannschaft/pull/4360) はマージ済み。最終 head は `263b44d0479f12059f717ba0f8a132ea7acf75f2`。NAV-GEOMETRY は finite animation の終了と連続2描画 frame の矩形安定を待ち、Range・両列・document を1回の同期 evaluate で計測する。閾値の1px許容と6ケースは維持している。単純に許容を広げる変更ではない。

最終 head の `frontend/tests/e2e/f221-swipe-dashboard.spec.ts` の blob は `58df2b3afcd00c92a7816bc5e1b7b3bd41f175c5`。固定 main の blob は `3d45c06ea5f29e1859a0b7e2c1b91b874a80db2f` でファイル全体は異なるが、`// CMP-261019-1229:` から次の `// happy-dom` までの NAV ブロック7569文字は完全一致した。

## CI 原本

| 対象 | Smoke job | 確認した結果 |
|---|---|---|
| #4360 最終 head | [43522021013 / 132218400491](https://github.com/Mannschaft2026/mannschaft/actions/runs/43522021013/job/132218400491) | NAV6件はすべて初回成功。全体は110 passed・1 flaky。flaky は F22.1-3 の矢印循環であり NAV ではない |
| #4539 最終 head `1f45d0a71ab0c424acfd776d0c6c238790804814` | [43803932671 / 133090241263](https://github.com/Mannschaft2026/mannschaft/actions/runs/43803932671/job/133090241263) | NAV6件はすべて初回成功。全体111 passed。対象 spec の blob と NAV ブロックは #4360 最終 head と一致 |
| #4376 最終 head `9b30b8d71481f2bb40f43e34149e75fe1e6388e7` | [43522038658 / 132218602254](https://github.com/Mannschaft2026/mannschaft/actions/runs/43522038658/job/132218602254) | NAV6件はすべて初回成功。全体111 passed。ただし NAV ブロックが別版なので同じ修正の反復証拠へは合算しない |

#4376 本文の360px NAV 再発記録は先行 head の記録であり、上記の最終 head の実行結果と区別する。

## 未完了の理由

同一 NAV ブロックの2回のCI成功は測定競合対策を支持するが、固定 main での反復実行ではない。古い失敗との gap・animation・transform 等の値の比較、原因の確定、許容の根拠、main 上の反復安定性は未検証。ローカルは台帳と台帳CLIのみの部分取得で、frontend・依存・アプリサーバーが無く E2E を実行していない。新たな許容変更や重複実装をせず、P2 実装中で残す。

## 追加調査（2026-12-28、main face5690）

固定 main `face56900ded2121b16ffa5892982963ab043d1c` の試験とコンポーネントの blob はそれぞれ `3d45c06ea5f29e1859a0b7e2c1b91b874a80db2f`、`dc95d0bb8634a62cfa6c08c3e07ca372304362f3`。許容値と製品コードは変更していない。

### 部分検証

取得した `ScopeNavDropdown.vue` を Vue 3.5.43、PrimeVue 4.5.4（unstyled）、Tailwind CSS 3.4.19、Vite 7.3.8 上に配置し、API・ストア・ルーターをスタブ化した。Chromium 158.0.8127.0、Playwright 1.57.0、reduced motion、DPR 1 で、各幅・種別10回、再試行なしで計測した。

「すべて（一覧）」ボタンの親の親をフォルダ列、`scope-nav-dropdown-scope-5001` の親をジャンプ列とし、同一 `evaluate` で両列の `getBoundingClientRect()`、ラベルの Range、document 幅を取得した。縦境界差は `ジャンプ列.top - フォルダ列.bottom`、横境界差は `ジャンプ列.left - フォルダ列.right`、上端差は両列の `top` の差。文字行数はラベルの `Range.getClientRects().length`、横溢れは `documentElement.scrollWidth > clientWidth` で判定した。

| 幅 | 種別 | 件数 | フォルダ矩形 x,y,w,h | ジャンプ矩形 x,y,w,h | 列の境界差 | 行数 | 横溢れ |
|---|---|---:|---|---|---|---:|---:|
| 360 | TEAM / ORGANIZATION | 各10 | 8,44,344,88 | 8,132,344,89 | 縦 0px | 1 | 0 |
| 390 | TEAM / ORGANIZATION | 各10 | 8,44,374,88 | 8,132,374,89 | 縦 0px | 1 | 0 |
| 1280 | TEAM / ORGANIZATION | 各10 | 0,44,259.5,88 | 259.5,44,260.5,88 | 横 0px、上端差 0px | 1 | 0 |

境界差は各10回とも同値だった。初回の viewport meta 欠落による不正なモバイル計測は表に含めない。部分検証は実テーマ、親レイアウト、フォント、遷移、画面導線を再現しておらず、旧失敗の原因確定や実アプリ合格の証拠にはならない。安定待機を含む既存試験そのものも実行していない。

### 実アプリでの再検証

固定 main の完全な frontend と依存、Playwright Chromium、試験設定が要求する認証状態を準備し、専有ポートのアプリを起動した上で、`frontend` から次を実行する。`BASE_URL` をそのアプリの URL に設定・export する。設定の webServer が既存サーバーを再利用するので、そのプロセスと対象コミットを事前に確認する。

```sh
npx playwright test tests/e2e/f221-swipe-dashboard.spec.ts --project=chromium --grep NAV-GEOMETRY --repeat-each=10 --workers=1 --retries=0
```

これは実コンポーネントを含むアプリ上のスモーク試験だが、API はモックであり、実機 E2E の代替ではない。旧失敗との animation・transform・境界差の比較と、実機・アリシゼーションは未実施のため完了扱いにしない。

## CI比較追補（2026-12-29）

旧試験の L905 は `jumpBox.y >= foldersBox.y + foldersBox.height - 1` と比較していた。失敗ログの Expected はこの下限なので、下表の gap は `Received - Expected - 1` として算出した。件数は再試行を含むエラー数。ジョブログの比較式と値は確認済みだが、矩形は異なる時点で計測されており、実際の重なりや原因は確定できない。

| PR・状態 | Actions ジョブ | エラー数（再試行込み） | gap 最小〜最大 |
|---|---|---:|---:|
| #4355 | [42321638622 / 128247326828](https://github.com/Mannschaft2026/mannschaft/actions/runs/42321638622/job/128247326828) | 5 | -2.4480〜-1.5679 px |
| #4358 | [42345867524 / 128323355229](https://github.com/Mannschaft2026/mannschaft/actions/runs/42345867524/job/128323355229) | 4 | -2.4494〜-1.5615 px |
| #4360 修正前 | [42340798175 / 128307835561](https://github.com/Mannschaft2026/mannschaft/actions/runs/42340798175/job/128307835561) | 4 | -1.5727〜-1.5616 px |
| #4360 修正前 | [42344035535 / 128317774443](https://github.com/Mannschaft2026/mannschaft/actions/runs/42344035535/job/128317774443) | 5 | -1.5716〜-1.5610 px |

現行試験では、下記各 checkout の試験・コンポーネントの blob がそれぞれ `3d45c06ea`・`dc95d0bb8` で、main `afafb5e9` と一致する。各ジョブの Smoke 1/2 で NAV 6件（360・390・1280px × TEAM・ORGANIZATION）はいずれもリトライなしで初回成功した。

| PR | checkout | 成功した Actions ジョブ |
|---|---|---|
| #6700 | `464bfb19` | [52396171096 / 162072793587](https://github.com/Mannschaft2026/mannschaft/actions/runs/52396171096/job/162072793587) |
| #6689 | `00d10b1a` | [52388853073 / 162065483860](https://github.com/Mannschaft2026/mannschaft/actions/runs/52388853073/job/162065483860) |
| #6680 | `acd29bb0` | [52384319401 / 162032577618](https://github.com/Mannschaft2026/mannschaft/actions/runs/52384319401/job/162032577618) |
| #6679 | `b7301647` | [52364968030 / 161966187618](https://github.com/Mannschaft2026/mannschaft/actions/runs/52364968030/job/161966187618) |
| #6678 | `a93e535b` | [52364553500 / 161964789386](https://github.com/Mannschaft2026/mannschaft/actions/runs/52364553500/job/161964789386) |
| #6677 | `dbe35117` | [52363515843 / 161961275538](https://github.com/Mannschaft2026/mannschaft/actions/runs/52363515843/job/161961275538) |
| #6676 | `6ddd5d09` | [52364354561 / 161964282987](https://github.com/Mannschaft2026/mannschaft/actions/runs/52364354561/job/161964282987) |
| #6673 | `c631532e` | [52361864785 / 161955600498](https://github.com/Mannschaft2026/mannschaft/actions/runs/52361864785/job/161955600498) |
| #6666 | `876544ba` | [52363137652 / 161959954908](https://github.com/Mannschaft2026/mannschaft/actions/runs/52363137652/job/161959954908) |
| #6645 | `47627943` | [52362864993 / 161959028917](https://github.com/Mannschaft2026/mannschaft/actions/runs/52362864993/job/161959028917) |

#6689 の同一 checkout の先行ジョブ `162047946805` は NAV 6件成功後に cancelled となったため、この集計から除外した。上表は成功した10ジョブを選んだ60件であり、失敗率を推定するものではない。API はモックで、固定 main の同一コミット反復や実機 E2E とは異なる。原因の確定、実機、独立探索は未達で、許容値は変更していない。

## 限定実験: 画面下端トリガー・reduced motion（2026-12-29）

前節のPRごとのCI比較と、その前の部分検証とは別の限定実験。根拠は `exact-{legacy,stable}-reduce.cjs` と対応する `exact-{legacy,stable}-reduce.jsonl`。どちらも元specの計測条件に合わせたが、実Nuxtと全体CSSは用いず、ストア・API・ルーターを代替している。プロジェクト全体の実機試験ではない。

共通条件は 360・390px × TEAM・ORGANIZATION、各５回（旧式・現行それぞれ20回）、viewport高さ800、DPR 1、タッチ有効、`reducedMotion: reduce`。画面下に固定したトリガーを押してPopoverを上に開き、対象項目の表示とフォントの準備を待つ。実Aura（`@primeuix/themes` 2.0.3、main `frontend/app/themes/mannschaft.ts` と同一）、Vue 3.5.43、PrimeVue 4.5.4、Tailwind CSS 3.4.19、Chromium 158.0.8127.0、Playwright 1.57.0 を使用した。

旧式はラベルのRange、フォルダ列の矩形、ジャンプ列の矩形を別々の操作で取得する。現行はPopoverの入場クラスと有限アニメーションの終了を待ち、矩形が連続２描画frameで安定した後、Rangeと両列を１回の同期 `evaluate` で取得する。両方式とも gap は `ジャンプ列.y - (フォルダ列.y + フォルダ列.height)` とし、旧検査と同じく -1px 未満を不合格とする。旧式のtransformは矩形測定後に別操作で取得している。

| 幅・スコープ | 旧式 gap 最小〜最大 | 旧式 -1px未満 | 現行 gap 最小〜最大 | 現行 -1px未満 |
|---|---:|---:|---:|---:|
| 360・TEAM | -2.9691〜0 px | 3/5 | 0〜0 px | 0/5 |
| 360・ORGANIZATION | -1.9112〜0 px | 1/5 | 0〜0 px | 0/5 |
| 390・TEAM | -1.1918〜0 px | 1/5 | 0〜0 px | 0/5 |
| 390・ORGANIZATION | -1.9102〜0 px | 1/5 | 0〜0 px | 0/5 |
| 合計 | -2.9691〜0 px | 6/20 | 0〜0 px | 0/20 |

全40試行でPopoverがトリガーの上に開いた。旧式の測定直後は20件すべて transform が残り、現行は20件すべて `transform: none`・gap 0 だった。旧式は異なる時点の矩形を組み合わせるため、アニメーション中の測定差が失敗を生みうることを示す。ただし当時のCIで同じ現象が原因だったとは断定できず、この結果は許容値の緩和を正当化しない。APIを含む実アプリ・実機や独立探索の検証ではない。
