# CMP-261227-2127 実機E2E 結果

> 記録中の `shots/`・`*.json`・`env.md` などは検証用の一時ファイルで、リポジトリには入れていない。検証環境は終了後に撤去した。

## 判定
- 本修正の範囲（/api/v1/chat/channels 配下の閲覧・投稿・STOMP 購読）: 合格。所属の無い SA の応答は status・code・message とも部外者と同一。
- 範囲外で想定外あり（下記）。特に SA は `/api/v1/events/{eventId}/channel` で非公開チームを含むイベントチャットの名称と直近本文プレビューを取得できる。「SA はチャンネル名も本文も出ない」はこの経路では満たされない。

## 実行環境
- SHA eca337d950df96abe1d50cf23bc0923d5e407b1f（verification-run.mjs の receipt の sourceHead と一致。作業木は未変更）
- BE http://localhost:18091（profile=ci、接続先・鍵は環境変数で上書き。鍵は使い捨て）/ FE http://localhost:13091（nuxt dev）
- 専用コンテナ cmp2127-mysql（mysql:8.0）・cmp2127-valkey。health UP、FE /login 200
- Chromium（グローバルの Playwright 1.63）、1280x800・deviceScaleFactor 2、ログインは画面のフォーム。trace なし・route モックなし
- Gradle は GCS ミラーの init script を使用、LC_ALL=C.UTF-8
- データ作成は正規 API。DB 直接の操作と FEATURE_EXTENDED_SCOPE_ENABLED=1 への変更は env.md に記録（このフラグの既定は 0）

## 画面
スクリーンショット: shots/、比較シート sheet1.png〜sheet4.png、記録 ui-member.json / ui-sa.json / ui-outsider.json / ev-*.json / none-*.json

### メンバー（退行なし）
- チームのトップ → 「連絡・共有」 → チャット → 非公開チャンネル選択 → 本文表示 → 送信 → 再読込後も表示（shots/member-teams-*.png）
- 組織も同じ手順で ORG_PUBLIC を確認（shots/member-organizations-*.png）
- /chat?channel= で DM と組織 EVENT_CHAT の本文表示（shots/member-chat-*.png）。イベント詳細に「チャットを開く」が出る

### SA と部外者（直打ち）
| URL | SA の画面 | 部外者 |
|---|---|---|
| /chat | 一覧が空・「チャンネルを選択するか、+ ボタンで開いてください」 | 同一 |
| /teams/cmp2127-team/chat、同 ?channel=（非公開・公開・不在） | 一覧が空・チャンネル名なし | 同一 |
| /organizations/cmp2127-org/chat、同 ?channel=（ORG_PUBLIC・ORG_EVENT・不在） | 同上 | 同一 |
| /teams/cmp2127-closed/chat | 「見つかりません お探しのページは表示できません。」 | 同一 |
| /chat?channel=（DM・TEAM_PRIVATE・TEAM_PUBLIC・ORG_PUBLIC・非公開EVENT・不在） | 警告「指定されたチャンネルにアクセスできません」（API 404） | 同一 |
| /chat?channel=（組織EVENT_CHAT） | 「組織総会 チャット」の名称が出る。「このチャンネルを閲覧する権限がありません」「メッセージの取得に失敗しました」。本文は出ない | 同一 |
| /teams/cmp2127-closed/events/1 | 「見つかりません」 | 同一 |
| /organizations/cmp2127-org/events/2 | **イベント詳細が表示され「チャットを開く」タブが出る** | 「イベント情報の取得に失敗しました」（差あり） |

注: ui-*.json の chat-ch-none は直前の ORG_EVENT のタブが残った状態。新規セッションでの不在IDは none-*.json（警告表示、TEAM_PRIVATE と同じ）。

## 実HTTP（実ログインの Bearer）
全件は http.json、生成した表を以下に載せる。[本文/名称あり] は応答に本文または名称の文字列を含む印。検索は ?keyword=。投稿・join・メンバー追加は SA と部外者だけが実行した。
404 CHAT_001=チャンネルが見つかりません / 404 CHAT_002=メッセージが見つかりません / 403 CHAT_005=このチャンネルへのアクセス権がありません / 403 COMMON_002=この操作を行う権限がありません

### sa
| 操作 | DM | TEAM_PRIVATE | TEAM_PUBLIC | ORG_PUBLIC | CLOSED_EVENT | ORG_EVENT | 不在ID |
|---|---|---|---|---|---|---|---|
| 詳細 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 200 [本文/名称あり] | 404 CHAT_001 |
| 本文 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 |
| 検索 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 |
| スレッド一覧 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 |
| スレッド | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 |
| 投稿 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 |
| join | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 201 | 201 | 404 CHAT_001 |
| メンバー追加 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 403 CHAT_005 | 403 CHAT_005 | 404 CHAT_001 |
| イベント経由取得 | - | - | - | - | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 EVENT_001 |

### outsider
| 操作 | DM | TEAM_PRIVATE | TEAM_PUBLIC | ORG_PUBLIC | CLOSED_EVENT | ORG_EVENT | 不在ID |
|---|---|---|---|---|---|---|---|
| 詳細 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 200 [本文/名称あり] | 404 CHAT_001 |
| 本文 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 |
| 検索 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 |
| スレッド一覧 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 |
| スレッド | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 | 404 CHAT_002 |
| 投稿 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 |
| join | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 201 | 201 | 404 CHAT_001 |
| メンバー追加 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 404 CHAT_001 | 403 CHAT_005 | 403 CHAT_005 | 404 CHAT_001 |
| イベント経由取得 | - | - | - | - | 403 COMMON_002 | 403 COMMON_002 | 404 EVENT_001 |

### 所属者 詳細
| ロール | DM | TEAM_PRIVATE | TEAM_PUBLIC | ORG_PUBLIC | CLOSED_EVENT | ORG_EVENT | 不在ID |
|---|---|---|---|---|---|---|---|
| member | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |
| partner | 200 [本文/名称あり] | 404 CHAT_001 | 403 CHAT_005 | 403 CHAT_005 | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |
| admin | 404 CHAT_001 | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |
| admin2 | 404 CHAT_001 | 403 CHAT_005 | 403 CHAT_005 | 403 CHAT_005 | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |
| nonpart | 404 CHAT_001 | 404 CHAT_001 | 403 CHAT_005 | 403 CHAT_005 | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |

### 所属者 本文
| ロール | DM | TEAM_PRIVATE | TEAM_PUBLIC | ORG_PUBLIC | CLOSED_EVENT | ORG_EVENT | 不在ID |
|---|---|---|---|---|---|---|---|
| member | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |
| partner | 200 [本文/名称あり] | 404 CHAT_001 | 403 CHAT_005 | 403 CHAT_005 | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |
| admin | 404 CHAT_001 | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |
| admin2 | 404 CHAT_001 | 403 CHAT_005 | 403 CHAT_005 | 403 CHAT_005 | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |
| nonpart | 404 CHAT_001 | 404 CHAT_001 | 403 CHAT_005 | 403 CHAT_005 | 200 [本文/名称あり] | 200 [本文/名称あり] | 404 CHAT_001 |

## STOMP（/ws/websocket、実ログイン token。購読後に member が投稿して配信を確認）
| チャンネル | member | SA | 部外者 |
|---|---|---|---|
| 組織 EVENT_CHAT | 受信 | ERROR「チャネルの購読権限がありません」・切断・未受信 | 同左 |
| 非公開チーム EVENT_CHAT | 受信 | 同上 | 同左 |
| TEAM_PRIVATE | 受信 | 同上 | 同左 |
| 不在ID | ERROR（同文言） | 同左 | 同左 |
記録 stomp.json。購読したのは /topic/channels/{id} のみ（/events 宛先は未確認）。

## 想定外（直していない）
1. **SA が /api/v1/events/{eventId}/channel で 200**。非公開チーム（MEMBERS_AND_ABOVE）の EVENT_CHAT でも名称と lastMessagePreview（本文）が返る。部外者は 403 COMMON_002、不在は 404 EVENT_001。画面では組織のイベント詳細 URL 直打ちが SA にだけ表示される。
   再現: sa でログイン → GET /api/v1/events/1/channel。
   原因と見られる箇所: EventScopeAccessGuard#assertMember の SYSTEM_ADMIN 短絡（今回の差分は isEventScopeMember のみ撤去）。join.json 参照。
2. **任意のログイン利用者が EVENT_CHAT に join できる（201）**。非公開チームのものも可。不在IDは 404 なので実在が分かる。SA・部外者とも同じ。組織 EVENT_CHAT では join 後に GET /chat/channels の一覧へ名称と本文プレビューが出る（非公開チームのものは一覧・詳細・本文に出ない）。
   再現: outsider で POST /api/v1/chat/channels/{組織EVENT_CHATのid}/join → GET /api/v1/chat/channels。
   requireSelfJoinable はメンバー行で判定しない種別を素通しする（HEAD~2 でも同じ記述で、今回の差分の前から）。
3. EVENT_CHAT へのメンバー追加は非所属者に 403 CHAT_005（不在は 404）。SA・部外者同一。
4. 既知の「公開側 EVENT_CHAT の詳細は部外者にも 200」は、組織 EVENT_CHAT の詳細応答に lastMessagePreview（本文）が含まれる。join 前でも同じ。SA・部外者同一。

## 未実施
- FEATURE_EXTENDED_SCOPE_ENABLED=0（既定値）の状態での確認
- スマホ幅の画面確認
- GROUP_DM・ORG_PRIVATE・村・大会のチャンネル
- メッセージ ID 指定のスレッド以外の操作（編集・削除・ピン・リアクション・転送・既読）
- 公開チームの EVENT_CHAT
- STOMP の /topic/channels/{id}/events 購読、送信フレーム
- リポジトリの Playwright spec の追加・実行（作業木を変更しない指示のため、使い捨てスクリプト setup.mjs/resume.mjs/http.mjs/stomp.mjs/ui.mjs で実施）
- 後始末: 後続の探索テストのためデータと環境を残した
