# CMP-261229-2359 イベント API の SYSTEM_ADMIN 素通し撤去 — 実機E2E結果

- 実施日時: 2027-01-02 08:44 UTC（記録時刻）
- 検証 SHA: `66853dd12db7`（`git rev-parse` は下記の検証作業木で固定。製品コードの変更なし）
- 総合判定: **合格**（本件の確認項目に NG なし。本件の差分外の気づきは末尾）

## 環境

クラウド Linux コンテナ（Docker 無し）。MySQL 8.0（apt、utf8mb4_0900_ai_ci・UTC・log_bin_trust_function_creators=1）127.0.0.1:3306、Redis（Valkey の代用）6379、BE は `bootJar` を `--spring.profiles.active=ci`・ポート 18080、FE は `nuxt dev` ポート 13000、許可 origin と `NUXT_PUBLIC_API_BASE` / `NUXT_INTERNAL_API_BASE` は同じ組。ブラウザは Playwright Chromium（1280x800、deviceScaleFactor 1）。

`verification-run.mjs`（runner receipt）は使わず、隔離 worktree を直接ビルドした。空きポートは起動前に確認し、起動したプロセスは終了後に停止した。

## 前提データ

| 主体 | 内容 |
|---|---|
| a | 所属の無い SYSTEM_ADMIN（`user_roles` に SYSTEM_ADMIN を SQL で付与。`memberships` なし） |
| b | 部外者（一般アカウント、所属なし） |
| c | チーム ADMIN（一般アカウント。チーム・組織を API で作成した本人） |
| d | チーム・組織の MEMBER（`memberships` に SQL で追加） |

非公開（`MEMBERS_AND_ABOVE`）チームと非公開組織に、c が API でイベントを1件ずつ作成した。イベントチャットは作成時に自動生成され、各1件の本文とタイムテーブル項目を投稿した。アカウントはメール確認を省くため SQL で ACTIVE にした。`FEATURE_EXTENDED_SCOPE_ENABLED` はシステム管理 API で有効化した。

## 1. API: a と b の比較

各操作を a・b の順に実行し、HTTP ステータスと応答本文の文字列全体を比較した。下の26操作はすべて**完全一致**。下書き状態と公開後の2回実行し、どちらも不一致は0件だった。

略記: T=`/api/v1/teams/e2e-secret-team/events`、O=`/api/v1/organizations/e2e-secret-org/events`、E=`/api/v1/events`。イベント ID 1=チーム、2=組織。

| 主体 | 操作 | 期待 | 実測（a・b 同一） | 判定 |
|---|---|---|---|---|
| a, b | GET T/1、GET O/2 | 拒否・同一 | 403 COMMON_002「この操作を行う権限がありません」 | OK |
| a, b | GET E/1/channel、E/2/channel | 拒否・チャット名が出ない | 403 COMMON_002 | OK |
| a, b | GET E/{1,2}/timetable、E/{1,2}/registrations、T/1/rsvp-responses、O/2/rsvp-responses | 拒否 | 403 COMMON_002 | OK |
| a, b | PATCH T/1、O/2 | 拒否・DB 不変 | 403 COMMON_002 | OK |
| a, b | POST publish、cancel（T/1、O/2） | 拒否・DB 不変 | 403 COMMON_002 | OK |
| a, b | POST E/{1,2}/invite-tokens | 拒否・DB 不変 | 403 COMMON_002 | OK |
| a, b | GET E/{1,2}/delegations | 拒否 | 403 COMMON_002 | OK |
| a, b | GET T/999999（チームの不在 ID） | 存在する場合と同じ拒否 | 403 COMMON_002 | OK |
| a, b | GET O/999999（組織の不在 ID） | 同一 | 404 EVENT_001「イベントが見つかりません」 | OK（a=b。注1） |
| a, b | GET E/999999/channel、E/999999/delegations | 同一 | 404 EVENT_001 | OK |
| a, b | GET /api/v1/chat/channels/{1,2}/messages | 本文が出ない | 404 CHAT_001「チャンネルが見つかりません」 | OK |
| a, b | GET /api/v1/chat/channels | 対象チャットが出ない | 200 `{"data":[]}` | OK |

a・b の一連の操作の前後で、`events`・`event_guest_invite_tokens`・`event_timetable_items`・`event_registrations`・`event_rsvp_responses`・`event_delegations`・`chat_channels`・`chat_messages` の `CHECKSUM TABLE` と、`events` の状態・副題・概要・version、招待トークン件数は**不変**だった。

## 2. API: c と d の回帰

| 主体 | 操作 | 期待 | 実測 | 判定 |
|---|---|---|---|---|
| c | GET イベント詳細（チーム・組織）、channel、チャット本文、timetable、registrations、rsvp-responses、delegations | 200 | 200 | OK |
| c | PATCH T/1、PATCH O/2 | 成功 | 200、概要が更新された | OK |
| c | POST publish（T/1、O/2） | 成功 | 200、PUBLISHED | OK |
| c | POST E/1/invite-tokens | 成功 | 201、1件作成 | OK |
| d | GET イベント詳細・channel・チャット本文・timetable・registrations・rsvp-responses（チーム・組織） | 200 | 200 | OK |
| d | PATCH、publish、cancel、invite-tokens POST、delegations（チーム・組織） | 403・DB 不変 | 403 COMMON_002、DB 不変 | OK |

## 3. ブラウザ: ログイン後の URL 直打ち

4主体とも `/login` の画面からログインし、詳細 URL を直接開いた。a・b は画面の本文と API 呼び出し（順不同）が4 URL すべてで一致した。

| 主体 | URL | 期待 | 実測 | 判定 |
|---|---|---|---|---|
| a, b | /teams/e2e-secret-team/events/1 と /999999 | 拒否・不在の表示 | 「見つかりません／お探しのページは表示できません。」。イベント API は呼ばれない | OK |
| a, b | /organizations/e2e-secret-org/events/2 と /999999 | 拒否・不在の表示 | 本文は戻るリンクのみ。トースト「イベント情報の取得に失敗しました」。API は 2 が 403、999999 が 404（画面は同じ） | OK（注2） |
| a, b | 上の4 URL | イベント名・会場・概要・チャット本文が出ない | 出ない | OK |
| c | チーム・組織の詳細 | 正常表示・管理ボタンあり | イベント名・会場・概要、編集・キャンセル等、代理出席タブ、「チャットを開く」タブ | OK |
| d | チーム・組織の詳細 | 正常表示・管理ボタンなし | イベント名・会場・概要、「チャットを開く」タブ。編集・キャンセル・代理出席は出ない | OK |

画面のチャット本文はタブを開いて確認していない（c・d の本文取得は API の 200 で確認）。

| a | b |
|---|---|
| ![a チーム](a-team.png) | ![b チーム](b-team.png) |
| ![a 組織](a-org.png) | ![b 組織](b-org.png) |

| c | d |
|---|---|
| ![c チーム](c-team.png) | ![d チーム](d-team.png) |

## 本件の差分外の気づき（a と b で同一。修正していない）

1. 組織スコープは、部外者に対して存在するイベント ID が 403、不在 ID が 404 になり、ID の実在を判別できる。再現: b で `GET /api/v1/organizations/{org}/events/{存在するID}` と `.../999999` を比べる。`EventScopeAccessGuard.requireScopeMember` が「組織は従来の確認順を維持」としている既存の仕様。
2. 組織のイベント詳細 `/organizations/[slug]/events/[eventId]` はチーム版のようなアクセスゲートが無く、拒否・不在では空白の画面とトーストだけになる。再現: b で当該 URL を直打ちする。
3. 同じ画面で `EventDetail.vue` の `getEventChannel` が 403／404 を捕捉せず、開発モードのエラーオーバーレイに `FetchError .../events/2/channel` が出る（a-org.png 右下）。
