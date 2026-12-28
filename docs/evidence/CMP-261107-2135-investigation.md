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
