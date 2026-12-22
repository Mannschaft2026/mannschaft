# CMP-260903-0658 の実装と検証

## 実装と判定基準

- 主実装 [#5273](https://github.com/Mannschaft2026/mannschaft/pull/5273) のマージ時 head は `21a83dc6ef037b3d12bf553a4809e4844d577182`。`main` への採用コミットは `4984606af10fff0e3f8f678dd7c74530c62db3a3`。同じ head で [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47393181194)、[Frontend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47393181566)、[Frontend E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/47393180481)、[API差分検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47393180468)、[PR軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47393181163) が成功した。
- 補完 [#5322](https://github.com/Mannschaft2026/mannschaft/pull/5322) のマージ時 head は `5b2bbd4a9032a7990dbf0a25c1cc2891403dbc42`。`main` への採用コミットは `20845df95c4bbe7b42e9ca78a300b0a95570306c`。同じ head で [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47445800389)、[Frontend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47445800390)、[Frontend E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/47445800376) が成功した。調整中から希望収集への差し戻しを許可表に反映した。
- 遷移元と遷移先の25組を対象に、HTTPとデータベースで契約を検査した。下書きからの直接アーカイブ、公開済みから希望収集中への直接逆行などを `409 SHIFT_012` で拒否し、拒否時に状態を変えない。設計書・バックエンド・画面の遷移表を照合し、アーカイブ解除は専用操作で扱うことを確認した。

## 実機と独立探索

[検証PR #5583](https://github.com/Mannschaft2026/mannschaft/pull/5583) の[実機・探索記録](./CMP-260903-0658-verification.md) に検証基線と観測結果を記載した。Chromium と専用 Spring Boot、Nuxt、MySQL、Valkey の組み合わせで1件成功（最終再検証26.9秒、スキップ0）。閉鎖時は `/shift` と `/my/shift` の両方で HTTP 404 と閉鎖表示を確認した。独立した3人が、公開済みシフトの訂正と公開取消、モバイルでの再募集の発見、閲覧権限と本人のシフトへの復帰を別々に確認した。

## 検証PRの採用と CI

[#5583](https://github.com/Mannschaft2026/mannschaft/pull/5583) のマージ時 head は `a3f6d9707eb006c8eebaffa0bb256e5226c32173`。同じ head で [Frontend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/49050289422)、[Frontend E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/49050289342)、[Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/49050289312)、[PR軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/49050289372)、[OpenAPI検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/49050289314)、[ER図検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/49050289309)、[Lighthouse](https://github.com/Mannschaft2026/mannschaft/actions/runs/49050289358)、[台帳ゲート](https://github.com/Mannschaft2026/mannschaft/runs/150877553819) が成功した。

通常キューの合成コミット `a42148911373946a550c7085eda40344b6f343f3` では [台帳ゲート](https://github.com/Mannschaft2026/mannschaft/actions/runs/49053420318)、[Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/49053420315)、[OpenAPI検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/49053420417)、[ER図検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/49053420339) が成功し、同コミットを `main` に採用した。[キュー上のPR軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/49053420269) はキャンセル扱いで、上記のPR headでの成功とは区別する。採用差分は実機検証記録、Playwright設定、対象の実機specの4ファイル。試験済みCI基線からキュー基線までの更新は別件の作業台帳だけだった。
