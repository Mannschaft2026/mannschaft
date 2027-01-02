# 実機確認 CMP-261227-0802（分散トレースの URL の秘密）

実装 PR: [#6813](https://github.com/Mannschaft2026/mannschaft/pull/6813)（main のコミット `527e35f4ac`）。

## 方法（2026-12-30、UTC）

`527e35f4ac` から BE の jar を作り、実際の MySQL・Valkey とつないで起動した。トレースの保存先の代わりに、手元に OTLP の受信役を立て、サンプリング 100% で送られてきた中身を全部保存して調べた。

URL のトークンの位置に目印の文字列を入れた通信を30通り送り、span の名前・属性・event・status のどこかに目印が残るかを数えた。

## 結果

| | 目印の残り |
|---|---|
| 修正前（main `fcd77ce830`） | 26か所（すべて `http.url`） |
| 修正後（main `527e35f4ac`） | 0か所 |

修正後に受け取った span は261件で、そのうち46件に `http.url` があった。届いていないための0件ではない。

| 通信 | 応答 | `http.url` |
|---|---|---|
| LINE Webhook | 400 | `/api/v1/line/webhook/{webhookSecret}` |
| Incoming Webhook | 401 | `/incoming/{token}` |
| 連絡先の招待 | 200 | `/api/v1/contact-invite/{token}` |
| 招待（未ログイン / ログイン後） | 401 / 404 | `/api/v1/invite/{token}` |
| ファイル共有・ブログのプレビュー | 404 | ひな形 |
| カレンダー購読・サイネージ | 401 | `/ical/{token}.ics`、`/signage/{token}` |
| 存在しないパス（ログイン後） | 404 | `/**` |
| 許されないメソッド | 405 | `/{segment}/{segment}/{segment}/{segment}` |
| `//` や NUL を含む URL（Firewall が拒否） | 401 / 400 | 全セグメントが `{segment}` |

**数字の ID**: ログインしたチーム管理者で `/api/v1/teams/1/event-categories` を開くと 200 で、`http.url` は `/api/v1/teams/{teamId}/event-categories`、`path.ids` は `teamId=1` だった。

画面の操作で送られたトレースは [exploratory.md](exploratory.md) に記す。

## 確かめていないこと

- Jaeger など、実際の保存先での表示（本番環境がまだ無い）。
- GDPR の CSV 書き出し（非同期の応答）は実測しておらず、`TraceUrlSecretLeakIT` で確かめた。
