# CMP-261231-1138 探索（アリシゼーション）

SHA f0494627。環境・ロール・データは real.md と同じ。生の観測値（del.json、ex.json、pin2.txt）とスクショ（shots/ 配下）はリポジトリの外に保管し、ここには含めない。

本変更の欠陥: なし。

| 項目 | ロール | URL | 観測 | 合否 | スクショ |
|---|---|---|---|---|---|
| 1 開いたままのダッシュボードで消えた告知を押す | OM | /dashboard | preview 404 → ダイアログ「お探しの情報を表示できませんでした」+ トースト「公開が終了したため、一覧から取り除きました」。一覧から消える。読み込みは止まる | 合格 | stale-OM-dashboard.png |
| 2 開いたままの告知一覧で押す | T1M | /teams/{t1}/announcements | 同上 | 合格 | stale-T1M-teamAnn.png |
| 3 開いたままの受信箱の告知リンクを押す | OM | /inbox → /announcements/15 | 「このページは見つかりませんでした」。無限読み込みではないが、生きている告知（/announcements/17）でも同じ画面になる（範囲外の候補1） | 範囲外の欠陥 | stale-OM-inbox.png、ex-inbox-link-live.png |
| 4 削除後に受信箱を開き直す | 全主体 | /inbox | 消えた告知の行は出ない（リンク自体が無くなる） | 合格 | after-*-inbox.png |
| 5 消えたスレッドの URL 直打ち（検索結果・古いリンク相当） | OM,T1M | …/bulletin?threadId=13、16、24（孤児） | 「お探しの情報を表示できませんでした」+ トースト「スレッドが見つかりません」。読み込みは止まる。組織側はトーストが2つ出る（範囲外の候補3） | 合格 | ex-thread-url-*.png |
| 6 通知からの遷移 | 全主体 | notifications テーブル | 掲示板投稿・お知らせ化の通知は作られない。告知へ飛ぶ通知は無い（アンケート公開通知はアンケート詳細へ） | 該当なし | - |
| 7 管理者が消えた告知を片付ける導線 | OA | ウィジェット、一覧、PATCH pin、DELETE | 一覧に出ないので画面の導線は無い。API も DELETE・PATCH pin とも 404 ANNOUNCE_001。行（10件、うちピン行は残る）は DB に残る。枠は空くので実害は無い（台帳 CMP-261122-1302・1438 の材料） | 記録 | ex-org-bulletin-list.png |
| 8 アンケートの専用スレッドを消した後のアンケート詳細 | OM,OA | /surveys/1?scope=…、/surveys/2（下書き） | 「掲示板で議論する」が出なくなるだけ。回答・集計・管理は使える。GET /api/v1/surveys/{id}/thread は 404。エラー表示・読み込みの滞りなし。作り直す導線は無い | 合格（記録） | ex-survey-deadthread.png、ex-survey-deadthread-admin.png、ex-survey-draft-deadthread.png |
| 9 対照: 生きた専用スレッドのボタンを押す | OM | /surveys/3 → /organizations/4/bulletin | 数値 ID の URL へ飛び「見つかりません」（範囲外の候補2） | 範囲外の欠陥 | ex-survey-livethread.png、ex-survey-thread-link-clicked.png |

## 範囲外の既存の不具合（候補）
1. 受信箱の「お知らせ」の行のリンクが、全件 404 の画面へ飛ぶ（台帳に該当行を見つけられなかった。影響大）
   - 再現: 組織 MEMBER が /inbox を開き、生きている告知の題名を押す
   - 実際: /announcements/{feedId} で「このページは見つかりませんでした」
   - 根拠: backend AnnouncementInboxAdapter#toDto が actionUrl に "/announcements/" + feedId を入れる。frontend/app/pages に announcements の直下ルートが無い。InboxList.vue は actionUrl をそのまま NuxtLink にする
2. アンケート詳細の「掲示板で議論する」が「見つかりません」になる: 起票済み CMP-261227-0934。組織スコープでも再現した
3. 存在しないスレッドの ?threadId= を組織の掲示板で開くと、エラーのトーストが2つ出る（詳細 GET 404 が2回）。チーム側は1つ。軽微
   - 根拠: ex-thread-url-dead-ORG / orphan の API ログ。pages/organizations/[slug]/bulletin.vue は watch と onMounted の両方から読み込む（原因は見立て）
4. アンケートの専用スレッドは通常のスレッドと同じ確認文で削除でき、消すと作り直せない（アンケート側は黙ってボタンが消える）。仕様の意図は要確認
5. （参考・要確認）組織の GUEST にもアンケート公開の通知が届き、受信箱に出る。仕様の意図は確認していない

画面の組織告知一覧が無い点は起票済み（CMP-261208-0926）。
