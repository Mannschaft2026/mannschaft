# CMP-261023-2301 第1波補遺 L2-postal の追加登録

2026-12-03 JST、マスターの了承を受け、郵便番号ポリシー `L2-postal` を既存の第1波に追加する。第1波の対象は `L2-knowledgebase`、`L2-landing`、`L2-postal`。担当は repayment-b の owner `5f633ee3-4f24-465f-901d-4572af8a0918`。登録ブランチは `docs/4022-boundary-wave1-postal-5f633ee3`。既存2ロットの担当・受け入れ条件・証拠は[波計画](CMP-261023-2301-wave1-plan.md)に従う。[親Issueの追加宣言](https://github.com/Mannschaft2026/mannschaft/issues/4022#issuecomment-7368921344)

## 対象と準備時点の証拠

対象は `backend/src/main/java/com/mannschaft/app/postal/` の公開GET `/api/v1/postal-code/policies`、郵便番号規則、国の解決、および既存試験である。登録手続きでは、台帳申告とこの補遺を追加する。

固定main `7d6f90fdefd0591f1cc1b020fbd909cf1497bb7b` で、postalが発生元の凍結違反は D-1・D-3・D-3T・D-5・ServiceAPI が各0件。公開GET契約を抽出済み。準備時に既存JUnitが22件成功した。Controllerの結合試験はフィルターを無効にしたMockMvcを使うため、未ログイン公開範囲は実機試験で確認する。

[#5199](https://github.com/Mannschaft2026/mannschaft/pull/5199) の検証候補 `e067c7af4db18870ea2188e47ea6ffa04d720c4a` では、同一のコンパイル済みモデルを既定のSpring Modulith検出で起動すると `IntentionallyPublic` の非公開型診断が1件、同PRの検出設定で起動すると0件だった。候補版の実Modulithレポートではpostal発の違反と非公開型の被参照は各0件。完全directGraphの循環参加一覧にはpostalが含まれるため、循環の出口条件は未達。採用済みmainで経路と所有境界を照合し、解消後に共有の必須化リストへ追加する。比較したコミット間でpostalの製品・既存郵便番号試験・公開API定義に差分はなかった。これらは起点の観測であり、採用済みmain上での出口証拠は着手後に取得する。

## 正式着手と受け入れ条件

1. 登録PRと #5199 がmainに採用されたことを照合する。最新mainを固定して親Issue・調整台帳・担当保持・対象の競合を再確認する。採用済みマーカー配線、L1-G0・L1-F・L1-G・L1-K、波とパターンの各入口を照合してから正式着手する。
2. 固定した採用済みmainで、postal発の凍結5種、非公開型参照、当該モジュールを含む循環を再計測する。出口目標はすべて0件。準備時点との増減や新たな依存があれば原因と所有境界を確認する。
3. 公開GETの認可・HTTP/JSON、国の解決、日本の書式と未対応国の扱いを維持する。固定版と最終候補版のOpenAPIを同じ手順で比較し、差分0を確認する。候補HEADで対象の既存JUnitを実行し、変更なしで成功したことを確認する。
4. 隔離環境で既存 `frontend/tests/e2e/real/postal-code-policy-real.spec.ts` を使い、実BEへの未認証GET、未認証の登録画面、認証済み設定画面、21文字のAPI拒否を確認する。各住民に独立したブラウザーコンテキストを用い、同じ郵便番号上限と表示を確認する。app完了証拠に実機・探索それぞれの成功結果を記録する。
5. 必須化以外の出口条件を確認後、共有ownerの予約手順で `verify-list` を確保し、postalを必須化リストへ追加する。追加後の同一HEADで実GradleのModulith verifyと必須CIを成功させ、通常マージキューによる採用と完了証拠を調整台帳に記録する。

手順と出口の正本は[境界返済計画 §8.4・§9.2・§9.5](../architecture/modular_monolith_boundary_debt_repayment.md)および[完了証拠の正本](../development/completion-evidence.md)に従う。
