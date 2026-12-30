# CMP-260903-0657 検分資料

本書は最終検分の入力資料であり、独立検分の合格宣言・台帳の完了宣言ではない。製品変更はなく、旧実装の契約証拠と現行SHAの通常UI・探索証拠を対応付ける。

## 旧実装と正式CI

[PR #4335](https://github.com/Mannschaft2026/mannschaft/pull/4335) の最終headは `62401c6f285b92858dbfb1f2e415e7b76ac13019`。RootのGitHub照合では同headの8 workflowがcompleted/successだった。

- [Backend 44598602006](https://github.com/Mannschaft2026/mannschaft/actions/runs/44598602006)
- [ER 44598601848](https://github.com/Mannschaft2026/mannschaft/actions/runs/44598601848)
- [Harness 44598601785](https://github.com/Mannschaft2026/mannschaft/actions/runs/44598601785)
- [Secret 44598601808](https://github.com/Mannschaft2026/mannschaft/actions/runs/44598601808)
- [Worktree 44598602083](https://github.com/Mannschaft2026/mannschaft/actions/runs/44598602083)
- [API drift 44598601683](https://github.com/Mannschaft2026/mannschaft/actions/runs/44598601683)
- [OpenAPI 44598602019](https://github.com/Mannschaft2026/mannschaft/actions/runs/44598602019)
- [FE lock 44598602104](https://github.com/Mannschaft2026/mannschaft/actions/runs/44598602104)

243件はPR本文の旧ローカルgreen source `f1c12833c1331f832763b82fe88b18a90b90ad62` の9クラスの件数であり、最終CI全体の実行件数ではない。本文記録のXML集合SHA-256は `26ad0348d8eb827a8123b021f830e352615c964deea0f0d3e124878700822f9f`。今回その旧raw XML全件は再取得しておらず、本文の固定source・件数・hashの記録として参照する。現行SHAで同じ243件を新規実行したとは主張しない。

## 受け入れ条件の対応

| 旧PR AC | 既存の契約証拠 | 現行SHAの通常UI補完 |
|---|---|---|
| 1: swapの親不在/削除を入力swap不在へ畳み、本人PENDING取消を維持 | `ShiftDeletedParentConcealmentContractIT`、`ShiftSwapApprovalAssignmentContractIT` | 公開募集、本人取消、別人承諾、承認/却下、削除導線 |
| 2: run親削除/不在/パス不一致と既存詳細・目視契約 | `ShiftDeletedParentConcealmentContractIT`、`ShiftAutoAssignScopeContractIT` | 1提案の目視・実割当確定、別未確定run破棄 |
| 3: slot入力の親削除不在code、通常作成資格を維持 | `ShiftSwapCreationEligibilityContractIT`、`ShiftSwapCreationDuplicateContractIT` | 本人担当からの公開募集201 |
| 4: 入力軸別team一覧403/個別不在404、既存拒否・未認証契約 | 既存Scope契約と新規実Security契約 | ADMIN通常操作、MEMBER非公開枠/管理導線なし、他チーム共通拒否画面 |
| 5: scope解決/TX再読・親ロック再読とSQL件数 | `ShiftTxFacadeRaceAndQueryIT`、`ShiftSwapApprovalAtomicityConcurrencyIT`、新規契約のSQL件数 | TX競合やSQL件数をUIで測定したとは扱わない |

現行実機SHAは `1181398b169991e1c1656673b615b32f1a21799b`。§4.2/AC-12/B-7の旧0657契約と、#6833/CMP-261224-1608の追加契約を混同しない。旧SYSTEM_ADMIN/ghost-adminの許可を現行許可へ読み替えない。

## 品質ゲートと残項目

- Rootは #4335 の最終採用差分4実装ファイルを実読し、入力リソース別not-found codeの統一、既存scope/親ロックのcurrent read、DB不変の試験境界、現行AC-12の後続1608を照合した。0657の親欠損統一の範囲で重大指摘0とし、旧243件・最終8workflow成功・今回通常UIによる正常主体経路の維持を採択した。これは関連戦役の未完を解消する判断ではない。
- 製品変更なし。追加のGradle全量実行は行わず、旧実装の正式CIを参照する。
- 通常UIの対象操作、API補助用途、ロール表示、画像・訂正履歴・後始末は [normal-ui.md](normal-ui.md) と構造化結果を参照する。
- 主要7画像はRootが実視認して採択。保存原本と本PR用コピーのbytes/hash一致を確認した。
- 独立探索は別fixtureの3住民が目的達成し、技術再試行と未確認UXを別記した。Rootが主要4画像を採択し、全員終了後の所有fixture後始末も失敗0で完了した。[独立探索](exploratory.md)を参照する。環境ownerの最終復元・最終出荷判断は別に確認し、実機のgreenだけで戦役を完了にしない。
- 0657完了証拠JSON・台帳申告はRootが別途判定する。この資料には追加していない。

## 大賢者の解析

Rootによる旧実装4ファイル・仕様・契約証拠の照合が兼ねた。親欠損統一の範囲で重大指摘0。担当自身の実機補助の確認とRootの最終出荷判断は分離する。
