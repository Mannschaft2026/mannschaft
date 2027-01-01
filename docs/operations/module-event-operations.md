# モジュールイベントの隔離・再開運用（L1-M）

本書は、確実配信イベントの未完了監視と、SYSTEM_ADMIN が隔離した配信を1件ずつ再開する手順を示す。L1-M は実装・受け入れ検証中であり、ここに記す機能案内は全体合格や本番稼働済みの宣言ではない。完了状態は[戦役台帳](../task-list.md)を正本とする。

## 対応前に確認すること

未完了は業務間の反映がまだ完了していない状態、隔離（`QUARANTINED`）は自動再投入を停止した状態を表す。隔離の原因を修正し、対象業務の再実行の安全性を確認してから再開する。単に警報を消す目的で再開しない。

管理操作は SYSTEM_ADMIN 限定である。チーム・組織の ADMIN / DEPUTY_ADMIN だけでは利用できない。通常の[ログイン仕様](../features/F01.1_auth.md)と[認証Cookie・セッション・CSRF方針](../security/02_cookie_and_session.md)に従って認証する。Cookie や認証情報をコマンド引数、理由、調査記録に転記しない。本機能専用のトークン発行や保存手順は追加していない。

システム管理ダッシュボードの管理メニュー「隔離イベント管理」から `/system-admin/module-events` を開く。隔離一覧を20件ずつ確認し、対象の「理由を記録して再開」から1件ずつ再開する。SYSTEM_ADMIN 専用で、URL直打ちにも既存の認証・運営権限ガードが適用される。[既存バッチ管理](../features/F10.X_batch_catalog.md)の実行操作はバッチ単位であり、この個別再開とは異なる。画面は次の既存APIを利用する。

画面では取得中、正常0件、取得失敗を区別し、取得失敗から一覧を再読み込みできる。理由は前後空白を除いた1〜500文字で、取消時は送信しない。送信中は二重送信を防ぎ、POSTの自動再送は行わない。失敗時は理由を保持し、再送前に「一覧を再確認」を行う。現在のページに対象が無ければ再送できないため、業務状態を確認してダイアログを閉じる。

204は「再開受付」として表示し、業務処理の復旧完了とは区別する。受付後の一覧取得だけが失敗しても受付表示を維持し、一覧GETだけを再試行する。同じ対象と理由の再送フォームには戻さない。隔離一覧から消えただけで復旧完了と判断しない。

## 永続enumの二段階配布

[永続化enumの展開規約](../development/persisted_enum_deployment.md)に従い、基盤の読取り互換性を先に配り、C / F業務の採用による書込み開始を別リリースに分ける。今回の台帳追加は次の5値であり、配布済みの証明や新設表を理由とする手順の免除ではない。

| 型 | 定数 | 保存先 |
|---|---|---|
| `com.mannschaft.app.moduleevent.ModuleEventAttemptStatus` | `IN_PROGRESS` / `PENDING` / `QUARANTINED` | `event_publication_attempts.status`（VARCHAR(32)） |
| `com.mannschaft.app.moduleevent.api.dto.ModuleEventNoticeScope` | `ORGANIZATION` / `TEAM` | `event_publication_attempts.scope_type`（VARCHAR(16)、未接続時null） |

scopeは通知予約の `module_event_notice_outbox.scope_type`（VARCHAR(16)）にも `name()` の文字列で保存する。ここはJPA enum番人の対象外だが、既知の `descriptor_version=1` を確認したreaderが同じenumへ変換するため、同じ配布条件で扱う。5値は列長内に収まり、補助表のbinding CHECKはscopeの2値を許可する。migrationは新表作成のみで、初期行の投入やbackfillを行わない。

1. **第1段階の前提確認**: 初回環境で `event_publication`、`event_publication_attempts`、`module_event_notice_outbox` が新設・空であり、既存データの移入がないことを確認する。基盤の調査対象 `6eb30d15` には、本番ソース全体（shared / modulesを含む）に実業務の `ReliableEvent` 実装および `@ModuleEventListener` の採用がない。配布対象でもこの条件を再確認し、同じリリースへ業務の発行・購読・resolver接続を混ぜない。前提を確認できない、または既存行・採用がある場合はreader先配布と断定せず、展開を停止して書込み停止手順を個別に設計する。既存行の削除で空にする運用は行わない。
2. **基盤をreaderとして先配布**: migrationと5値を知るMのreaderをAPI・worker・batchを含む全タスクへ配る。Registryは `ReliableEvent` 以外、または登録済み対象listenerが0件なら補助行を作らない。管理再開は既存の隔離行が必要で、新行を生成しない。再投入は既存publication / helper、遅延通知予約は既存helper、relay / pumpは既存outboxを起点とするため、前項の空・未採用条件では初回の5値を書き始めない。既存行があればこれらもwriterとなり得るので、単に基盤だけのリリースであることを停止条件の代わりにしない。
3. **旧タスク退場を記録**: 対象環境、基盤リリースのversion / image digest、同じDBを読む全タスク、旧versionの実行数0、遅延起動・再起動で旧タスクが戻らないこと、確認時刻と証拠をリリース記録へ残す。この記録が揃うまで業務writerを接続しない。
4. **別リリースで書込み開始**: C / F採用ロットは前項の完了記録を参照し、業務イベント発行とlistenerを接続する。初回保存・claimは `IN_PROGRESS`、初回失敗・実行失敗・投入拒否・管理再開は `PENDING`、再試行上限・不正な再投入対象は `QUARANTINED` を補助表へ書く。scopeは業務bindingから補助表へ保存し、遅延・隔離・成功時の復旧予約からoutboxへ引き継ぐ。これらの通常処理・管理操作・定期処理をすべて書込み経路として検証し、新しい行の再読込みを確認する。
5. **rollbackの下限**: 書込み開始後は5値を知る第1段階の基盤versionを下限とする。旧mainに今回の新表・enumの読取り経路がなかったことは、未処理イベントや通知予約を扱えない旧版へ戻す許可にはならない。書込みを止めても既存行は残る。行削除や一律置換で下限を下げず、さらに古い版が必要なら別途設計・承認・検証する。

本書は配布計画であり、対象環境での展開・旧タスク0・書込み開始の確認は未実施である。本番環境の構築状況も本書から断定しない。台帳一致やCI成功をこれらの実施証跡へ代用しない。

## SYSTEM_ADMIN 向けAPI

追加したHTTP入口は以下の2本だけである。パスの `publicationId` は一覧に返る UUID を使う。

| 操作 | リクエスト | 正常応答 |
|---|---|---|
| 隔離一覧 | `GET /api/v1/system-admin/module-events` | 200、`data` とページ情報 `meta` |
| 1件再開 | `POST /api/v1/system-admin/module-events/{publicationId}/resume` | 204、応答本文なし |

一覧の `status` は省略または厳密に `QUARANTINED` のみを受け付ける。省略しても隔離一覧となる。`page` は0以上（既定0）、`size` は1〜100（既定20）。隔離時刻の降順、同時刻では publication ID の昇順で返す。0件は正常な空の `data` であり、取得失敗と区別する。

各行には `publicationId`、`eventType`、`listenerId`、`publicationDate`、`lastAttemptAt`、`quarantinedAt`、`retryCount`、`failureCode` が含まれる。イベントpayloadと例外本文は含めない。時刻は既存アプリの日時形式で返す。

再開のJSON本文は `reason` だけを指定する。前後空白を `trim` した後の理由が1〜500文字であることが必要で、null・空・空白だけは拒否する。理由には原因と修正確認の要点を記し、秘密情報や個人情報、payload、例外全文を貼らない。操作者は認証情報から取得するため、リクエストで指定しない。

| HTTP状態 | 意味・対応 |
|---|---|
| 400 | 一覧条件、UUID、JSON、再開理由などが不正。入力を確認する |
| 401 | 未認証または認証が無効。既存のログイン経路で認証を確認する |
| 403 | SYSTEM_ADMIN 権限がない。権限を迂回しない |
| 404 | 指定した publication が存在しない。一覧から対象を再確認する |
| 409 | 既に再開済み、隔離状態でない、完了済み、または同時操作との競合。一覧と業務状態を再確認する |
| 5xx | サーバー側の処理失敗。成功と扱わず原因を調べる |

## 原因修正後に1件だけ再開する

1. 監視と管理画面の隔離一覧で事象を確認する。画面は `GET /api/v1/system-admin/module-events?status=QUARANTINED&page=0&size=20` を利用する。対象の event type、listener、時刻、失敗コードを照合し、再開する `publicationId` を1件選ぶ。
2. 対象業務の担当と根本原因、修正反映、同じ処理を再実行しても整合性を保てることを確認する。業務ごとの完了条件・実影響・現在の権限を確認できない場合は再開判断を保留する。
3. 対象行の再開ボタンを押し、ダイアログのIDを照合したうえで修正確認を含む理由を送る（`POST .../{publicationId}/resume`）。理由に第三者の個人情報、秘密、イベントpayload、例外本文を入力しない。自動匿名検出は保証されていない。全件再開や手動SQLによる状態更新は行わない。
4. 204を受けたら再開受付として記録する。再開は隔離から `PENDING` へ戻して再試行回数を0にする操作であり、その場で業務処理の成功を保証しない。409や通信途絶時は同じ操作を連打せず、まず一覧と業務状態を再確認する。
5. 通常の再投入を待ち、隔離一覧、未完了指標、既存の通知ベル／通知一覧、対象業務の実際の反映を確認する。隔離一覧から消えたこと、受付、enqueue、listener単体成功、部分完了だけでは復旧と判定しない。再隔離や遅延継続なら原因調査へ戻る。

再開の状態変更と専用監査の追記は同じ moduleevent トランザクションで確定する。同時操作は世代を比較して1件だけ更新し、勝者だけが監査を残す。監査保存・flushに失敗した場合も状態変更と一緒に rollback する。監査は `publicationId`、認証した `actorUserId`、正規化した `reason`、作成時刻を保持する。

## 監視・再投入の読み方

| 固定メトリクス名 | 意味 |
|---|---|
| `module_event.incomplete.count` | 隔離を含む全未完了件数 |
| `module_event.incomplete.oldest.age.seconds` | 最古の未完了の経過秒数。未完了なしは0 |
| `module_event.replay.accepted` | 再投入の受理commit後に増えるカウンター。物理キューへの仮受付は数えない |
| `module_event.quarantined.count` | 隔離件数 |
| `module_event.pattern_f.completion.failure` | Pattern F の業務側から明示報告された完了失敗の件数。一般listener失敗から推定しない |

指標名は固定で、IDやpayloadをラベルへ追加しない。監視処理は最古の未完了が厳密に30分を超えた場合に `OLDEST_PENDING_30_MIN`、隔離遷移のcommit後に `QUARANTINED` の運用signalを発行する。既存 errorreport 経路へ HIGH として接続し、固定メッセージ `MODULE_EVENT_OLDEST_PENDING_30_MIN` / `MODULE_EVENT_QUARANTINED` を使用する。業務payloadや元の例外本文をこのsignalへ載せない。

通常再投入は `module-event-replay` が60秒周期で起動し（ShedLock は `lockAtLeastFor=PT50S / lockAtMostFor=PT3M`。最短保持を周期と同じ60秒にすると次 tick が lock 期限ちょうどに来て取得に失敗し、実質2分周期になるため周期より短くしている）、発行から5分以上経過した未完了を1回最大100件扱う。実行leaseは5分で、未期限の処理を重ねて実行せず、期限切れは再取得の対象となる。再試行受理回数が10回に達した未完了は隔離し、11回目の業務実行へ進めない。

**これらの周期・cutoff・件数・lease・実行容量は、[M18 remote CI 実測（HEAD 30744）](../evidence/CMP-261028-2251/m18-remote-ci-30744.md)を根拠とする確定値である**（未完了1000件を保持し通常10件/秒×300秒の3000件を流して拒否0・p99=131.767637ms、executor core/max4・待ち行列容量200で queue 最大93）。試行回数の上限（10回）や警告の閾値は M18 が測っておらず初期値のままである。この実測は C / F 業務購読者の処理性能を示さず、処理時間や運用上の復旧所要時間を保証する値でもない。本書から新しい運用パラメータは追加しない。

## 影響を受けた利用者への通知と復旧条件

接続済みの業務では、継続遅延（`DELAYED`）、隔離（`QUARANTINED`）、実復旧（`RECOVERED`）を既存の通知ベル・通知一覧へ配送する。遅延は発行から厳密に30分を超えた未完了が対象となる。通知先は当該業務の現在の管理者と実際に影響を受ける利用者で、過去の所属・権限を固定した宛先ではない。既存の[通知インボックス仕様](../features/F04.11_notification_inbox/README.md)も参照する。

各C / F採用ロットは `ModuleEventImpactResolver` を実業務へ接続し、次を担う必要がある。基盤や検証用resolverの存在だけで、全業務を接続済みとは扱わない。

- 安定した operation / episode とscopeを識別し、対象業務の永続workflowがcloseされ、全反映が完了した場合だけ `CLOSED_COMPLETE` を返す。閉じたepisodeへ後発イベントを混ぜない。
- 現在のactive状態、所属、管理者ロール、scope、実影響を評価し、現在のテナント外の利用者を含めない。有界ページで対象を返し、sink直前と配信直前にも現在の許可を再確認する。
- 未接続・不明・null・一時障害を、復旧や許可、正常な空ページへ置き換えない。

M側も同じbindingに属する未完了publicationが0件であることを確認する。listener成功で残るのは復旧判定を待つ予約であり、業務の `CLOSED_COMPLETE` とM側の未完了0件を満たすまで実復旧として配送しない。現在の権限や実影響が確認できない場合も配送を許可しない。

## 保存と未完了の境界

通知予約とdescriptorは自動物理削除しない。`ModuleEventNoticeOutboxSource.sweep` が正常に0件を返すのはこの実装上の方針であり、削除処理が完了したことを意味しない。

専用の `module_event_resume_audits` は、DB上で `created_at` からUTCの暦年2年を経過した行を完全削除する方針である（cutoffと等しい行は残す）。強匿名化時は `actor_user_id` を保持し、`reason` のみを不可逆な固定値 `[REDACTED]` に置換する。本人データ取得窓口は本人がactorの行だけを全件対象とし、`id`・`publicationId`・`reason`・`createdAt` の4項目を返す方針である。第三者情報等の入力を防ぐ運用上の注意は上記のとおりであり、自動検出は保証しない。

理由の再生防止にはM所有の `module_event_resume_actor_states`（UUIDv7のid、一意なactor_user_id、不可逆なpurged）を採用する。resumeは同actorのupsert→write lock→purged確認→CASと監査保存を同じM TXで行い、強匿名化は独立したprimaryのREQUIRES_NEWで同じlock→purged=trueと全理由置換をcommitする設計である。upsertの重複側でtrueをfalseへ戻さず、locking current readで外側EntityManagerの古い値を再利用しない。監査0件でもstateを作り、監査の期限削除後もTTLを設けず保持する。失敗時はresumeのCAS・監査・初回state、またはpurgeのstate・理由置換をそれぞれ全てrollbackする。

この保持・匿名化・取得は方針決定済みだが検証は未完了である。M内部の本人監査取得・期限削除に加え、再開fence・強匿名化と本人state取得の `collectActorStates` の業務本文を接続した。CIの `ModuleEventAdminApiIT` と `ModuleEventResumeAuditPrivacyIT` で新fenceとstate取得の業務REDを確認済みだが、接続後の実DB greenは未測定である。既存 `audit_logs` カテゴリ選択時に `module_event_resume_audits.json` と本人stateのid/purgedだけを0/1件収める `module_event_resume_actor_states.json` を追加出力する設計で、新カテゴリ・UI選択肢は設けない。PRIVACY / C からのexport・purge・再試行への正式引渡し・実ZIP検証は未完了である。中央の `audit_logs` の本人export 7項目・ファイル名およびarchive方針は変更しない。一般の[監査ログ仕様](../features/F10.3_audit_logs.md)を、専用監査の中央一覧接続や保存・削除実装の完了とみなさない。

試験の設計訂正: 旧「退会が先に確定…」のusers行lock／弱退会試験は「監査0件の強匿名化が先に確定…」へ、旧「凍結済み管理者…」の直接principal/FROZEN試験は「監査が保持期限で全削除されても…」へ置換する。前者の2期待値は撤回したauth同TX案からの局所追加であり、元21ACからの削除ではない。既存の匿名401・roles403・直接API認可・actor偽装拒否・一般認証層の回帰は維持する。resume先勝・state不在の同時作成・外側L1古値と未flush変更の保全もM fence試験として追加する。

局所の実DB・通知・復旧・運用alertの検証は進んでいるが、全CI、OpenAPI生成前後の照合、通常の/実機（検体入りBE 8081 = `./gradlew bootRunModuleEventE2e` ＋ 実FE 3001、手順は `backend/src/test/java/com/mannschaft/app/moduleevent/e2e/README.md`）と探索、最新mainへの着地の全体完了は未証明である。L1-Mや親戦役の終了、全C / F業務の接続完了として読まない。

## 日次保持jobの実装と試練契約

保持削除は `ModuleEventResumeAuditRetentionBatch.deleteExpiredAudits()` を毎日03:00 UTCに起動する設計とする。管理起動名は `module-event-resume-audit-retention-daily` で、定期起動と同じBean proxy・ShedLock名 `moduleEventResumeAuditRetentionBatch` を通す。瞬時TTLではなく日次整理であり、対象が期限を超えた瞬間の削除は保証しない。機能停止中も保持責務を継続するため `@BackgroundFeaturePolicy(mode=ALWAYS)` とし、対象監査が0件でも正常終了する。

入口は無引数・`Integer`件数を返し、`LockAssert` と `Transactional.NEVER` の境界から既存M privacy APIの `deleteExpired(Instant.now())`（独立primary REQUIRES_NEW・readOnly=false）へ一度だけ委譲する。成功件数をINFOへ記録し、件数とSUCCESS/FAILEDは既存 `BatchExecutionAspect` の履歴へ載せる。DB・ログの失敗を0件成功へ置き換えず例外を伝播する。削除は既存のUTC暦年2年より厳密に古い行への単一JPQL DELETEを維持し、同TXのtimeoutを300秒とする。V260.20261116040405のactor/created_atとcreated_at先頭索引も維持する。

`lockAtLeastFor=PT1M / lockAtMostFor=PT30M` を採用する。30分は300秒のquery予算、本番Hikari設定の接続取得3秒、取消・rollback/commit・解放に1497秒の保守的余裕を置いた推定である。余裕は実測最大値ではなく、query取消通信やDB障害を含めたhard deadlineを保証しない。最大backlog容量・正常DELETE所要・短TXでの取消経路は未測定である。timeoutが継続する場合は期限超過行数、索引利用、DB負荷と行ロック競合を確認し、容量と競合およびlease見積もりを再評価する。

Backend run `42099111430`（head `40ad58fa4b`）のshard 2で、先行ITの4ケースすべてがjob stubの `UnsupportedOperationException` に結び付く業務REDを確認後、本文を接続した。接続後のgreen、短TX取消試験、手動起動の実機、C接続完了は未確認である。純JUnitの注釈契約は骨格でもgreenになり得るcharacterizationであり、これらを代替しない。

| 最小AC | 対応試験 | 状態 |
| --- | --- | --- |
| UTC日次・管理名・Integer・ALWAYS・明示lock・NEVER | RetentionBatchTest「日次UTCの同一入口が管理起動と背景処理と明示lockの契約を持つ」 | 未実行。surface characterization |
| 空の0件成功、管理registryから期限超過だけ削除、件数とactor state不変 | RetentionBatchIT「空の監査も実M入口を一度通り0件成功とfence保持を記録する」「管理registryの同一入口から期限超過だけ削除し件数とstate不変を記録する」 | CIでstub UOEのRED確認、接続後green未測定 |
| 独立2Providerの同時実行で削除と履歴は1回 | RetentionBatchIT「独立二Providerの同時起動は同じDBlockで一方だけ削除と履歴を実行する」 | CIでstub UOEと入口未到達のRED確認、接続後green未測定 |
| DELETE障害の例外伝播、FAILED履歴、監査rollback、state保持 | RetentionBatchIT「実DELETEの障害を返しFAILED履歴と監査rollbackとfence保持を残す」 | CIで期待SQLExceptionに対するstub UOEのRED確認、接続後green未測定 |
| 同じService DELETEの短TX期限取消、rollback、接続・行ロック解放、監査とstate保持 | RetentionBatchIT「行ロック中の実DELETEは短いTX期限で取り消されrollbackと接続解放を完了する」 | 未実行。2秒のテストTXを用いる取消経路試験で、本番300秒そのものの実測ではない |

UTC暦年2年の等号・閏日・microsecond境界と削除の冪等性は既存 `ModuleEventResumeAuditPrivacyIT` を正本とし、このjob試験で重複実装しない。actor stateにTTLを追加せず、中央監査の7項目・本人監査の4項目・既存exportカテゴリも維持する。

## 実装の参照先

- [管理HTTP入口](../../backend/src/main/java/com/mannschaft/app/moduleevent/controller/SystemAdminModuleEventController.java)、[一覧・再開と監査TX](../../backend/src/main/java/com/mannschaft/app/moduleevent/admin/ModuleEventAdminService.java)
- [固定指標・運用signal](../../backend/src/main/java/com/mannschaft/app/moduleevent/ModuleEventOperations.java)、[再投入バッチ](../../backend/src/main/java/com/mannschaft/app/moduleevent/ModuleEventReplayBatch.java)、[再投入と隔離](../../backend/src/main/java/com/mannschaft/app/moduleevent/ModuleEventPublicationStore.java)
- [採用業務の責務](../../backend/src/main/java/com/mannschaft/app/moduleevent/api/spi/ModuleEventImpactResolver.java)、[通知予約](../../backend/src/main/java/com/mannschaft/app/moduleevent/notice/ModuleEventNoticeLifecycleService.java)、[自動削除をしない通知source](../../backend/src/main/java/com/mannschaft/app/notification/moduleevent/ModuleEventNoticeOutboxSource.java)

### CI最小構成と時刻境界

M01 の実スキーマは既存 `FlywayFromScratchMigrationTest` の同一 MySQL・全 migration 再生で検証する。
公式 `event_publication` の六列、両 Registry 表の UUID 列の `BINARY(16)`、日時の `DATETIME(6)`、文字列の長さ・NULL可否・`utf8mb4` / `utf8mb4_0900_ai_ci` と表の照合順序を固定する characterization であり、製品不具合の red 確認や全体起動、UUID 採番方式の証明を代替しない。追加試験の実 MySQL green は同 HEAD の CI で確認する。

公式JPA publication repository は `ModuleEventConfiguration` が明示的に取り込む。
DBを除外したSecurity/MVCの最小Boot構成へは自動登録しない。本番・M実MySQL構成では
同じ公式 `jpaEventPublicationRepository` を使い、限定Registryによる保存・完了削除を維持する。

Mのattempt・再開監査・隔離一覧の日時は瞬間を表す `Instant` とし、APIではオフセット付き日時で返す。
Outboxのclaim/lease回収は型付きJPAクエリへ `Instant` を束縛し、現在時刻の注入・比較の等号条件・
順序・件数上限・`PESSIMISTIC_WRITE` と `SKIP LOCKED` を維持する。
再開CASの直接JDBC更新は `UTC_TIMESTAMP(6)` でUTC格納し、JVM既定ゾーンを使わない。
通知配送層の既存 `NotificationEntity` の日時型へ渡す箇所だけは、既存SERVER_ZONEを明示して変換する。
