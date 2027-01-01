# 05. インジェクション・入力検証

> **ステータス**: 🟢 設計確定
> **実装フェーズ**: Security Hardening Phase 1
> **最終更新**: 2026-05-26
> **関連ドキュメント**: [README](README.md), [03](03_security_headers_and_csp.md), F01.2-04 セキュリティ運用

---

## 1. 概要

SQL インジェクション・XSS・SSRF など、入力起因の攻撃（OWASP A03）への横断方針を定義する。現状の実装は良好であり、本書は **既存対策の明文化 + 監査記録** を主目的とする。

---

## 2. XSS 対策（現状: 良好）

| 対策 | 実装 |
|---|---|
| Vue 標準エスケープ | テキスト補間（`{{ }}`）は自動エスケープ。原則 `v-text` / 補間を使う |
| `v-html` のサニタイズ | `dompurify v3.x` + `app/utils/sanitizeHtml.ts`。許可リスト方式（許可表の正本は `frontend/app/utils/sanitizePolicy.ts`） |
| 多層防御 | CSP（[03](03_security_headers_and_csp.md)）が万一のサニタイズ漏れを緩和 |

### 消毒の方式

- **許可リスト方式**。許可表にある要素・属性・`style` の性質と値・URL スキームだけを残し、他は落とす。許可表の正本は `frontend/app/utils/sanitizePolicy.ts`。本書には写さない。
- **`class` / `id` / `data-*` は落とす**。このアプリは Tailwind を使うので、`class` を書けるだけで（`fixed inset-0 z-50` など）画面全体を覆う偽の UI を作れる。`id` はアプリの要素（`__NUXT_DATA__` など）と衝突する。例外はコードの `language-*` クラスだけ。
- 見出しの `id` は書き手の指定をすべて落とし、目次用の `id` は**消毒の後**にアプリが固定の接頭辞付きで付ける。
- **サーバー（SSR）では `sanitizeHtml()` は空文字を返す**。正規表現による代替処理は持たない。SSR で本文を出す画面（公開記事）は、`htmlToPlainText()` の結果を `{{ }}` で出し、mount 後に消毒済みの `v-html` へ切り替える。`htmlToPlainText()` の結果は `v-html` に渡さない。
- URL のスキームは、`a[href]` が http / https / mailto / tel と相対、画像・動画・音声が http / https と相対。
- 本文の入れ物には class `user-html`（`main.css`）を付ける。preflight の `sup` / `sub` は `position: relative` でずれ、段を重ねると本文の外の題名やボタンを覆えるので、ずれを打ち消し、はみ出しを入れ物の中に閉じ込める（幅の広い表は中で横スクロール）。
- 消毒の試験は happy-dom ではなく**実 Chromium**（`frontend/tests/e2e/sanitize/`）で行う。happy-dom では DOMPurify の安全性を確かめられない。

### `v-html` の経路

- Markdown を `renderMarkdown()`（`marked` の後に `sanitizeHtml()`）で描く: ブログ閲覧・下書きプレビュー、活動記録、お知らせ詳細（ブログ）、ダッシュボードのプレビュー（markdown 形式）。編集プレビュー（`useMarkdownEditor`）も同じ順で消毒する。
- Markdown に変換せず本文を `sanitizeHtml()` へ直接渡す: ナレッジベース、掲示板、お知らせ詳細（掲示板）、公開記事、検索結果の抜粋、ダッシュボードのプレビュー（html 形式）。
- 印影などの SVG: `sanitizeHtml(svg, { allowSvg: true })`。`svg` / `circle` / `text` と決まった属性だけを残す。
- 本文を含まないもの（検索語の強調、QR コードの SVG）は、エスケープした文字列かアプリが生成した値だけを渡す。

### ルール
- 利用者が書いた内容を `v-html` に渡すときは **必ず `sanitizeHtml()` を通す**。素の HTML を渡さない。
- 本文の `v-html` を足すときは、入れ物に `user-html` を付ける。
- 許可を増やすときは `sanitizePolicy.ts` を直し、実 Chromium の試験に負例を足す。

---

## 3. SQL インジェクション対策

| 観点 | 方針 |
|---|---|
| ORM | Spring Data JPA を基本とし、メソッド名クエリ・`@Query`（JPQL）はパラメータバインディング |
| ネイティブクエリ | `@Query(nativeQuery = true)` は **必ず名前付き/位置パラメータ（`:param` / `?1`）** を使い、文字列連結で値を埋め込まない |
| 動的ソート/ページング | `Pageable` / `Sort` を使い、カラム名のホワイトリスト検証を行う（ユーザー入力をそのまま ORDER BY に渡さない） |

### 3.1 動的クエリ・`nativeQuery` 監査記録（✅ 監査済み 2026-05-26）

**真のリスク面はアノテーション `@Query` ではなく、`StringBuilder` 等で動的に組み立てるクエリ**である。`@Query(nativeQuery = true)`（92 箇所 / 34 ファイル）はアノテーション値＝コンパイル時定数のため実行時に値を連結できず、本質的に安全。よって `EntityManager.createNativeQuery` / `createQuery` で文字列を組み立てる箇所を監査した。

| 箇所 | 結果 |
|---|---|
| `analytics/SegmentCalculationService`（`createNativeQuery(sql)`） | ✅ `sql` はハードコードされたテキストブロック定数。値は `setParameter("fromDate"/"toDate")` でバインド |
| `schedule/ScheduleAnnualViewService` / `ScheduleAnnualCopyService`（`createQuery(jpql.toString())`） | ✅ 動的に追加するのは **句の構造のみ**（`AND s.teamId = :scopeId` 等）。値は全て `setParameter`。`eventType` は `EventType.valueOf()` で検証 |
| `social/FriendFeedQueryRepository` / `social/announcement/AnnouncementFeedQueryRepository` | ✅ 同上（構造の動的組み立て + 値は `setParameter`） |
| `advertising/campaign/.../OrgTypeSegmentEvaluator` / `DeviceSegmentEvaluator` / `LocaleSegmentEvaluator` | ✅ セグメント定義に応じた構造組み立て。ユーザー入力の文字列連結なし |
| `jobmatching/JobContractService`（`GET_LOCK`/`RELEASE_LOCK`） | ✅ 位置パラメータ `?1`/`?2` |

**結論**: 全箇所で「動的に組み立てるのはクエリの**構造**のみ、**値**は必ず `setParameter` でバインド」のパターンが守られており、ユーザー入力を文字列連結する SQL/JPQL インジェクション経路は存在しない。

**今後のルール**: 動的クエリを追加する際も本パターンを厳守する。`ORDER BY` にユーザー入力カラム名を渡す場合のみ別途ホワイトリスト検証が必要（§5）。

---

## 4. SSRF 対策

- ユーザー入力の URL（プロフィールリンク・SNS リンク等）は **表示用のみ**。サーバーから fetch しない方針（F01.2-04 と整合）
- URL バリデーション: `http(s)://` スキームのみ許可。`javascript:` / `data:` / `file:` 等を拒否
- やむを得ずサーバーが外部 URL を取得する場合（OGP 取得等）は、内部 IP レンジ（プライベートアドレス・メタデータエンドポイント）への到達を遮断する
- 送信 Webhook（F09.9）は利用者が登録した URL へサーバーが送信する。登録時だけでなく**送信のたびに**次を守る（`webhook/util/SsrfGuard`・`webhook/service/WebhookHttpSender`）
  - 名前解決で得たすべての IP を検査し、1つでも内部・特殊用途なら送らない。IPv6 は割り当て範囲（`2000::/3`）だけを許し、IPv4 を埋め込んだものは中の IPv4 で判定する
  - 検査した IP にだけ接続する（検査と接続の間で DNS の答えが変わっても影響させない）。証明書はホスト名で検証する
  - IP 直書きの URL は HTTP クライアントが名前解決の口を呼ばないので、接続の前に別途検査する
  - URL は登録時と送信時で同じ読み方（`SsrfGuard.parseHttps`）をし、送信できない URL は登録させない
  - リダイレクトとプロキシを使わず、接続を使い回さない。応答の本文は読まずに捨て、全体の時間に上限を設ける
  - URL・署名鍵・応答の本文を、ログと配信記録に残さない

---

## 5. 入力検証の横断ルール

- API 入力は DTO + `jakarta.validation`（`@NotNull` / `@Size` / `@Pattern` 等）で境界検証
- 最大長・文字種を明示し、制御文字を拒否
- スコープ種別を文字列で受け取る入口は、権限の確認より前に許可値と照合し、対象外は 400 `COMMON_001` で拒否する → 詳細は [03 §3.3.4](03_role_authority_model.md) 参照
- **マスアサインメント防止**: リクエスト DTO は受け付けたいフィールドのみ定義し、Entity を直接バインドしない（`id` / `organization_id` / ロール等の特権フィールドを外部入力で上書きさせない）→ 詳細は §6 参照
- 動的 `ORDER BY` にユーザー入力のカラム名を渡す場合は、許可カラムのホワイトリストで検証してから使う（識別子のため `setParameter` で防げない）
- ファイルアップロードは MIME/拡張子検証 + R2 署名付き URL 経由（直リンク禁止。`AbstractTenantAwareRepository` と合わせ所有権検証）→ 詳細は [07_file_and_storage_security.md](07_file_and_storage_security.md) 参照
- **エラー応答で内部情報を漏らさない**: 本番ではスタックトレース・生 SQL・内部パスを API 応答に含めない（A05 / 情報漏洩）

---

## 6. マスアサインメント攻撃対策

### 6.1 マスアサインメントとは

リクエスト Body の JSON フィールドを直接 Entity にバインドした場合、クライアントが意図しないフィールド（`role`、`organization_id`、`is_admin`、`deleted_at` 等）を書き換えられる攻撃。

```json
// 攻撃例: 本来 displayName だけを更新するリクエストに role フィールドを注入
{
  "displayName": "攻撃者",
  "role": "SYSTEM_ADMIN",
  "organizationId": 1
}
```

### 6.2 Mannschaft での実装方針

1. **専用 DTO クラス（`*Request.java`）を必ず使用する**
   - リクエスト受け取りには専用の DTO クラス（例: `UpdateProfileRequest`）を使用する
   - DTO が受け取るフィールドを明示的に定義し、それ以外は無視する

2. **Entity クラスを `@RequestBody` に直接使用することを禁止する**
   ```java
   // NG: Entity を直接バインド
   @PatchMapping("/users/me")
   public void updateProfile(@RequestBody UserEntity user) { ... }

   // OK: 専用 DTO を使用
   @PatchMapping("/users/me")
   public void updateProfile(@RequestBody UpdateProfileRequest request) { ... }
   ```

3. **特権フィールドの明示的除外**
   - `id` / `organization_id` / `team_id` / `role` / `deleted_at` / `created_at` 等はリクエスト DTO に定義しない
   - これらの値はサーバー側で設定する（ユーザー入力を信用しない）

---

## 7. ログインジェクション対策

### 7.1 ログインジェクションとは

ユーザー入力（User-Agent、メールアドレス、テキスト等）がログに含まれる場合、`\r\n`（CRLF）を挿入することでログエントリを分割・改ざんできる攻撃。ログファイルの解析ツールを混乱させ、攻撃痕跡を隠蔽する目的で使用される。

```
攻撃例（User-Agent ヘッダー）:
Mozilla/5.0 \r\n[2026-06-02] INFO 攻撃者が挿入した偽ログエントリ
```

### 7.2 対策

1. **CRLF のエスケープ**: ログに含めるユーザー入力は `\r`（CR）と `\n`（LF）を除去またはエスケープする

   ```java
   // 既存の SystemLogPiiMasker.java に CRLF エスケープを追加することを推奨
   private String sanitizeForLog(String input) {
       if (input == null) return null;
       return input.replaceAll("[\r\n]", "_");  // CRLF を _ に置換
   }
   ```

2. **構造化ログの使用**: JSON 形式のログ（Logback の `JsonLayout` 等）を使用すると、ユーザー入力がフィールド値として自動エスケープされる

3. **ログに含めるユーザー入力の最小化**: 不要なユーザー入力をログに含めない

### 7.3 対象となるユーザー入力

- `User-Agent` ヘッダー
- メールアドレス
- ユーザー名・表示名
- コメント・投稿本文（特に管理者向けログ）
- ファイル名

---

## 8. 今後の拡張（スコープ外・意思決定済み）

- 動的 `ORDER BY` を受け付ける個別エンドポイントのホワイトリスト網羅確認は、各機能の改修時に §5 ルールへの準拠を確認する運用とする（横断 Phase では新規違反を作らないことを担保）

---

## 9. 変更履歴

| 日付 | 変更 |
|---|---|
| 2026-06-02 | §6「マスアサインメント攻撃対策」§7「ログインジェクション対策」を追加（セキュリティ精査ギャップ反映）。§5 に §6/07 への相互参照を追加 |
| 2026-05-26 | 新規作成。XSS/SQL/SSRF/入力検証の横断方針と nativeQuery 監査計画を定義 |
