# CMP-260930-0234 委員会詳細の閲覧範囲の検証

## 設計と実装

委員会の `NAME_ONLY` は親組織内の非委員向けの縮小表示である。親組織の ADMIN / DEPUTY_ADMIN は `user_roles` のみの場合も許可主体として扱う。組織に在籍せず親組織の管理者でもない利用者には、不在時と同じ応答を返す。現行設計は `docs/features/F04.10_committee.md` §7-1・§7-6a に記載されている。

親組織の在籍境界の変更は #4424 から #5170 に吸収され、縮小表示は #5165 によって採用された。#5170 の最終 head は `2b94e74665179dc8080e030b6ec52b698a7bc89e`。同 head の [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47247515456) が成功し、実 MySQL 等を利用する契約試験 `CommitteeExistenceOracleContractIT` の各条件と `CommitteeAuthzScopeContractIT` は公式 CI で成功した。確認に使った [境界の契約試験](https://github.com/Mannschaft2026/mannschaft/actions/runs/47247515456/job/144756965254) と [所属・役割の契約試験](https://github.com/Mannschaft2026/mannschaft/actions/runs/47247515456/job/144756965262) は異なる shard である。#5165 の [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47075425894) も成功した。

## 実機と探索

2026年12月14日、固定 main `84f2712f9e920e916b7a55c5118e15bfa763b32e`、実 MySQL 8.0.46・Spring Boot・Nuxt・Chromium と検証専用の合成組織を使った。組織 ADMIN と組織内の非委員が通常メニューから委員会一覧・詳細へ到達し、`NAME_ONLY` で名前が両者に表示され、説明は ADMIN だけに表示された。表示幅 1365×900 と 390×844 で横方向のはみ出し・pageerror は観測されなかった。フロントエンドは共有依存を使うため検証時のみ Vite の fs.allow に依存ディレクトリを追加した。固定 main に対する `CommitteeViewProjectionUnitTest` は23件成功、失敗・スキップ0件だった。

独立した3担当が別のブラウザーセッションと合成アカウントで探索した。管理者と組織内非委員による表示差、390×844での管理者の詳細表示、詳細からブラウザーの戻る操作で一覧に戻り対象が残ることを確認した。戻る操作を記録した集計の `reachedDetail` は戻った後にURLを採取したため false であり、詳細表示と一覧への復帰を別々に観測した。

実機と探索は親組織内の通常UIに限定した。組織外や不在と同じ応答になる境界は、上記の公式 CI の契約試験で確認した。システム管理者単独と別組織の利用者による実機操作は行っていない。主戦役 CMP-261125-2349 と CMP-261126-1101 の全受け入れ条件の完了は本記録で宣言しない。
