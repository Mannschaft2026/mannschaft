# CMP-261231-1620 アリシゼーション

SHA b3b3457c（最終 head 903652e0 ではない。差は [real.md](CMP-261231-1620-real.md) の「実行条件」）。環境・ロール・データは real.md と同じ。スクリーンショット（shots/ 配下）はリポジトリの外に保管し、ここには含めない。

本変更の欠陥: なし。


| 項目 | ロール | URL | 観測 | 合否 | スクショ |
|---|---|---|---|---|---|
| すべて既読（チーム） | T1M | /dashboard | 枠内の3件だけを read-batch（feedIds 8,5,2）。バッジとボタンが消え、既読行は3件だけ。DENIED の告知には書かない | 合格 | shots/ex-read-1before.png、ex-read-2after.png |
| すべて既読（組織） | OM | /dashboard（組織） | 表示中の3件が既読、バッジが消える | 合格 | shots/ex-read-om.png |
| 組織一覧とのずれ | T1M | GET /organizations/{org}/announcements | ダッシュボードは3件、一覧は locked の1件だけ（委任の members・bulletin は載らない）。件数は一致しないが直属判定の仕様どおり | 仕様（要認識） | - |
| 「すべてのお知らせ」 | T1M | /teams/{t1}/announcements | ウィジェットに組織の告知が並ぶのに、遷移先は「未読 0 件／新しいお知らせはありません」（チーム告知だけの一覧）。範囲外候補 | - | shots/ex-read-3allpage.png |
| 組織の「もっと見る」 | OM | /organizations/{org}/announcements | ウィジェットに「すべてのお知らせ」は無く、URL を直打ちすると「ページは見つかりません」（既知 CMP-261208-0926） | - | shots/ex-orglist-page.png |
| LOCKED を押す | T1M,T1A,BUY,OM | /dashboard | 「会費のお支払いが必要です」＋項目名・金額＋「お支払いして閲覧する」。既読 API は呼ばれず、未読のまま | 合格 | shots/T1M-WA-r1620-locked-ALL.png |
| LOCKED を押す（SUPPORTER） | T1S,OS | /dashboard | 購入ボタンは無く「メンバーになると…管理者にお問い合わせください」。OS には「組織のページを見る」リンクあり、T1S（チームのダッシュボード）には無し | 合格 | shots/T1S-WA-r1620-locked-ALL.png、OS-WA-r1620-locked-ALL.png |
| 購入の導線 | T1M,OM | /dashboard → /payments/subscribe/{item} | ボタンで支払い画面（対象の選択）へ到達。Stripe が無いため決済は未完了。組織直属でないチームメンバー T1M も到達する（決済が通るかは未確認） | 合格（到達まで） | shots/ex-buy-T1M-click.png、ex-buy-OM-click.png |
| 購入後に FULL へ戻る | T1M,OM（T1A は対照） | TD、OD、/blog/posts/{slug}?organizationId= | 手動入金の後、locked・nlocked が FULL。プレビューは本文、T1M は「元ページを開く」で記事を表示。未購入の T1A は LOCKED のまま。購入した支払い項目の hidden も T1M に FULL で出る | 合格 | shots/ex-buy-T1M-after-preview.png |
| 可視性を下げた直後（古い画面から押す） | T1M | /dashboard | public→PRIVATE の直後に押すと preview 404、「公開が終了したため、一覧から取り除きました」で項目が消え、未読数も減る。再読込・API でも出ない | 合格 | shots/ex-change-stale-public-ALL.png |
| 課金を掛けた直後（古い画面から押す） | T1M,OM | /dashboard | 押すとロック表示。開いたままの一覧の行には抜粋が残り、再読込で題名だけになる。API は直後から LOCKED | 合格 | shots/ex-change-stale-public-T1.png、ex-change-reload.png |
| 題名非表示の課金に変えた直後 | T1M,OA | TD、OD | 直後から項目が消える（OA も） | 合格 | - |
| 元に戻した直後 | T1M | TD | 可視性・課金を戻すと FULL で再び出る | 合格 | - |
| ブログ側の表示 | OS（未購入） | GET /api/v1/blog/posts… | private・bought・hidden・locked の直打ちは 404 CMS_001。一覧に本文・hidden の題名は出ない | 合格 | - |

## 範囲外の欠陥の候補
1. 課金ゲートの付け直しが 500。同じ支払い項目のゲートがある記事に PUT /api/v1/organizations/{id}/content-payment-gates を再送する（isTitleHidden の切り替えなど）と 500 COMMON_999（`uq_cpg_item_content` の重複。削除より先に insert）。gates=[] で一度消すと通る。画面からの再現は未確認。起票済み CMP-261206-2130（P2）
2. 告知ウィザードの channel=BLOG_POST の記事が DRAFT のままで、告知は作られるが公開状態の条件でダッシュボードに出ない（OA にも）。画面のウィザードからの操作は未確認。起票済み CMP-261210-2028（P3）
3. ウィザード経由の告知は excerpt_cache が NULL（通常のお知らせ化は本文の抜粋が入る）。起票 CMP-270102-2204
4. チームのダッシュボードの「すべてのお知らせ」の遷移先に組織の告知が無い。起票済み CMP-261101-2005（組織側の一覧画面の欠落は CMP-261208-0926）
5. LOCKED の項目は押しても既読にならず、未読バッジを消す手段は「すべて既読」だけ（仕様の可能性あり）。起票 CMP-270102-2205
