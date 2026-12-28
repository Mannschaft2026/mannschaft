# CMP-261123-1830 求人一覧の数値チームID解決

## 状態と範囲

実装・限定試験済み。実BE・認証環境がないため実機E2Eとアリシゼーションは未実施で保留し、戦役完了は申告していない。正式着手は #6639 に分離している。

CMP-261121-2131の求人一覧側の確定commit `37f04b86f155749bef10f66f51a8103020932696` から別worktreeを作った。本差分はその上の数値ID解決だけであり、2131の世代ガードの実装は変更していない。2131のテストは新たに参照する `team` をmockへ追加しただけで、既存の期待値10件は維持した。

## 契約照合

GitHub main `f0ac132f56fe1d5e1221ecc650fbf6fbca3a5773` の実装を読み取りで確認した。1830のPR検索では正式着手 #6639 と旧起票 #4809 だけが見つかり、重複する実装PRは見つからなかった。下書き保存の #6621 はnew.vueと型、導線の #6638 はサイドバーであり、本件は求人一覧index.vueを担当する。

| 根拠原本 | Git blob SHA | 確認した契約 |
|---|---|---|
| `backend/.../team/dto/TeamResponse.java` | `4f5fa5f5d813c095e4ad3471a54a7d4647076027` | id/slugはURL識別子、numericIdは内部Long ID |
| `backend/.../team/service/TeamService.java` | `fccbc27a8d63ceba7e3175e9bd96f2b82b3beb15` | toResponseはid=team.slug、slug=team.slug、numericId=team.idを明示 |
| `frontend/app/types/team.ts` | `bd81e09e0ab26a1d02e37ef55920d6cf448a777a` | id/slugはstring、numericIdはnumber（省略可能） |
| `frontend/app/composables/team/useTeamCrud.ts` | `89970c29bf2f57de3c6597a186ae54bd5332bb84` | getTeamの詳細応答を無加工で返す |
| `frontend/app/composables/useTeamAccessGate.ts` | `8e2388a8febb6e9a56737e1dd9143e9925051135` | teamを返す。取得開始時はstateをloadingにするが旧teamは保持し、古い応答はseq/slugで捨てる |

既存のゲート応答を再利用し、追加のチーム詳細取得や所属一覧への置換は行っていない。ゲートが ok に変わった時点の URL 識別子を記録し、URL が変わった時点で同期的に失効させる。検索にはこの記録と現在の URL の完全一致が必要。詳細応答の slug（旧応答で省略時は id）との比較に限り、大文字小文字の違いを許容する。slugが存在するときはそれを優先し、idの一致で別チームのslugを上書きしない。

検索のteamIdはnumericIdだけを根拠にする。URL文字列のNumber化や、別のチーム・数値IDへのフォールバックは行わない。欠落・0・負数・小数・NaN・Infinity・安全整数外はAPIへ送らず、既存の翻訳済み取得失敗表示を出す。詳細不足の再試行ではゲートを取り直す。詳細・新規作成へのURLには元のslugを残す。

## 試験と限定

初回の `team-jobs-slug.spec.ts` は実ページをmountSuspendedで描画し、APIとゲートをモックして16件を検証する。先行2131版では16件すべてred、修正後は16件green。2131の応答競合10件と併せて26件すべてgreenだった。

- 英数字slugで一覧・フィルタ・ページ取得がnumericIdを使い、詳細/新規作成のURLはslugを維持する。
- slug無し旧応答のid互換、数字のURLでもURLからIDを推定しないことを確認した。
- 数値の各境界、既存文言だけのエラー通知、再試行時の詳細再取得を確認した。
- チーム切替直後のgateがまだokの同期区間、loading中の旧team保持、notFound/error、slug/idの不一致では旧IDを使わない。
- 先行2131の古い成功・失敗・finally・最新失敗・ゲート切替・往復・破棄の期待値を維持した。

Nuxt 3.21.11 / Vue 3.5.43 / Vitest 4.1.0の専用最小環境で実行。ページの検証コピーは実装元と同一内容で、原本版への差し替えは検証コピー側でだけ行った。これは実BEとの通信や実機の代替ではない。`git diff --check` は成功した。

12月29日、URL と保存済み slug の大文字小文字が異なる場合と、切替時に前のチームの通知が遅れる場合の5件を追加した。初回の追加試験では3件が失敗した。さらに独立検分で、旧ゲートの成功直後に URL が変わると、遅れて届く通知が新しい URL の検索を開始することを確認した。Vue の通知順序を再現した試験でも修正前に失敗し、修正後は関連2ファイル31件が合格した。API は代替しており、実機での確認は残る。

フルリポジトリのNuxt typecheck・eslint・既存全体試験・正式CI、権限あり・なし・他チームの実機E2E、独立探索は未実施。実機では英数字slugのチーム画面から求人一覧へ入り、絞込・ページ変更・チーム切替を確認する必要がある。
