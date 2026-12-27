# CMP-261011-0124 独立検分

**判定。6言語の専用実機と独立探索は合格。独立検分時点では軍議全体の正式合格を保留。後日の裁可と最終判定は下記参照。** 作者別タイムラインの空応答時の照会と、通常掲示板の作者ID契約を広げる際の事前記録を確認する必要がある。

## 実機と独立探索

- 固定 main は `b8f11bdc87c9648165c220090555732a5650c351`。GitHub の採用状態と、着手台帳、実装、表示補完の各採用コミットが固定SHAの祖先であることを確認した。実装の通常・統合Backend、補完の通常Frontend、統合Backend・OpenAPI・ER・台帳ゲート・軽量検査はいずれも成功。 [着手 #6272](https://github.com/Mannschaft2026/mannschaft/pull/6272) [実装 #6283](https://github.com/Mannschaft2026/mannschaft/pull/6283) [表示補完 #6464](https://github.com/Mannschaft2026/mannschaft/pull/6464) [実装の統合Backend](https://github.com/Mannschaft2026/mannschaft/actions/runs/51921595946) [補完の統合Backend](https://github.com/Mannschaft2026/mannschaft/actions/runs/51971802938) [統合OpenAPI](https://github.com/Mannschaft2026/mannschaft/actions/runs/51971802982)
- `acceptance-result.json` が参照する3本のJSONLのSHA-256が一致。受付中とパージ後の2状態、6言語、PCとモバイル2幅、8画面の全288組が各1件。本文保持・翻訳済み作者ラベル・旧識別情報の非表示を全件で確認し、通常・委任プレビューの計72件ではAPI作者とリンク可否も合格。初回の言語読込待ちと2回目のフロントエンドのメモリー中断後も、同じ固定ソースで確定済み観測を保ち、最後の続行ログで完走している。
- 受付と再ログインによる取消はHTTP 200で、DB状態と表示名の復元を確認。別作者の実パージは唯一の対象を処理してHTTP 200、ユーザー消去と4ドメインの非同期処理完了を確認。匿名の公開記事は200、匿名プレビューは401、別チーム・対象外の役割によるプレビューは404。管理者のプレビュー、公開コメントのID非返却と `mine=false`、別テナントのお知らせ非表示は両状態で成立。
- `residents/member.md`、`residents/mobile.md`、`residents/outsider.md` は同じ固定SHAの別ログイン3件。PCの一般メンバーは通常・委任プレビューと遷移、狭幅モバイルのメンバーは予定コメントとタイムライン、別テナントの住民は公開記事・コメントと非公開お知らせ境界を確認した。モバイルの予定は詳細を開く操作が必要だったが、閲覧と端末幅への収まりに支障はなかった。別テナントの住民は画面を探索し、認可HTTP応答は専用実機記録で照合した。

## 自動回帰・契約の照合

- AC2・AC3。実機の受付・再ログイン取消、別作者のパージと権限の記録に加え、固定ソースの `BlogPublicationWithdrawalCascadeIT` が取消時に撤回済み公開写し・申請を復活させない契約、`BlogAuthorSnapshotPurgeIT` が同名対照群、`PublicPostWithdrawnAuthorIT` が凍結・受付取消・旧ID由来ハッシュ、`PublicPostCommentAuthorIdContractIT` が作者ID非返却を覆う。
- AC4・AC5。`SharedAuthorWithdrawalLookupTest` が欠損・0・null・負数・重複・例外伝播を覆い、掲示板返信、プレビュー、予定コメント、公開コメントの契約試験でシステム投稿、組織代理、削除済みコメント等を照合した。`BulletinThreadWriteAuthorTest`、`PreviewReadTransactionBoundaryTest`、`AnnouncementWriteWithdrawnAuthorBoundaryIT` およびテンプレートの既存試験が認可先行、取引外の照会、照会失敗時の非書込みを覆う。
- AC6。通常一覧の返却候補の一括化・空候補の省略は `SharedAuthorWithdrawalLookupTest`、`PublicPostWithdrawnAuthorIT`、`AnnouncementWithdrawnAuthorQueryCountIT`、`ScheduleCommentPerformanceContractIT` などと照合。予定コメントは既存の表示名・アバターの一括照会を利用し、独立した退会照会を追加していない。お知らせのカーソルは `AnnouncementFeedWithdrawnAuthorIT`、タイムラインの詳細・返信の一括照会は `TimelineWithdrawnAuthorTest` に対応する。棚卸し時点の全経路の総照会上限をまとめた記録は確認できなかった。

## 正式合格の残件

1. **AC6 の空応答。** 作者別タイムラインは、閲覧可能な投稿候補がある場合、退会判定の照会を1回して退会者の最終応答を空にする。候補自体が空の場合は照会0回。両挙動は回帰試験に明記されている。軍議の「0件では0回」を返却件数で読むと前者は不一致となる。この個人別一覧の秘匿に必要な1回を既存裁可の例外とできる根拠は確認できない。 [固定コード](https://github.com/Mannschaft2026/mannschaft/blob/b8f11bdc87c9648165c220090555732a5650c351/backend/src/main/java/com/mannschaft/app/timeline/service/TimelineWithdrawnAuthor.java#L44) [対応する回帰試験](https://github.com/Mannschaft2026/mannschaft/blob/b8f11bdc87c9648165c220090555732a5650c351/backend/src/test/java/com/mannschaft/app/timeline/service/TimelineWithdrawnAuthorTest.java#L26)
2. **AC7 の事前説明。** `ThreadResponse.AuthorDto.id` は変更前にもスキーマ上nullableだった。変更前の説明はお知らせ本文プレビューに限られ、採用後は通常掲示板にも適用される。`ReplyResponse.authorId` のOpenAPIは `integer` から `integer|null`、生成型は `authorId?: number` から `authorId?: number|null` へ変わった。旧ID非返却と生成物の整合、通常クライアントの表示は確認できた。軍議が要求する対象全経路の事前対応表、および掲示板の互換性・移行について裁可前に個別に示した記録は、軍議案・引継ぎ・着手PR・実装PR本文で確認できなかった。先行裁可の実装記録では掲示板本体は変更範囲外だった。 [先行設計 §13.14](https://github.com/Mannschaft2026/mannschaft/blob/b8f11bdc87c9648165c220090555732a5650c351/docs/architecture/withdrawal_flow_immediate_anonymization_fix.md#1314マスター裁可--2026-12-18-cmp-261218-1621-退会者の作者-id-を-api-で返さない) [採用差分](https://github.com/Mannschaft2026/mannschaft/commit/32e88d2f5f96a7821f977fcdc78ea1ffc7d8807a)

## 裁可と最終判定

2026-12-27、マスターに以下2点の現行仕様を正式受入として承認できるかを確認し、「進めて」の回答を受けた。独立検分で確認した挙動と記録の時系列を踏まえ、この裁可で正式合格とした。固定版の実機・独立探索の確認結果を採用した。

- AC6。作者別タイムラインで閲覧可能な候補がある場合、退会判定を1回行い、退会者なら0件を返す。候補が0件なら退会判定を省略する。全経路の総照会上限を棚卸し時にまとめた事前記録は未確認。照会回数と候補除外は上記の実装・回帰試験を根拠とする。
- AC7。通常掲示板にも nullable の作者ID契約を適用する。返信APIは整数から整数または null、生成型は `authorId?: number | null` へ変更。同一リポジトリ内の利用箇所と生成型を照合した。利用側は作者IDで比較・取得・プロフィール遷移を行う前に null を判定し、IDを持たない退会作者はAPIの匿名ラベルを表示する。裁可前の個別説明は未確認で、ここに互換性と移行方法の説明および今回の裁可を記録した。公開コメントの作者ID非返却も実機で確認した。

専用実機と合成データを回収した。住民探索のツール出力に一時的に表示された専用合成ログインの資格情報は、保存した実機・探索・検分証跡から除外した。
