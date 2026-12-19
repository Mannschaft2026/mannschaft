# CMP-260903-0654 可視性方針の完了同期

固定main `ab1bcb3bb3757d23550795eee4f6eeb6acb970e6` で、保留理由だった変更依頼の可視性方針が [設計 §3.7.1・§3.7.2・§8 B-4](../features/F03.5_shift/05_unpublished_visibility.md) に確定し、後続成果に採用済みであることを照合した。今回追加するのは完了証拠と台帳申告だけであり、製品・試験・DBを変更せず、新たな実機・探索を実行したものではない。

採用実装は [#5700](https://github.com/Mannschaft2026/mannschaft/pull/5700)（head `9e32b4584f3ff803e9e74dd3552a3093bbbbb829`、merge `35f1808e3b5d5004e54eb48af476dfbf0601bdb3`）と、その後追い [#5869](https://github.com/Mannschaft2026/mannschaft/pull/5869)（head `d414ecadb8755f0e9f8e2ee4894f7a8abc74c7f4`、merge `6ab89915557108f21e4b7fad12db1fa66c6647a4`）。[完了証拠JSON](CMP-260903-0654.json) は後者の実装headと [CI 49730274381](https://github.com/Mannschaft2026/mannschaft/actions/runs/49730274381) を正本にする。先行CI 49183525464は [#5700検証報告](CMP-260905-1630-verification.md) の補助根拠であり、後者headのCIとして混在させない。

| 完了条件 / AC | 実装・仕様 | 採用済み検証 |
|---|---|---|
| AC-1 一覧・作成の未公開境界、DRAFT受付禁止 | `ShiftChangeRequestFacade#create/list` と設計 §3.7.1。一般非viewerは不在同値404、viewerでもDRAFT作成は409。本人既存依頼があっても一覧は404 | `ShiftUnpublishedReadConcealmentContractIT` AC-1〜7・9（6状態・null含む主体別表、本文/Content-Type一致、拒否時DB不変）。#5700実機の下書きフォーム非表示・受付中201、#5869参照440件 |
| AC-2 本人例外と非本人の詳細・審査・取下げ | `ShiftChangeRequestFacade#get/review/withdraw`、設計 §3.7.2。本人詳細200/OPEN取下げ204、非viewerの他人には404 SHIFT_030 | 同ContractIT AC-10・11、`ShiftChangeRequestReviewAndRequesterContractIT`。#5869取下げ48件（未公開は不在IDと応答全体一致） |
| AC-3 権限境界と公開側の非回帰 | 設計 §3.7.1/2。SUPPORTERは操作別の従来403を維持、越境404。未認証401の実測は既存実機の取下げ4対象だけ（一覧・詳細・審査の未認証境界は確認していない）。切替ONのDEPUTYは閲覧だけ広がる。ADMIN一覧/詳細200。公開側非本人取下げ403、追加読取は未公開経路のみ | 同ContractIT AC-1〜7・11対照・12〜14、`ShiftTxFacadeRaceAndQueryIT` AC-18c。#5869実機のマトリクス・MySQL general_log。未認証の根拠は [既存実機](CMP-261216-1415-real.md) の取下げ表（COLLECTING・DRAFT戻し・未公開ARCHIVED・不在ID） |
| AC-4 実機・独立探索 | 実BE・Nuxt dev・専用実DB、2026-12-16 merge `6ab89915` | [実機](CMP-261216-1415-real.md)：取下げ48件、参照440件、1440/375pxの画面。 [探索](CMP-261216-1415-exploratory.md)：3ペルソナ。#5869に起因する確定不備0件。正式検分は同実機報告の経緯と#5869、先行分は#5700検証報告 |

CI 49730274381の上記契約IT（shard 2）・関連Facade単体（shard 3）・競合/SQL IT（shard 6）の対象classとArchUnitの成功は [既存完了証拠](CMP-261216-1415.json) に記録済みである。GitHub APIでも当runのsuccess・head一致を確認した。同JSONの軽量検査・Drift成功記録と既存証拠リンクは変更しない。

制限：画面からの承認・却下の確定は元の実機報告で未実施（審査ダイアログ表示まで）。本件は可視性方針とAPI境界の完了同期であり、新たな審査業務全体の完了を申告しない。本人が不可視親の既存依頼へ画面から到達できない導線は CMP-261122-1437（本人一覧）・CMP-261123-2343（通知リンク）へ残す。本人例外で親詳細や他人の割当を新規許可しない。探索で確認された既存不備は元報告の既存行・新規起票に残り、stageのpassedを全機能・全画面無欠とは扱わない。元報告の生データ・スクリーンショットはリポジトリ未収録であり、今回再現実行による追証は追加していない。
