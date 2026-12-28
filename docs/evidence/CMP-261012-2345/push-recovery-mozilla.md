# Mozilla Autopush を経由する復旧試験

## 構成

検証コミットは `21eca168113c6982bdfb4d00969b26be49182eb0`。BE・FE・復旧 BE は同一 SHA の検証コピー。両 JVM は同一の JAR を使用した。SHA-256 は `d7a2e75a4d9044b2d4441261e490c9a89af8525cbc00281e517f671ecb6c929c`。

専用の BE 18088、FE 13088、MySQL 13369、Valkey 16389 を用い、開発ブランチのコードを起動した。Firefox は隔離プロファイルと仮想 X 画面で実行し、通知は Dunst が表示。Cloud の標準プロキシと CA を Firefox と JVM に設定し、Mozilla の正規 Autopush を利用した。購読は製品の `/sw-custom.js` を実 FE のオリジンで登録し、ブラウザの `PushManager.subscribe` で取得。アプリの既存購読 API でテスト利用者へひも付けた。購読 URL・鍵は証跡に保存していない。

環境単体の先行試験では、Mozilla が暗号化した Web Push を HTTP 201 で受け付け、Firefox の Service Worker に届いたイベント、`getNotifications()` の表示、Dunst の実画面を確認した。`external-probe-result.json` と `external-probe-display.png` を保全した。この試験と以下の実アプリ試験は別の購読を使用。

## アプリの停止前

実チームの確認依頼を2件作成し、元の確認依頼配信が完了した後で、利用者に Firefox の外部購読を登録した。専用DBの ShedLock で自動リマインドの Push ワーカーだけを保留し、実リマインドバッチを稼働。受信者の通知20と26の配信予約が両方とも `PENDING`、送信試行0であることを確認した。

Firefox で `/notifications` のID26の「既読にする」を操作した。UIが「未読にする」へ変わり、DBでもID26だけが既読、ID20は未読。OS通知は両方とも未表示。この状態を `autopush-app-before.json` と `autopush-app-before.png` に記録した。

15:37:16 UTC に検証用BEの JVM を SIGKILL し、専用ポートが閉じたことを確認。旧検証レシートは `signal=SIGKILL`、`cleanup=removed`。新しい JVM を同じ JAR、専用DB、専用ポートで起動した。Firefox の購読とプロファイルは維持した。

## 復旧後

旧 JVM は PID 46757、復旧 JVM は PID 47718。15:40:01 UTC に新しい JVM の health UP を確認し、専用のワーカーロックを解除した。既読を変更した操作は停止前の1回だけで、復旧後に通知予約を書き換えていない。

| 通知 | 受信箱の状態 | 予約の最終結果 | Firefox と OS の通知 |
|---|---|---|---|
| ID20 | 未読 | `SENT`、試行1、成功記録あり | Mozilla Autopush を経由し、同じ ID の通知が1件表示された |
| ID26 | 既読 | `SKIPPED`、試行0、成功記録なし | 表示されなかった |

15:40:11 UTC の確認で、Firefox の `getNotifications()` と仮想画面右上の Dunst バナーに未読の通知だけが表示された。追加の観測区間でも既読通知の表示はなかった。結果は `autopush-app-after.json`、画面は `autopush-app-notification.png` に保全した。ブラウザから購読を解除して終了。

ワーカー保留は対象通知を未配信の状態で強制停止するための試験手順。送信中にプロバイダー受付とDBへの成功記録の間で停止した場合や、Chrome・実物のモバイル端末での表示にはこの結果を適用しない。購読先ごとの以前の成功による抑止は、前回のローカルHTTP受け口の試験で別に確認した。

専用BE・FE、X・通知デーモン、専用MySQL・Valkeyを終了した。復旧 BE の検証レシートのみ JVM 終了時の確認中断で `retained` となったため、所有マーカーと終了を照合して該当コピーを撤去した。検証 runner の `--check` に要処置なし。試験用の鍵、Firefox プロファイル、一時ディレクトリと専用 worktree を撤去し、証跡を保全した。
