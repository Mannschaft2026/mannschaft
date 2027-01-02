# CMP-261230-0000 実機E2E 結果

> 記録中の `shots/`・`*.json`・`env.md` などは検証用の一時ファイルで、リポジトリには入れていない。

## 判定
- R9（a800dd8686）: 不正行を持つ部外者の個人設定・既読は不在 ID と同一になり、行は不変。他の経路の棚卸しで差が残るものは「想定外」6〜8（直していない）。
- R1〜R7 は、下表の確認範囲ですべて期待どおり。
- 当初の実測で見つかった村ロビー・大会チャットのチャンネル管理の塗り残し（下記 1）は、この戦役で修正し、再実測した（R8）。

## 実行環境
- SHA（R1〜R7）: b7dfeede5b90cf041c4e65cdb7fb6fc7c136ca3c（当時の BE・FE receipt の sourceHead と一致）
- SHA（R8）: b526cfe177eaf4b520a4d1f369a67773b4d1a3e3（BE・FE を起動し直した receipt の sourceHead と一致）
- SHA（R9）: a800dd86868fd98ff835c728a92bf535a6421a20（BE・FE を起動し直した）。b526cfe177 との差分は `ChatChannelAccessGuard#requireOwnMemberForWrite`、同 IT、`docs/features/F04.2_chat.md` の3ファイル。R1〜R8 は R9 の SHA では再実行していない
- SHA（R10・最終）: 715b20b44c4a3c72d99633256033ccd469fca345（BE・FE を起動し直した receipt の sourceHead と一致）。a800dd8686 との差分は `ChatChannelFacade`・`ChatMembershipInviteController`、IT、番人の登録表 `AuthzTxFacadeRegistryArchTest`、`docs/features/F04.2_chat.md`。R1〜R9 は下の R10-b の主要点だけを再確認し、全項目の再実行はしていない
- b7dfeede5b と b526cfe177 の差分は3ファイルだけ: `ChatChannelAccessGuard.java`（`requireChannelAdminAccess` の teamId/organizationId が NULL の分岐に判定を追加）、`ChatNonGatedChannelConcealmentContractIT.java`、`docs/features/F04.2_chat.md`。FE のコードは不変。R1〜R7 は R8 の SHA では再実行していない（join と /chat 一覧表示のみ R8 で再確認）
- BE http://localhost:18191（profile=ci、接続先は環境変数で上書き）/ FE http://localhost:13191（nuxt dev）
- 専用コンテナ cmp0000e-mysql（mysql:8.0）・cmp0000e-valkey。health UP、FE /login 200
- Chromium（グローバルの Playwright）、1280x800、ログインは画面のフォーム。trace なし・route モックなし
- Gradle はミラーの init script、LC_ALL=C.UTF-8
- データは正規 API で作成。DB 直接は ACTIVE 化・SYSTEM_ADMIN/ADMIN ロール付与・FEATURE_EXTENDED_SCOPE_ENABLED=1（既定 0）・不正行の INSERT と削除

## 人物
チーム会員（teamonly）/ 組織会員（orgonly）/ 両方の会員（member・partner・leaver）/ 部外者（outsider、他組織 ADMIN）/ 不正行を持つ部外者（intruder）/ 所属なし SYSTEM_ADMIN（sa）/ 限定公開チーム（SUPPORTERS_AND_ABOVE）のサポーター（supporter）/ 対象 ADMIN（admin・admin2）/ 村民（vmember）。メールは cmp0000e-<役>@example.com。

対象チャンネル: 組織・公開チーム・非公開チーム・限定公開チームのイベントチャット、村ロビー、非公開大会チャット、DM、チーム公開・非公開、組織公開。

## 期待と実測
| R | 期待 | 実測 |
|---|---|---|
| R1 join | 閲覧できない人は不在IDと同一の 404 CHAT_001、行が増えない | outsider・sa・intruder は6チャンネル全部、他の非所属の組合せも全部 status・本文（時刻除く）一致、行数不変。例外は supporter の自チームのイベントチャット 201（サポーターが閲覧できるスコープのため。不正ではないと判断） |
| R2 会員 | join 201、2回目は従来のエラー、画面で表示・送信 | 2回目 409 CHAT_004。組織・公開チーム・非公開チームは イベント詳細 → 「チャットを開く」タブ → リンク → 本文表示・送信・再読込後も表示、別ブラウザ（admin）に即時反映。/chat 一覧からの送信も確認。村ロビー・大会は /chat 一覧から |
| R3 不正行（unread_count=3、role は OWNER/ADMIN/MEMBER） | 一覧・ハブ・未読・直打ち・移行に出ない | GET /chat/channels は空、chat-hub（all_teams 有無）は空で totalUnread 0、unread-threads は 0、画面（ダッシュボード・/chat）に名称・本文なし。/chat?channel= は6件とも不在IDと同じ画面（警告「指定されたチャンネルにアクセスできません」・API 404）。詳細・本文・投稿・メンバー追加/除外・掲示板移行・他人のメッセージ削除は不在と同一、掲示板スレッドは作られない。STOMP 購読は ERROR・未配信（正会員は受信）。通知も来ない |
| R4 離脱と再加入 | 出なくなり、戻る | 画面の「チームから退出」「組織から退出」（204）後、一覧・ハブ・未読合計 0、直打ちは開けず join 404。招待で再加入後に一覧・ハブ・未読が復帰。村ロビーは API で退村・再入村して同様（詳細 404 → 200） |
| R5 自発的退出 | 204 で行が消える | TEAM_EVENT・CLOSED_EVENT・村・大会は 204・行 0。ORG_EVENT は注入した role=OWNER では 409 CHAT_014、MEMBER に直すと 204。行の無い人は不在と同一の 404 |
| R6 モデレーション削除 | 既存挙動のまま | sa・admin2（行なし）がイベントチャット3種の他人のメッセージを API で削除 204。部外者は 404 CHAT_002 |
| R7 退行 | DM・チーム・組織の一覧・未読・送受信 | 4種とも未読バッジ・ハブの件数が一致し、画面で送受信・即時反映 |
| R8 塗り残しの再実測（b526cfe177、API と /chat 画面） | 不正行の管理操作は不在と同一の 404、join と一覧は従来どおり | すべて期待どおり（下記「想定外」1） |
| R9 個人設定・既読ほか（a800dd8686、API と STOMP） | 不正行の部外者は不在 ID と同一、行は不変。会員は従来どおり | 下記「R9 の内訳」 |
| R10 招待発行の塗り残しと主要点の再確認（715b20b44c、API と画面） | 不正行の招待発行は不在と同一、DM 当事者は従来どおり招待できる | すべて期待どおり（下記「R10 の内訳」） |

### R10 の内訳
- a（招待発行）: MEMBER 行を持つ intruder の channel 5・6・7・10・11、行の無い sa・outsider の同5件が、不在 ID と status・本文（時刻等を除く）一致の 404 CHAT_001。閲覧できる行あり会員（member ch5・vmember ch10・admin ch11）は従来どおり 422 CHAT_016。admin が orgonly との DM（ch13、API で作成）から公開チームへ招待して 201、取消 204。その DM への intruder の招待は不在と同一
- b（API、r10.mjs、NG 0）: intruder・outsider・sa の join は5件とも不在と同一。intruder の詳細・本文・送信・settings・members/me・read・PATCH・DELETE・archive は不在と同一（settings・members/me・read は 400 CHAT_003）。chat_channel_members・chat_messages・チャンネルは不変。intruder の /chat/channels・chat-hub（all_teams 有無）・unread-threads に名称・本文なし、件数 0。会員は行を消してから join 201、送信 201、一覧に表示、read 204（member の組織・公開・非公開チームのイベント、vmember の村ロビー、admin の大会チャット）
- b の最後: intruder の本人退出は5件とも 204（再実行は 404 CHAT_001）。intruder の不正行は 0（残りは本人所有の ch12 の OWNER 行だけ）
- c（画面、1280x800 と 390x844）: member は組織・公開チーム・非公開チームのイベント詳細 → 「チャットを開く」で本文を表示し、送信・再読込後も表示。outsider の /chat?channel=5 と 987654321 は画面の文言・API（404）とも同じで、警告「指定されたチャンネルにアクセスできません」。名称・本文は出ない。console は期待した 404 だけ、5xx・pageerror 0
- 390 幅の公開・非公開チームの送信直後は、スクリプトの可視判定が false だった（同じ文言を持つ先頭要素が非表示のため）。スクリーンショットと再読込後の表示で送信を確認した

### R9 の内訳
対象は intruder（userId 20、channel 5・6・7・10・11 に MEMBER 行）。status と本文（時刻等を除く）を不在 ID と比較した。
- a: PATCH settings（本文あり・空）・PATCH members/me（本文あり・空）・POST read は5チャンネルすべて 400 CHAT_003 で不在と一致。chat_channel_members・chat_messages・チャンネルは不変
- b（差なし）: ブックマーク追加・解除、リアクション追加・削除、転送（元・先）、ピン留め・解除、スレッド取得、編集、削除、掲示板移行、添付アップロード URL、チャンネル詳細・本文・検索・スレッド一覧・送信・参加・メンバー追加・更新・削除・アーカイブ・解除・ロール変更・invite-to-zimmer・convert-to-group・アイコン upload-url・inquiry・招待取消、STOMP 購読（本体・/events は ERROR）、入力中通知（未配信。会員の送信は配信）、/app/chat.send（投稿されない）
- b（差あり）: 招待発行、添付ダウンロード URL（想定外 6・7）。フォルダへの channel 登録は応答が指定した ID を返すだけの違いで、DM_CHANNEL 登録はハブに何も出ない（CONTACT は想定外 8）
- c: member（組織・公開チーム・非公開チームのイベントチャット）・vmember（村ロビー）・admin（大会チャット）で settings 200・members/me 200・read 204（未読 0・最終既読あり）・チャンネル一覧に表示・本文 200・送信 201

5xx と pageerror は 0。console エラーは、拒否を期待した 404/403 と、intruder がイベント詳細を直打ちしたときの 403（ErrorReport）だけ。

## 想定外
2〜5・7・8 は直していない。6 は 715b20b44c で直し、R10 で再実測した。

1. **村ロビー・大会チャットの更新・削除・アーカイブが行の有無を根拠にする**（この戦役で修正し、再実測した）。b7dfeede5b では、不正行を持つ利用者の PATCH / DELETE / POST archive が 403 CHAT_005（不在は 404 CHAT_001）、role=OWNER の行では PATCH が 200 で改名できた。b526cfe177 で閲覧できない人を不在と同一にした。再実測（R8、API）: intruder に MEMBER 行・OWNER 行を INSERT し、村ロビー・大会チャットの PATCH / DELETE / POST archive / DELETE archive がすべて不在 ID と status・本文（時刻等除く）一致の 404 CHAT_001、name・is_archived・deleted_at は不変。注入行は削除した。outsider の join は両チャンネルとも不在と同一の 404、会員（vmember・admin、行を消してから）の join は 201、その MEMBER 行での PATCH / DELETE / archive は 403 CHAT_005。/chat 一覧に vmember は村ロビー、admin は大会チャット、member は組織・公開チームのイベントチャットが表示された。OWNER の不正行が生じる経路は未確認。
2. **所属の無い SYSTEM_ADMIN がチャンネルを改名・削除できる**。チーム公開/非公開・イベント3種・村・大会で PATCH 200・DELETE 204（組織公開と DM は未実行）。同メソッド冒頭の isSystemAdmin 短絡で、今回の差分は未変更（main での実行は未確認）。CLAUDE.md の「SYSTEM_ADMIN は運用管理専用」に反する。
3. sa は GET /api/v1/events/{eventId}/channel が 200 で、非公開チームのチャット名称と lastMessagePreview（本文）が返る。イベント詳細画面にも「チャットを開く」が出る（開くと 404）。CMP-261227-2127 の記録と同じ既存事象。
4. /chat のイベントチャットでは、スコープ ADMIN でもチャンネルのメンバー行が MEMBER なら他人のメッセージの削除ボタンが出ない（FE の canDeleteOthers は行のロールのみ）。API では削除できる。
5. 注入した sole OWNER の不正行は本人退出が 409 CHAT_014（上記 R5）。
6. 招待発行 `POST /api/v1/chat/channels/{id}/membership-invite` は、不正行を持つと 422 CHAT_016（文言は「DMチャンネルのみグループDMに変換できます」）、不在・行なしは 404 CHAT_001。判定が行の有無のみ（`ChatMembershipInviteCardService#resolveDmCounterpart`）。分かるのはチャンネルの実在と DM でないことで、件数・本文は出ない。（715b20b44c で修正。閲覧できない人は不在と同一の 404。閲覧できる人の 422 の文言は変えていない）
7. 添付ダウンロード URL は、閲覧できないチャンネルの添付キーが 404 CHAT_001、存在しないキーが 404 STORAGE_005（キーは `/` を含まない試験用の値を DB に入れて確認し、削除した。行の有無に依らないコード上の分岐）。実際の形式（`/` を含む）のキーは `%2F` が Tomcat で 400 になり、存在の有無に依らず同一（この EP で実キーを受け取れるのかは未確認）。
8. フォルダに itemType=CONTACT・任意の数値を登録すると、チャットハブにその userId の表示名が出る（関係の無い利用者でも）。チャンネルとは無関係の別件。

## 未実施
- R9: 予約送信・通知の経路、部外者本人が過去に送ったメッセージの編集・削除（不正行の intruder には自分の投稿が無い）、R9 の画面操作、部門大会チャット（実機データに無い。IT では対象）
- FEATURE_EXTENDED_SCOPE_ENABLED=0 の状態
- スマホ幅は R10 の c（イベントチャットの送受信と部外者の直打ち）だけ
- R10: 承諾型招待の画面操作（API で確認）、招待の承諾・辞退
- ディビジョン大会チャット、公開の大会連絡スペース、GROUP_DM、ORG_PRIVATE
- join（画面なし）と、sa・admin2 のモデレーション削除は API
- 大会チャットの資格喪失（離脱）と再加入
- Playwright spec の追加・実行（使い捨てスクリプトで実施）
- 後始末: 後続の探索テストのため環境とデータを残した。R10 で DM ch13（招待カード1件、取消済み）と r10- で始まる送信が増えた。改名・削除の確認で変わった chat_channels の name・deleted_at は DB で戻した
