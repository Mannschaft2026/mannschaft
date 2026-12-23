# CMP-261002-0803 学校出欠の一括取得・保存

- [実装PR #6057](https://github.com/Mannschaft2026/mannschaft/pull/6057) の HEAD は `ea93c8449edac15fc3642ba912b4eef2727b725b`。最新 main の `bdfd73762f463c405684073c41664514f88da5c3` を実行対象とし、実装の採用と対象ファイルの一致を確認した。
- [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/50697650018) と [Frontend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/50697649996) が成功。時刻規約、日時の契約、非JST、OpenAPI・ER差分、軽量検査も通過。変更範囲、API契約、日次保存の競合・通知境界を検分した。

## 変更前と修正後の実 MySQL

| 経路 | 変更前 | 修正後 |
| --- | --- | --- |
| 時限候補 1→200人 | SELECT 2→201文 | SELECT 各2文。第1時限・空は1文 |
| 日次点呼 新規1→200人 | SELECT/INSERT 各1→200文 | SELECT 2文、INSERT 1文 |
| 日次点呼 既存1→200人 | SELECT/UPDATE 各1→200文 | SELECT 1文、UPDATE 1文 |
| 日次点呼 混在2→200人 | SELECT/INSERT/UPDATE 2/1/1→200/100/100文 | SELECT 2文、INSERT・UPDATE 各1文 |

修正前の試練では実行文数のアサーションが失敗した。修正後は実行文数、対象行、既存の保存ID、UTC時刻、混在時の409と敗者側の先行 UPDATE の全件ロールバックを確認した。通知のトランザクション境界も回帰確認した。

## 採用後の実機と独立探索

2026-12-21 JST、固定した同一mainの実Spring BE・実Nuxt FE・MySQL 8.0・Valkeyと合成データを使い、通常ログインから3件が成功した。担任が学級画面から日次点呼を開き、同日2回の保存はいずれもHTTP 201と totalCount=1。学級の合成生徒64の同じ保存行8が ATTENDING から UNDECIDED に変わり、再読込後も確認した。閲覧委任者は第2時限を画面で選択し、旧候補GET 200と前時限の欠席を画面で確認。記録操作は無効、start-candidatesと時限POSTは発生せず、一般メンバーの閲覧も拒否された。

別の合成学級・合成利用者で独立探索を行った。初回の欠席理由とコメントが保存され、同日再送では両項目が解除され、同一行が出席へ更新された。読取専用の委任者では旧第2時限候補が前時限状態を返し、別学級の生徒が含まれず、記録操作およびstart-candidatesは発生しなかった。探索が作成した学級の有効行は後片付け後に0件だった。

独立探索の変更前は欠席から出席に変えても、送信本文に欠席理由が残っていた。Vitestでも旧UIの残留を再現し、修正後は関連70件が通過した。日次点呼の既存集計欄にある件数の空表示は、変更前にもある画面とAPIの項目名の差として記録した。
