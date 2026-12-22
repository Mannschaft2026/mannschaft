# CMP-260910-1557 DatePicker タグの最終検分対応表

棚卸し基準 `61971c3fe4fd2df962307a6b47f14b80e26328c1`、最終FE `57d4cd9fb99bb9a361155cea4eaf672431b184c9`、ツリー `657b3e83eb4d6c11c326913f6336a889420fd5e1`。最終HEADの追跡済みVueテンプレートを全走査し、59ファイル・95タグでモデル、順序、モードおよびインライン有無が基準版と一致した。表の行番号は最終HEADの `frontend/app/` からの相対位置。

保存ガード66タグ、対象外29タグ。対象外の内訳は読み取り22、製品inline2、QA inline1、未マウント2、API未送信2。前回未解決だった2件はソースと追加試験の対応で閉じた。この再検分はソースと試験内容の照合。試験の再実行、実機・独立探索、CIの結果は親側の証拠を正本とし、自身が実装した行の独立判定は別担当。

| ファイル（59） | DatePicker（95） | 分類 | 保存境界または非対象の根拠 |
|---|---|---|---|
| `components/SimpleScheduleForm.vue` | 131 form.startDate<br>141 form.endDate | 未マウント | 製品側の呼び出し・マウントなし。参照は実機 spec のコメントのみ。 |
| `components/activity/ActivityCreateDialog.vue` | 354 activityDate | 保存ガード | 公開作成・サーバー下書き作成・ローカル下書き自動保存の3入口が activityDate の無効を拒否。自動保存は予約済み処理でも確認。 |
| `components/activity/ActivityEditDialog.vue` | 218 activityDate<br>234 endDate<br>252 startTime<br>268 endTime | 保存ガード | 開始日・終了日・開始時刻・終了時刻を save 入口と VeeValidate 完了後の updateActivity 前で確認。 |
| `components/activity/ActivityFieldInputs.vue` | 61 values[field.fieldKey] as Date | 保存ガード | DATE/DATETIME をフィールド別に検証し hasInvalidDateInput を公開。詳細入力の活動作成・編集と頑張り記録の親が書込前に確認。 |
| `components/activity/ActivityStatsPanel.vue` | 92 periodStart<br>96 periodEnd | 読み取り | periodStart/periodEnd は集計の取得期間。 |
| `components/announcement/BroadcastStep3Content.vue` | 344 scheduleStartAt<br>363 scheduleStartAt<br>380 scheduleEndAt<br>429 surveyClosesAt<br>467 expiresAt | 保存ガード | 配信5欄の表示中の種別を検査。BroadcastWizard の validateDates が配信を遮断し、hasInvalidDateInput が入力を保持したまま前ステップへ戻る操作を遮断。 |
| `components/confirmable/ConfirmableNotificationSender.vue` | 216 deadlineAt | 保存ガード | deadlineInvalid が下書き canSave と送信可否に連動。下書き処理を待った後の実送信直前でも確認。 |
| `components/disclosure/DisclosureFormFieldRenderer.vue` | 145 dateValue | 保存ガード | DATEの無効を同期通知して親の updateDraft を遮断。ラベルとエラーをネイティブ入力へ関連付け。 |
| `components/disclosure/ExtendExpiryDialog.vue` | 183 newExpiresAt | 保存ガード | 期限延長前に手入力・将来・上限を検証。ラベルとエラーをネイティブ入力へ関連付け。 |
| `components/event/EventForm.vue` | 218 form.registrationStartsAt<br>235 form.registrationEndsAt | 保存ガード | 受付開始/終了を作成・更新の共通 submit 入口で確認、初期化で解除。独立検分は別担当。 |
| `components/event/dismissal/DismissalDialog.vue` | 128 actualEndAt | 保存ガード | 通知・オフラインキューを起動する send の前に解散時刻を確認。独立検分は別担当。 |
| `components/filesharing/FileShareLinkDialog.vue` | 224 expiresAt | 保存ガード | 公開リンクの新規発行・再発行が共有する onCreate で期限を確認し、createFileLink を遮断。 |
| `components/form/FormSubmissionForm.vue` | 258 getFieldValue(field.fieldKey).dateValue | 保存ガード | 動的DATEをフィールド別に追跡。validateFields が回答の新規作成・更新前に無効rawを拒否。 |
| `components/form/FormTemplateEditor.vue` | 226 deadline | 保存ガード | テンプレート締切を submit 入口と VeeValidate 完了後から検査し、作成・更新を遮断。 |
| `components/jobs/JobPostingForm.vue` | 189 form.workStartAt<br>205 form.workEndAt<br>224 form.applicationDeadlineAt | 保存ガード | 就業開始・終了・応募期限を公開し、jobs/new と jobs/[jobId]/edit の親2画面から createJob/updateJob 前に検査。 |
| `components/kb/KbPageTree.vue` | 192 filterDateFrom<br>202 filterDateTo | 読み取り | 更新日From/ToでKB一覧を絞り込む。 |
| `components/payment/PaymentBulkRecordDialog.vue` | 143 paidAt | 保存ガード | canSubmit が paidAt と手入力を確認して一括入金記録を遮断。 |
| `components/payment/PaymentRecordDialog.vue` | 149 paidAt | 保存ガード | canSubmit が paidAt と手入力を確認して単独入金記録を遮断。 |
| `components/quick-memo/QuickMemoConvertDialog.vue` | 91 dueDateObj | 保存ガード | convert の入口で期限を確認しToDo変換を遮断。 |
| `components/ranch/RanchBirthProfileContent.vue` | 108 birthDate | 保存ガード | save 入口と VeeValidate 後に生年月日を確認し profileApi.save を遮断。独立検分は別担当。 |
| `components/reflection/ReflectionThemeDialog.vue` | 359 form.examDate | 保存ガード | save が試験日の無効rawを確認。新規・更新分岐に達する前に遮断。 |
| `components/reservation/ReservationUnavailabilityManager.vue` | 444 blockedDate | 保存ガード | effectiveRequest が無効日で null。影響の照会と登録を停止し、旧照会応答を世代番号で破棄。独立検分は別担当。 |
| `components/reservation/ScheduleExceptionPanel.vue` | 306 calendarModel | 製品inline | 例外作成に暦選択を使うインライン表示。手入力欄を持たないため本件の旧モデル経路なし。 |
| `components/schedule-keep/ScheduleKeepConvertDialog.vue` | 63 null<br>79 timeValue | 混在 | 暦はインライン選択。別の時刻欄は onDateSelect で手入力を再確認して変換を遮断。 |
| `components/schedule/event-form/ScheduleEventBasicFields.vue` | 64 form.startDate<br>92 form.endDate | 保存ガード | 開始・終了を親の送信入口と事前照会後に検証。照会中にフォーム世代が変化した場合は更新を止める。 |
| `components/schedule/event-form/ScheduleEventRecurrenceInput.vue` | 114 form.recurrenceEndDate | 保存ガード | 繰返し終了日を親の送信入口と事前照会後に検証。照会中の終了方式切替はフォーム世代比較で旧DTOを拒否。 |
| `components/schedule/event-form/ScheduleEventReminderInput.vue` | 127 reminder.absoluteAt | 保存ガード | 日時指定リマインダーを親の送信入口と事前照会後に検証。照会中の種別・行の変更はフォーム世代比較で旧DTOを拒否。 |
| `components/schedule/event-form/ScheduleEventScheduledAttachmentInput.vue` | 102 form.scheduledSurvey.scheduledAt<br>239 form.scheduledAttendance.scheduledAt<br>256 form.scheduledAttendance.attendanceDeadline | 保存ガード | 予約アンケート・予約出欠の日時を親が送信前後で検証。照会中の機能OFFはフォーム世代比較で旧DTOを拒否。 |
| `components/shift/ShiftRequestForm.vue` | 68 form.slotDate | 保存ガード | 希望提出POSTの直前に slotDate を検証。シフト表一覧取得は親のShiftScheduleList。独立検分は別担当。 |
| `components/survey/SurveyCreateDialog.vue` | 506 deadline | 保存ガード | 締切を submitWith とローカル下書き canSave で確認。直接公開・サーバー下書き・自動保存の旧期限を遮断。 |
| `components/survey/SurveyResponseForm.vue` | 297 answers[q.id] as Date | null | 保存ガード | validate でDATE設問をID別に確認し、回答提出前に無効入力を拒否。 |
| `components/timeline-digest/DigestGenerateDialog.vue` | 146 form.periodStart<br>164 form.periodEnd | 保存ガード | 生成リクエストの開始・終了を submit で確認し、生成結果の保存や処理前に遮断。 |
| `components/timeline/TimelinePollForm.vue` | 94 expiresAt | 保存ガード | 投票作成時の isValid と親 TimelinePostForm の送信入口・添付アップロード後に無効期限を確認。 |
| `components/todo/TodoCreateDialog.vue` | 272 createForm.startDate<br>288 createForm.dueDate | 保存ガード | 開始日と期限を submitCreate と useFormDraft の canSave で確認。 |
| `components/todos/TodoForm.vue` | 170 form.dueDate | 保存ガード | 期限を submit の入口で確認しチーム/組織などのToDo作成・更新を遮断。 |
| `components/webhooks/WebhookApiKeyTab.vue` | 262 akExpiresAt | 保存ガード | APIキー発行の入口と VeeValidate 完了後に expiresAtInvalid を確認。 |
| `pages/action-memo/index.vue` | 407 selectedDate | 読み取り | 選択日で履歴を取得。メモ作成・編集・削除には入力日を渡さない。 |
| `pages/admin/seasonal-wallpapers.vue` | 274 form.startDate<br>278 form.endDate | API未送信 | 画面の公開開始/終了日は save の明示的な CreateWallpaperRequest に含まれない。型にも項目なし。UIで指定した期間が未送信の既存挙動。 |
| `pages/committees/[id]/distributions.vue` | 267 form.confirmationDeadlineAt | 保存ガード | 無効期限をREQUIREDから離れる際に同期的に消去。配布入口ではモードを問わず不正入力を拒否。 |
| `pages/e2e/primevue-locale.vue` | 81 date | QA inline | テスト専用ルートのインライン暦。 |
| `pages/my/effort-records.vue` | 455 recordedOn<br>532 customFrom<br>536 customTo | 混在 | recordedOn は validate と save の入口で阻止。customFrom/To は集計の取得期間にだけ使う。 |
| `pages/organizations/[slug]/advertiser/campaigns/[campaignId].vue` | 117 dateFrom<br>119 dateTo | 読み取り | 日付From/Toは広告キャンペーン集計の取得期間。 |
| `pages/organizations/[slug]/advertiser/messaging-campaigns/[campaignId]/report.vue` | 101 fromDate<br>112 toDate | 読み取り | 日付From/Toはメッセージ広告レポートの取得期間。 |
| `pages/organizations/[slug]/payment-requests/new.vue` | 151 dueDate | 保存ガード | 入口と VeeValidate 後に請求期限を確認し createPaymentRequest を遮断。独立検分は別担当。 |
| `pages/organizations/[slug]/residence-status/monitoring-visit-form.vue` | 101 visitedAt<br>157 nextVisitRecommendedAt | 保存ガード | createVisit 前に訪問日時と次回推奨日を確認。訪問日時の空欄は必須として拒否し、次回推奨の空欄は許容。 |
| `pages/property-history/index.vue` | 282 filterFrom<br>289 filterTo | 読み取り | 日付From/Toは履歴一覧の取得期間。 |
| `pages/recruitment-listings/index.vue` | 197 startFromDate<br>206 startToDate | 読み取り | 開催開始のFrom/Toは募集一覧検索に使用。 |
| `pages/settings/login-history.vue` | 109 fromDate<br>120 toDate | 読み取り | 日付From/Toはログイン履歴取得フィルタ。 |
| `pages/shift/index.vue` | 352 createForm.requestDeadline | 保存ガード | handleCreate が deadlineInvalid を先に確認。カレンダー初回選択の23:59既定を保持。 |
| `pages/system-admin/incident-banners/index.vue` | 694 formStartsAt<br>713 formEndsAt | 保存ガード | 管理者バナーの作成・編集は共通の canSave で公開開始/終了を確認。各再開時に入力状態を初期化。 |
| `pages/system-admin/logs.vue` | 114 selectedDate | 読み取り | 選択日は管理者ログ一覧取得に使用。 |
| `pages/teams/[slug]/advertiser/campaigns/[campaignId].vue` | 125 dateFrom<br>127 dateTo | 読み取り | 日付From/Toは広告キャンペーン集計の取得期間。 |
| `pages/teams/[slug]/advertiser/messaging-campaigns/[campaignId]/report.vue` | 103 fromDate<br>114 toDate | 読み取り | 日付From/Toはメッセージ広告レポートの取得期間。 |
| `pages/teams/[slug]/budget.vue` | 227 startDate<br>242 endDate | 保存ガード | 開始・終了は作成入口と VeeValidate 後の createFiscalYear 前で確認。独立検分は別担当。 |
| `pages/teams/[slug]/matches/new.vue` | 216 form.kickoffDate | 保存ガード | 任意の開始日時を組織文脈解決の前後で確認。既存のオフセット形式を維持。独立検分は別担当。 |
| `pages/teams/[slug]/schedule-keeps.vue` | 266 newCandidateDates | 保存ガード | 複数候補日を作成前に確認。全候補の日付を検査。 |
| `pages/teams/[slug]/settings/hourly-rate.vue` | 300 formEffectiveFrom | 保存ガード | 時給登録前に有効な暦日を確認。ラベルとエラーをネイティブ入力へ関連付け。 |
| `pages/teams/[slug]/shifts.vue` | 246 createForm.periodStart<br>260 createForm.periodEnd | 保存ガード | 期間開始・終了の手入力を createSchedule の入口で確認。 |
| `pages/todos/[id].vue` | 395 inlineStartDate<br>426 inlineDueDate<br>549 editForm.startDate<br>563 editForm.dueDate | 保存ガード | インライン2欄は saveFieldEdit、ダイアログ2欄は saveEdit の入口で確認。 |

## 前回指摘の終了確認

- **委員会配布**。必須から任意・確認なしへ切り替えると同期watchが不正期限の旧Dateを消去。送信入口も確認方式を問わず不正入力を止める。OPTIONAL/NONEいずれもAPIに期限nullを渡す回帰試験が追加された。[送信ガード](../repair-fe/frontend/app/pages/committees/%5Bid%5D/distributions.vue#L77) · [回帰試験](../repair-fe/frontend/tests/unit/pages/committees/committee-distributions.spec.ts#L321)
- **活動同期の照会待ち**。前回の入力状態再検証に加え、照会前のフォーム世代と更新直前の世代を比較する。現在の設定で欄が隠れた場合も旧ペイロードは送られない。照会中の予約アンケートOFFと日時・繰返し方式の変更について、旧PUTの抑止と変更後の再送を確認する回帰試験が追加された。[世代の監視](../repair-fe/frontend/app/components/schedule/ScheduleEventForm.vue#L191) · [更新直前](../repair-fe/frontend/app/components/schedule/ScheduleEventForm.vue#L608) · [回帰試験](../repair-fe/frontend/tests/unit/components/schedule/ScheduleEventForm.spec.ts#L304)
- **エラー説明の紐付け**。前回確認した時給、重説書の日付、出力延長の修正を維持。PrimeVueの実入力へ説明を渡す。[共通PT](../repair-fe/frontend/app/composables/useDatePickerManualValidation.ts#L51)

## 境界

今回の差分から新たに再現可能な旧日付の保存経路は確認できなかった。確認方式切替の追加修正は不正入力の残った期限を対象とし、有効な期限の既存取扱いは変更していない。季節壁紙の公開開始・終了は作成と公開切替のいずれでもAPIへ送られず、期間を設定できない既存挙動は本件の対象外。[壁紙保存](../repair-fe/frontend/app/pages/admin/seasonal-wallpapers.vue#L89) · [リクエスト型](../repair-fe/frontend/app/types/system-admin.ts#L331)
