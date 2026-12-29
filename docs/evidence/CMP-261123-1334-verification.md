# CMP-261123-1334 検分・実機・独立探索

2026-12-28 JST、main `fcd77ce830ea2e798ec8787771f260841247ab39` を対象に確認した。[実装 #4808](https://github.com/Mannschaft2026/mannschaft/pull/4808) の head は `d328c1212c3dc2bc42b60b5bb878528a47142f0f`、[Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/45129284880) の UTC 検証ステップは成功。PR の red/green と、設定・契約試験の対応を確認した。

MySQL Connector/J 9.6.0、MySQL 8.0.46 の一時表で UTC 接続後に JVM 既定を Asia/Tokyo に切り替えて `setDate` し、SQL の文字列変換で DATE 生値を確認した。既定設定では 2026-03-10、2026-01-31、2026-12-31、2028-02-29、2027-01-01 のいずれも前日になり、現行の `cacheDefaultTimeZone=false` では入力日と一致した。設定は比較用接続でのみ変更した。

同 main を UTC 指定で起動し、専用 MySQL・Valkey と実アプリ、Chromium で個人 TODO を操作した。開始日と期限を年越し（2026-12-31、2027-01-01）および月末・閏日（2028-01-31、2028-02-29）に設定し、作成後とタイトルのみ更新後に DB 生値が一致し、再読込後の画面でも一致した。POST 201、PUT 200 を確認。初回の操作スクリプトは入力欄の選択を誤って検索に失敗し、対象と送信タイトルを照合した再実行で成功した。

UTC 指定の契約試験は対象5クラス15件が成功、失敗・スキップ各0。内訳は DateColumnTimeZoneShiftDriverContractTest 2、DateColumnTimeZoneShiftIT 2、TimeZoneStorageBasisGuardTest 5、ServerTimeZoneBootstrapTest 5、LogbackProdTimeZoneGuardTest 1。Spring 起動時のゾーン設定と、接続生成後のゾーン変更を再現する試験は別に評価した。

実機後、別のテストユーザーとブラウザーコンテキストを使った3人が、操作手順を共有せず個人 TODO の日程管理を探索した。中断復帰・編集取消・開始日変更、スマートフォンでの年越し・閏日、米国西海岸の年越しと夏時間開始日の入力・再読込で日付保持を確認した。狭幅表示、開始日と期限の逆転、海外での「今日」の分類には別の問題を観測した。日付の生値が前日になる現象とは区別する。実時間の午前0時通過と夏時間終了日は未検証。

2026-12-29 に main `9c2a08c3128249307ba7aa157761bed2fcf6a5f7` と照合し、上記3契約試験と共有設定は検証対象から変更されていない。個人 TODO の作成・更新経路には認可済みスコープとロック等の後続変更があるため、実機結果はあくまで検証時の SHA に対する結果である。JVM 起動順序と DataSource 番人の完了判定は CMP-261123-1335 の別件である。
