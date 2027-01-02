# ArchUnit 凍結ストアの更新履歴

Integrity 番人の七定数に添付されていた履歴を、内容を省略せず以下へ移設した。下記は移設時点の記録であり、現在の上限値は `ArchUnitFreezeStoreIntegrityTest` の定数を正とする。

```java


    /**
     * 認可番人ストア（Wave4）の期待行数。
     *
     * <p><b>根治で行数が減った場合の更新手順</b>: {@code git diff --stat
     * backend/src/test/resources/archunit_store/9ed4737d-c74f-4374-923e-4663d3c9e256} で
     * 実際に違反が解消されたことを確認した上で、この定数を実測行数
     * （{@code wc -l backend/src/test/resources/archunit_store/9ed4737d-c74f-4374-923e-4663d3c9e256}）
     * に更新し、ストアファイルの変更と同じコミットに含めること。
     *
     * <p>795 → 784（2026-07-28 / 認可根治 Wave7）: 以下 11 エンドポイントに実効的な認可
     * （{@code AccessControlService} 呼び出し）を敷設したことで違反が解消。違反隠蔽ではなく根治。</p>
     * <ul>
     *   <li>{@code ShiftAutoAssignController} 6 件（実行 / 確定 / 破棄 / 履歴一覧 / 履歴詳細 / 目視確認）
     *       — {@code ShiftAutoAssignService} に per-scope 管理者認可を新設</li>
     *   <li>{@code ShiftChangeRequestController.createChangeRequest} 1 件
     *       — スケジュール実体からチームを解決しメンバーシップを強制</li>
     *   <li>{@code TeamFolderController} / {@code OrgFolderController} の
     *       {@code listRootFolders} / {@code createFolder} 計 4 件
     *       — {@code SharedFolderService} に per-scope 認可を新設</li>
     * </ul>
     *
     * <p>795 → 777（2026-07-28・認可根治戦役 Wave7 tournament）: tournament ドメインの
     * 認可欠落 18 エンドポイントを根治し、凍結が解消された。内訳は
     * {@code TournamentEntryMemberController} 6 本・{@code TournamentEntryTemplateController} 6 本
     * （{@code AccessControlService} による参加チーム／主催組織 scope 判定を敷設）、
     * {@code TournamentPdfController} 4 本
     * （JSON 版 {@code StandingsController} にある {@code ContentVisibilityChecker} 可視性ガードを
     * PDF 版にも適用）、{@code TournamentController} の {@code listTournaments}/{@code getTournament}
     * 2 本（読取可視性の先送り方針を撤回し F00 共通可視性を適用）。
     * 違反隠蔽ではなく正当な負債返済に伴う縮小。</p>
     *
     * <p>795 → 783（2026-07-28・認可根治 Wave7）: safetycheck / school / proxy の 12 EP に
     * per-scope 認可を敷設し、番人が「認可シグナルあり」と判定するようになったため凍結ストアから
     * 解消。内訳は {@code SafetyCheckController}（listSafetyChecks / getSafetyCheck / getHistory）3、
     * {@code SafetyTemplateController}（listTemplates / getTemplate / createTemplate / updateTemplate）4、
     * {@code SafetyFollowupController.updateFollowup} 1、{@code FamilyAttendanceNoticeController}
     * （getTeamNotices / acknowledgeNotice / applyToRecord）3、
     * {@code ProxyMonthlySummaryController.getDownloadUrl} 1。
     * 違反隠蔽ではなく正当な根治に伴う縮小（同一 PR で {@code *ScopeContractIT} を新設して検証）。</p>
     *
     * <p>783 → 774（2026-07-28・認可根治戦役 Wave7 第二陣）: 認可の敷設が未回収だった 2 ドメインを
     * 根治し、計 9 エンドポイントの違反が解消したため縮小。内訳は
     * {@code service.controller.ServiceRecordFieldController} の 7 件（{@code ServiceRecordFieldService} へ
     * {@code AccessControlService} を注入し、参照=checkMembership／変更=checkAdminOrAbove を敷設）と、
     * {@code proxyvote.controller.ProxyVoteMotionController} の 2 件（{@code startVote} / {@code endVote} に
     * {@code checkOwnerOrAdmin} を敷設）。いずれも Controller → Service の 1 ホップ委譲で
     * {@link AuthzControllerGuardArchTest} の認可シグナル判定に到達する。
     * 違反隠蔽ではなく正当な根治に伴う縮小（同一コミットにストア差分・実装差分・契約テストを含む）。</p>
     *
     * <p>777 と 774 は共通の 795 から別々に分岐した並行根治の結果であり、{@code main} 統合時点で
     * 両方を合流させる必要がある。774 → 756（2026-07-29・Wave7 tournament ブランチの
     * {@code main} 追随統合）: tournament ドメイン 18 エンドポイントの根治を {@code main} 側の
     * 774（tournament 以外の Wave7 根治を反映済み）に適用し、重複なく統合した結果の行数。</p>
     *
     * <p>756 → 745（2026-07-29・Wave7 shift/filesharing ブランチの {@code main} 追随統合）: 本ブランチが
     * 個別に根治していた shift / filesharing の 11 エンドポイント（上記 795→784 の内訳と同一）を、
     * 他ドメインの根治を反映済みの {@code main} 側 756（tournament / safetycheck / school / proxy /
     * proxyvote / service 分を含む）に適用し、重複なく統合した結果の行数。</p>
     *
     * <p>745 → 735（2026-07-29・認可根治戦役 Wave7 survey ドメイン）: survey ドメインの
     * 10 エンドポイントに認可を敷設したため縮小。内訳は
     * {@code SurveyController}（createSurvey / updateSurvey / publishSurvey / closeSurvey /
     * deleteSurvey）5、{@code SurveyQuestionController}（addQuestion / deleteQuestion）2、
     * {@code SurveyResultController}（addTargets / addResultViewers）2、
     * {@code SurveyResponseController.getMyResponses} 1。前 9 件は新設の
     * {@code SurveyAccessGuard}（作成=スコープ会員 / 管理操作=作成者 or ADMIN+・スコープは
     * アンケート実体由来・不一致は 404 秘匿）を Controller から呼ぶことで番人のシグナル判定に到達する。
     * 残る 1 件（{@code getMyResponses}）は自己スコープで閉じた EP であり、
     * {@code @AuthorizedInService} マーカーで監査済であることを明示した。
     * 違反隠蔽ではなく正当な根治に伴う縮小（同一コミットにストア差分・実装差分・
     * {@code SurveyScopeContractIT} を含む）。</p>
     *
     * <p>745 → 744（2026-07-29）: F06.4 公開活動記録の匿名公開安全化により
     * {@code activity.controller.ActivityPublicController.getPublicActivityById} の凍結 1 件が解消。
     * 同 Controller は {@code SecurityConfig}（GET 5 本 permitAll）配下の意図的公開エンドポイント群であり、
     * 監査を経てクラスに {@link com.mannschaft.app.common.security.IntentionallyPublic} を付与した
     * （根拠 permitAll 行と公開してよい理由は同 Controller の Javadoc に明記）。
     * あわせて実装側でも親スコープ公開性検証・DRAFT 除外・スコープ詐称拒否・403→404 正規化・
     * 公開専用 DTO 化を行っており、<b>違反隠蔽ではなく認可設計の是正に伴う正当な縮小</b>である。
     * 契約は {@code ActivityPublicContractIT} が機械的に検証する。</p>
     *
     * <p>735 と 744 は共通の 745 から別々に分岐した並行根治の結果であり、{@code main} 統合時点で
     * 両方を合流させる必要がある。735 → 734（2026-07-29・Wave7 survey ブランチの {@code main} 追随統合）:
     * survey ドメイン 10 件の根治を、activity 公開安全化 1 件を反映済みの {@code main} 側 744 に適用し、
     * 重複なく統合した結果の行数（745 − 10 − 1 = 734）。</p>
     *
     * <p>734 → 719（2026-07-29・認可根治戦役 Wave7 notification/confirmable ドメイン）:
     * confirmable notification（F04.9）の 15 エンドポイントを是正・監査し縮小。内訳は
     * {@code OrgConfirmableNotificationSettingsController}（getSettings=checkMembership /
     * updateSettings=checkAdminOrAbove）2、{@code TeamConfirmableNotificationSettingsController}
     * （同様）2、{@code OrgConfirmableNotificationTemplateController}（list=checkMembership /
     * create=checkAdminOrAbove / update・delete=テンプレート実体由来スコープ突合＋
     * checkAdminOrAbove、不一致は {@code TEMPLATE_NOT_FOUND} で 404 秘匿）4、
     * {@code TeamConfirmableNotificationTemplateController}（同様）4 の計 12 件は
     * {@code AccessControlService} を敷設する実装是正。残る 3 件
     * （{@code ConfirmableNotificationRecipientController.listPending} /
     * {@code OrgConfirmableNotificationController.confirm} /
     * {@code TeamConfirmableNotificationController.confirm}）は、呼び出しユーザー自身の
     * 受信者行のみを検索条件に固定して扱う構造的な自己スコープ EP であることを監査で確認し、
     * {@code @AuthorizedInService} マーカーで明示した（根拠は各 Controller の Javadoc に明記）。
     * 違反隠蔽ではなく正当な根治・監査に伴う縮小（同一コミットにストア差分・実装差分・
     * {@code ConfirmableNotificationScopeContractIT} 拡張を含む）。</p>
     *
     * <p>719 → 709（2026-07-29・認可根治戦役 Wave7 service ドメイン・テンプレート）:
     * {@code ServiceRecordTemplateController} の 9 エンドポイント（{@code listTeamTemplates} /
     * {@code createTeamTemplate} / {@code getTeamTemplate} / {@code updateTeamTemplate} /
     * {@code deleteTeamTemplate} / {@code listOrgTemplates} / {@code createOrgTemplate} /
     * {@code updateOrgTemplate} / {@code deleteOrgTemplate}）に、兄弟 {@code ServiceRecordFieldService}
     * と同じ {@code AccessControlService} 方式（参照=checkMembership／変更=checkAdminOrAbove、
     * 単一テンプレート操作はテンプレート実体由来のスコープで認可し不一致は {@code TEMPLATE_NOT_FOUND}
     * で 404 秘匿）を敷設する実装是正で 9 件解消。残る 1 件（{@code ServiceRecordController.getMyRecords}）は、
     * リポジトリクエリが呼び出しユーザー自身の {@code memberUserId} に固定される構造的な自己スコープ EP
     * であることを監査で確認し、{@code @AuthorizedInService} マーカーで明示した（根拠は Controller の
     * Javadoc に明記）。違反隠蔽ではなく正当な根治・監査に伴う縮小（同一コミットにストア差分・実装差分・
     * {@code ServiceRecordTemplateScopeContractIT} 新設を含む）。</p>
     *
     * <p>709 → 696（2026-07-29・認可根治戦役 Wave7 reservation ドメイン）:
     * {@code ReservationBusinessHourController}（{@code getBusinessHours} / {@code getSettings} /
     * {@code listBlockedTimes}）・{@code TeamReservationLineController.listLines}・
     * {@code TeamReservationSlotController}（{@code getSlot} / {@code listSlots} /
     * {@code listAvailableSlots}）の 7 エンドポイントに、予約作成・グリッド・メニュー一覧と同一の
     * {@code ReservationViewAccessGuard#assertCanView}（会員 or 公開。非許可は 403 = RESERVATION_021）を
     * 敷設する実装是正で 7 件解消。残る 6 件（{@code MyReservationWaitlistController.listMine} /
     * {@code ReservationCommonController}.{@code listMyReservations}/{@code listUpcomingReservations}/
     * {@code cancelMyReservation} / {@code ReservationWaitlistController.cancel} /
     * {@code TeamEmergencyClosureController.confirmClosure}）は、リポジトリクエリ（または確認レコード検索）が
     * 呼び出しユーザー自身の ID に固定される構造的な自己スコープ EP であることを監査で確認し、
     * {@code @AuthorizedInService} マーカーで明示した（根拠は各 Controller/Service の Javadoc に明記）。
     * 違反隠蔽ではなく正当な根治・監査に伴う縮小（同一コミットにストア差分・実装差分・
     * {@code ReservationScopeContractIT} 拡張を含む）。</p>
     *
     * <p>696 → 686（2026-07-29・認可根治戦役 Wave7 timeline ドメイン）:
     * {@code TimelinePostController}（{@code updatePost} / {@code deletePost} / {@code togglePin}）に
     * 投稿者本人 or TEAM/ORGANIZATION スコープ ADMIN+ を判定する新設 {@code TimelinePostAccessGuard} を、
     * {@code TimelinePollController}（{@code getPoll} / {@code vote}）・
     * {@code TimelineReactionController}（{@code addReaction} / {@code removeReaction}）・
     * {@code TimelineBookmarkController.addBookmark} に投稿本体と同一の可視性判定へ一本化した
     * 新設 {@code TimelinePostVisibilityAccessGuard} を、{@code TimelineAttachmentController}
     * （{@code getImageUploadUrl} / {@code getVideoUploadUrl}）にアップロード先スコープの
     * メンバーシップを検証する新設 {@code TimelineAttachmentAccessGuard} を敷設する実装是正で
     * 10 件解消。残る 8 件（{@code TimelineFeedController}.{@code getMyFeed}/{@code getUserPosts}/
     * {@code searchPosts} は所属スコープでリポジトリクエリを絞り込み済み、
     * {@code TimelineBookmarkController}.{@code getBookmarks}/{@code removeBookmark} と
     * {@code TimelineMuteController}（{@code addMute}/{@code getMutes}/{@code removeMute}）は
     * 呼び出しユーザー自身の所有物のみを操作する構造的な自己スコープ EP）は、番人の呼び出しグラフ
     * 判定（{@code AccessControlService} 等の直接/浅い委譲呼び出し）では拾えないだけで実穴ではないと
     * 監査で確認し、凍結のまま残した（違反隠蔽ではなく監査済みの構造的自己スコープ）。同一コミットに
     * ストア差分・実装差分・{@code TimelineScopeContractIT} 新設を含む。</p>
     *
     * <p>686 → 680（認可根治 Wave7・schedule ドメイン年間行事）: {@code OrgAnnualScheduleController} /
     * {@code TeamAnnualScheduleController} の参照系 3 EP × 2 系統（getAnnualView / previewCopy は
     * {@code checkMembership}、getCopyLogs は {@code checkAdminOrAbove}）計 6 件を是正し解消。
     * 同一コミットにストア差分・実装差分・{@code ScheduleAnnualScopeContractIT} 新設を含む。</p>
     *
     * <p>680 → 676（2026-07-29・認可根治戦役 Wave7 village ドメイン）: {@code VillageCalendarController}
     * （{@code listByMonth} / {@code get}）・{@code VillageRepresentativeController.list}・
     * {@code VillageSerendipityController.getRanking} の 4 EP に、村メンバーシップ検証
     * （{@code VillageMembershipRepository#findActiveByVillageIdAndSubject} を用いた
     * {@code requireVillager}。同クラス内の年輪サブ機能 {@code listLogs}/{@code addLog}/
     * {@code deleteLog} と同型）を敷設する実装是正で解消。番人の呼び出しグラフ判定では
     * {@code VillageMembershipRepository} 直呼びは認可シグナルとして拾えないため、
     * 兄弟読取 EP と同じ {@code @PreAuthorize("isAuthenticated()")} マーカーを追加して
     * シグナルを可視化した。残り 70 件（村ドメイン全体 74 件中）は Service 層で
     * {@code VillageMembershipRepository} を直接参照して認可済み・または呼び出しユーザー自身の
     * ID に固定される構造的自己スコープであることを監査で確認し、凍結のまま残した
     * （違反隠蔽ではなく監査済み）。同一コミットにストア差分・実装差分・契約テスト拡張
     * （{@code VillageCalendarControllerIntegrationTest} /
     * {@code VillageRepresentativeControllerIntegrationTest} 拡張、
     * {@code VillageSerendipityControllerIntegrationTest} 新設）を含む。</p>
     *
     * <p>676 → 653（2026-07-30・認可根治戦役 Wave7 最終陣・cms/proxyvote/signage/recruitment/
     * onboarding/repairplan/budget の小口7ドメイン）: entity 由来のスコープで
     * {@code AccessControlService#checkMembership}/{@code checkAdminOrAbove}/
     * {@code checkOwnerOrAdmin}、または F00 {@code ContentVisibilityChecker#assertCanView}/
     * {@code filterAccessible} を敷設する実装是正で 23 件解消。同一ドメイン内の兄弟 EP
     * （書込系の {@code checkMembership}/{@code checkAdminOrAbove} 敷設済みメソッド）に
     * 権限粒度を揃えた。主な是正:</p>
     * <ul>
     *   <li>cms: {@code BlogPostController.listPosts}/{@code PersonalBlogController.listUserPosts}
     *       に {@code checkMembership}/F00可視性フィルタ、{@code BlogReactionController}
     *       追加/削除・{@code BlogSeriesController}/{@code BlogTagController} 一覧に
     *       兄弟同型の認可（6件）</li>
     *   <li>proxyvote: {@code ProxyDelegationController}（委任提出/取下/出欠状況）・
     *       添付ファイル追加削除・議案コメント一覧投稿に、兄弟 {@code castVote}/
     *       {@code addMotion} と同一の {@code checkMembership}/{@code checkOwnerOrAdmin}（8件）</li>
     *   <li>signage: 画面・スロット参照系は端末向けトークン認証経路と共有されるため、
     *       認証ユーザー向けの別オーバーロードに {@code checkMembership} を敷設（4件）</li>
     *   <li>repairplan: {@code RepairPlanQuoteKanbanController}（カード追加/カンバン更新）・
     *       {@code RepairPlanScenarioController.getScenario} に兄弟同型の認可（3件）</li>
     *   <li>recruitment/budget: サブカテゴリ一覧・予算カテゴリ一覧に兄弟同型の
     *       {@code checkMembership}（各1件）</li>
     * </ul>
     * <p>onboarding（{@code OnboardingMeController.getById}/{@code completeStep}）は
     * {@code OnboardingProgressService#getByIdForMember}/{@code completeStepByMember} で
     * 進捗の所有者が操作者本人であることを要求する実装是正を行い、BOLA は塞いだ。ただし
     * 判定が白名簿クラス（{@code AccessControlService} 等）への呼び出しではなく本人一致の
     * 直接比較のため、番人の呼び出しグラフ判定では認可シグナルとして拾えない。看板だけの
     * {@code @PreAuthorize("isAuthenticated()")} を貼って番人を通すのは実体を伴わない偽装のため
     * 行わず、この 2 件は凍結のまま残す（違反隠蔽ではなく監査済み・認可自体は入っている）。</p>
     * <p>残り 24 件は自己スコープの構造的安全（{@code getMy*}/{@code listMy*} 等）・
     * マスタ参照データ（カテゴリ/プリセットカタログ等）・トークン認証（サイネージ端末表示）・
     * 委譲先で認可済みだが番人の呼び出しグラフ判定では拾えないもの（プレビュートークン発行・
     * 上記 onboarding 2 件を含む）であることを監査で確認し、凍結のまま残した
     * （違反隠蔽ではなく監査済み）。同一コミットにストア差分・実装差分・契約テスト新設/拡張
     * （{@code CmsBlogPostWriteScopeContractIT} / {@code CmsSeriesTagScopeContractIT} 拡張、
     * {@code ProxyVoteAuthzContractIT} 拡張、{@code SignageScopeContractIT} /
     * {@code OnboardingMeScopeContractIT} 新設、{@code RepairPlanAuthorizationMatrixTest} 拡張、
     * {@code BudgetCategoryServiceTest} 拡張、{@code RecruitmentScopeContractIT} 更新）を含む。
     * 本 PR をもって認可根治戦役 Wave7 の是正シリーズを完結する。</p>
     *
     * <p>653 → 636（2026-07-30 / 第1波・個人領域 ロットA = todo ドメイン 28 EP の全数監査）:
     * todo ドメインの凍結 28 EP を実コードで全数監査し、17 件を解消した。内訳:</p>
     * <ul>
     *   <li><b>実装是正（参照経路の認可敷設・2件）</b>: {@code TodoStatusLabelService#validateScopeAccess} の
     *       チーム・組織スコープ<b>参照</b>経路に認可判定が無かったため
     *       {@code AccessControlService#checkMembership} を敷設し、参照を当該スコープの
     *       <b>メンバーに限定</b>した（{@code OrgTodoStatusLabelController.list} /
     *       {@code TeamTodoStatusLabelController.list}）。CRUD 側の ADMIN 限定は従前どおり。</li>
     *   <li><b>認可の一元化（5件）</b>: {@code MilestoneGateController} の個人スコープ 5 EP が
     *       {@code ProjectAccessGuard#validatePersonalProjectAccess} と同一ロジックを private メソッドで
     *       重複実装していたため、既存ガードへ委譲して重複を廃した（挙動不変のリファクタ）。</li>
     *   <li><b>兄弟 EP との認可粒度統一（4件）</b>: {@code PersonalTodoController} の
     *       削除・復元・PATCH・子一覧は Service 内で担当者照合していたが、兄弟 EP
     *       （詳細・更新・ステータス）が採用済みの {@code TodoAccessGuard} 呼び出しを入口に揃えた
     *       （認可境界は既存 Service の判定と同一・挙動不変）。</li>
     *   <li><b>CRUD の認可可視化（6件）</b>: 組織・チームラベルの作成/更新/削除は元から
     *       ADMIN 限定＋entity 由来スコープ照合が入っていたが、判定が
     *       {@code validateScopeAccess} の 3 ホップ先にあり番人の委譲探索（D=2）から見えていなかった。
     *       上記の参照経路是正により同メソッドが認可呼び出し点となり、実体を伴う形で解消した。</li>
     * </ul>
     * <p>残り 11 件は凍結のまま残す（違反隠蔽ではなく監査済み）。うち 7 件は
     * リソース ID を受け取らない自己スコープ EP（{@code getMyTodos}/{@code getGanttTodos}/
     * {@code createPersonalTodo}/{@code UserProjectController} 一覧・作成/
     * {@code listMyTeamProjects}/{@code listMyOrgProjects}）で、スコープを認証主体から解決するため
     * 構造的に他ユーザーへ到達できない。残る 4 件は {@code UserTodoStatusLabelController} の
     * 個人ラベル CRUD で、認可の実体が「操作者 == スコープ所有者」の直接比較であり、
     * 上記 onboarding 2 件と同じ理由で看板だけの {@code @PreAuthorize("isAuthenticated()")} は貼らない。
     * いずれも契約テスト（{@code TodoStatusLabelScopeContractIT} /
     * {@code TodoPersonalScopeContractIT} 新設）で「無関係な他ユーザーが他人のデータへ到達できないこと」を
     * 固定した。同一コミットにストア差分・実装差分・契約テスト新設を含む。</p>
     *
     * <p>636 → 600（2026-07-30 / 第1波・個人領域 ロットB = actionmemo 23 EP + quickmemo 13 EP の
     * 全数監査）: 上記ロットA（todo・17 件解消で 653 → 636）に続く同一波の後続ロット。
     * ロットA が削除した行は todo ドメイン、本ロットが削除した 36 行は actionmemo / quickmemo で
     * <b>互いに素</b>であり重複はない。したがって現在値は 636 − 36 = 600 となる。</p>
     * <p>両ドメインの凍結 36 EP を実コードで全数監査した結果、<b>認可の抜けは検出されず</b>、
     * 全件が「Service 層で実効的に認可済みだが番人の呼び出しグラフ判定では拾えない」
     * ケースであることを確認した。内訳は自己スコープ 21 件
     * （scopeId が {@code SecurityUtils#getCurrentUserId()} に固定されリクエストで指定不能）と、
     * ID を伴うが Service が {@code findByIdAndUserId} 等の複合条件で所有者一致を強制するもの
     * 15 件。ロットA と同じ方針で看板だけの {@code @PreAuthorize("isAuthenticated()")} は貼らず、
     * 認可の所在を各 EP の Javadoc に {@code ファイル:行} で明記したうえで監査済マーカー
     * {@link com.mannschaft.app.common.security.AuthorizedInService} を
     * <b>メソッド単位</b>で付与して解消した（クラス単位にすると将来追加される未監査の
     * メソッドまで無条件に承認してしまうため、意図的にメソッド単位とした）。</p>
     * <p>同一コミットに以下の実装是正・契約テストを含む:</p>
     * <ul>
     *   <li>{@code ActionMemoAdminService#revertTodoCompletion}: 認可判定を業務状態
     *       （{@code completesTodo}）の検証より<b>前</b>へ移動し、スコープ外の利用者には
     *       業務状態に依存せず一律 403 を返すことを保証した（メモの状態を開示しない）</li>
     *   <li>{@code GlobalExceptionHandler}: {@code QM_010}（TAG_NOT_FOUND）を 404 に登録。
     *       {@code TagController} の Javadoc は「他スコープの tagId を指した越境は 404」と
     *       宣言していたが未登録のため 400 が返っており、宣言と実挙動が乖離していた</li>
     *   <li>契約テスト: {@code ActionMemoScopeContractIT}（新設・23 EP）／
     *       {@code QuickMemoSelfScopeContractIT}（新設・9 EP）／
     *       {@code QuickMemoTagScopeContractIT} の PERSONAL スコープ節（追補・4 EP）。
     *       全 36 EP について「無関係な他ユーザー → 404 / 403」または
     *       「他ユーザーのデータが混入しないこと」を実測で固定し、正常系も併せて張った</li>
     * </ul>
     *
     * <p>600 → 573（2026-07-30 / 第1波・個人領域 ロットC = reflection / inbox / favorite / corkboard の
     * 48 EP 全数監査）: 凍結 48 EP を実コードで全数監査し、27 件を解消した。本ロットは上記ロットA
     * （todo・17 件解消）から分岐しており、起点は 636 だった。ロットB（actionmemo / quickmemo・36 件解消）が
     * 先に着地して 600 になったため、{@code main} 追随マージで両者を合成した結果が 573 である
     * （636 − 36 − 27 = 573）。ロットB が削除した 36 行は actionmemo / quickmemo、本ロットの 27 行は
     * reflection / inbox / favorite / corkboard で<b>互いに素</b>であり重複はない。内訳:</p>
     * <ul>
     *   <li><b>実装是正（1件・波及2EP）</b>: {@code TeamFavoriteResolver} /
     *       {@code OrganizationFavoriteResolver} の表示メタ解決を F00 共通可視性ラダー
     *       （{@code ContentVisibilityChecker#filterAccessible}）に一本化した。判定基準は
     *       {@code GET /api/v1/teams/{slug}} と同一で、<b>閲覧できる対象のみ</b>名称・アイコンを返し、
     *       閲覧できない対象は UNAVAILABLE とすることを保証する。あわせて
     *       {@code FavoriteService#addFavorite} の入口に
     *       {@code FavoriteAccessGuard#requireViewableTarget}（閲覧不可は {@code FAV_003} / 404 秘匿）を
     *       <b>業務検証（件数上限・重複）より前</b>に敷設した。</li>
     *   <li><b>認可の一元化（26件）</b>: 4 ドメインに散っていた同型の所有者・可視性判定を
     *       新設ガード（{@code ReflectionAccessGuard} / {@code InboxAccessGuard} /
     *       {@code FavoriteAccessGuard} / {@code CorkboardAccessGuard}）へ集約した。判定内容は
     *       従前と同一（挙動不変）で、認可の所在が番人の委譲探索（D=2）から可視になったため解消。
     *       内訳は reflection 12（テーマ詳細/更新/削除/アーカイブ/復元/作成の親参照・エントリ一覧/
     *       upsert/詳細/削除・想起記録/履歴）、inbox 8（ラベル更新/削除/付与/付与解除/提案付与・
     *       スヌーズ/アーカイブ・一括操作）、favorite 2（詳細/削除）、corkboard 4（個人ボード詳細/
     *       更新/削除・カードのピン止め）。</li>
     * </ul>
     * <p>{@code InboxBulkService#bulk} は {@code LABEL_ADD} のラベル所有検証を item ループ前へ移し、
     * 他者所有ラベル ID は全体を 404 で止める（ラベル ID の妥当性がスキップ件数の差として
     * 観測されるのを防ぐ）。</p>
     * <p>残り 21 件は凍結を継続する（違反隠蔽ではなく監査済み）。いずれも<b>リソース ID を
     * 認可スコープとして受け取らず、スコープを認証主体から解決する自己スコープ EP</b> であり、
     * 実体を伴わない {@code @PreAuthorize("isAuthenticated()")} は貼らない方針
     * （ロットA todo・onboarding と同じ判断基準）。内訳は reflection 10（テーマ一覧・
     * アーカイブフォルダ/検索/一括アーカイブ・科目紐づけ候補・通知設定 取得/更新・学期提案・
     * 今日ビュー・単語帳ビュー）、inbox 6（一覧・サマリ・ラベル一覧/作成・スヌーズ解除・
     * アーカイブ解除）、favorite 3（一覧・登録状態チェック・並び替え）、corkboard 2（個人ボード
     * 一覧・作成）。到達不能性は本 PR の契約テストで固定した。</p>
     * <p>契約テスト: {@code ReflectionPersonalScopeContractIT} / {@code InboxScopeContractIT} /
     * {@code FavoriteScopeContractIT} 新設、{@code CorkboardBoardScopeContractIT} 拡張。</p>
     *
     * <p><b>600 → 583</b>（2026-07-30 / 第2波・PII 領域 ロットA = contact 24 EP + family 15 EP の
     * 全数監査で 17 件解消）: 本ロットが削除した 17 行は contact / family、直前のロットB が
     * 削除した 36 行は actionmemo / quickmemo で<b>互いに素</b>であり重複はない。
     * 起点にした main は 636 行だったが、ロットB（36 件解消）の着地を取り込んだ結果
     * 600 − 17 = 583 となる。内訳:</p>
     * <ul>
     *   <li><b>実装是正（3件）</b>: 招待トークン経由のケアリンク参照・承認・拒否
     *       （{@code PublicCareLinkController}）に<b>当事者本人の照合</b>を敷設した。
     *       ケアリンクは双方の同意でのみ成立させる方針に合わせ、参照は当事者、承認・拒否は
     *       招待を受けた側に限定する（{@code CareLinkService#requireParty} /
     *       {@code #requireInvitee}）。</li>
     *   <li><b>存在秘匿の契約整備（7件）</b>: contact ドメインの当事者照合は元から entity 由来の
     *       ID で行っていたが、{@code ERROR_CODE_STATUS_MAP} 未登録のため 400 にフォールバックし
     *       存在秘匿の契約が成立していなかった。{@code CONTACT_006/010/014/015} を 404、
     *       {@code CONTACT_007} を 403 として登録し、申請の当事者外アクセスは
     *       {@code CONTACT_006}（404）に統一した。</li>
     *   <li><b>認可済み・番人から不可視（7件）</b>: チーム／組織のメンバー一覧（設計書
     *       {@code F04.8_contact.md §4.7} の公開範囲判定）、ケアリンクの通知設定変更・解除、
     *       チームケア通知上書き 3 EP。いずれも entity 由来スコープでの判定を監査のうえ
     *       {@code @AuthorizedInService} で明示承認した。</li>
     * </ul>
     * <p>自己スコープ EP（連絡先一覧・申請一覧・招待トークン一覧／発行・事前拒否一覧／追加・
     * プライバシー設定・自分のハンドル・ケアリンク一覧／招待発行・プレゼンス一括送信）と、
     * 対象ユーザー自身の公開設定に従うハンドル検索・capability トークンのみで成立する
     * 連絡先招待受諾は<b>凍結を継続</b>する（違反隠蔽ではなく監査済み。看板だけの
     * {@code @PreAuthorize("isAuthenticated()")} は貼らない）。契約は
     * {@code ContactScopeContractIT} / {@code CareLinkInvitationScopeContractIT} で固定した。</p>
     *
     * <p>600 → 581（2026-07-30 / 第2波・金銭 ロットB = payment 19 EP + pointcard 16 EP +
     * receipt 3 EP + ticket 2 EP の全数監査）: 起点にした {@code origin/main} の実測行数は 600
     * （3 手段で突合: {@code awk 'END{print NR}'} / {@code wc -l} /
     * PowerShell {@code (Get-Content|Measure-Object -Line).Lines}）。本ロットが削除した 19 行は
     * payment 9 行と pointcard 10 行で、第1波の todo / actionmemo / quickmemo とは
     * <b>互いに素</b>である。したがって現在値は 600 − 19 = 581 となる。</p>
     * <p>担当 40 EP を実コードで全数監査した結果、<b>他人の決済情報・ポイントカード・領収書へ
     * 到達できる認可の抜けは検出されなかった</b>。とくに金銭の副作用（外部課金・残高変更・
     * トークン発行・レコード削除）について、認可判定がすべて副作用より<b>前</b>に位置することを
     * 1 件ずつ確認した。分類は次のとおり:</p>
     * <ul>
     *   <li><b>ID を伴い Service で所有者一致を強制（19 件・解消済み）</b>: ポイントカード／グループは
     *       {@code findByIdAndUserId} の複合条件で引き当て、継続課金は
     *       {@code MembershipSubscriptionService#isOwnerOrGuardian}、会費領収書は
     *       {@code ReceiptService#getReceipt} の払い手／受益者照合、受益者指定の加入・チェックアウトは
     *       {@code PaymentAuthorizationService#authorizePayment}、エスクロー照会は
     *       {@code ConnectChargeService#buildPaymentView} が担う。看板だけの
     *       {@code @PreAuthorize("isAuthenticated()")} は貼らず、認可の所在を各 EP の Javadoc に
     *       {@code ファイル:行} で明記したうえで {@code @AuthorizedInService} を<b>メソッド単位</b>で
     *       付与して解消した（第1波と同方針）。</li>
     *   <li><b>自己スコープ（17 件・凍結維持）</b>: 絞り込みキーが
     *       {@code SecurityUtils#getCurrentUserId()} に固定され、リクエストで他会員を指定する余地が
     *       構造的に無い EP 群。自己スコープ専用マーカーの基盤が未着地のため、契約テストのみ先に張り、
     *       ストア行は凍結のまま残す（後続の retrofit でマーカーを付与する）。</li>
     *   <li><b>Phase 4 未実装のプレースホルダ（3 件・凍結維持）</b>:
     *       {@code MyPaymentController#listMySubscriptions} と
     *       {@code SubscriptionController} の 2 EP は固定応答を返すだけで情報開示も副作用も無い。
     *       実装するか撤去するかの設計判断が必要なため本ロットでは触らない。</li>
     *   <li><b>領収書 PDF ダウンロード（1 件・凍結維持）</b>:
     *       {@code ReceiptMyController#downloadMyReceiptPdf} は宛先不一致を 404 で秘匿することを
     *       契約テストで固定したが、正常系（PDF 本体の生成）を統合テストで安全に張れないため
     *       マーカーは付与せず凍結を維持する。</li>
     * </ul>
     * <p>同一コミットに以下の実装是正・契約テストを含む:</p>
     * <ul>
     *   <li>{@code GlobalExceptionHandler}: {@code PAYMENT_029}（会費支払い記録の不在）を 404、
     *       {@code PAYMENT_030}（払い手／受益者以外のアクセス拒否）を 403
     *       （<b>この 403 は後日 404 へ是正済み</b>。不在の {@code PAYMENT_029} と割れていて
     *       存在オラクルになっていたため。現行値は {@code GlobalExceptionHandler} を参照）、
     *       {@code RECEIPT_002}（領収書の不在・宛先不一致）を 404 に登録。3 コードとも未登録のため
     *       {@code Severity.WARN} 既定の 400 が返っており、Javadoc の宣言と実挙動が乖離していた。
     *       同ファイルへの変更は<b>この 3 エントリとコメントのみ</b>（並行整備中のため最小限）。</li>
     *   <li>契約テスト: {@code PointCardWalletScopeContractIT}（新設・16 EP）／
     *       {@code PaymentMoneyScopeContractIT}（新設）／
     *       {@code EscrowPaymentViewScopeContractIT}（新設・2 EP）／
     *       {@code ReceiptMyScopeContractIT}（新設・3 EP）／
     *       {@code MyTicketSelfScopeContractIT}（新設・2 EP）。
     *       「無関係な他ユーザー → 403 / 404」または「他ユーザーのデータが混入しないこと」を実測で固定し、
     *       金銭系では<b>操作が成立していないことを DB の実値</b>（member_payments の件数・
     *       membership_subscriptions の件数と解約予約／スキップ期日・カードの表示名／最終利用時刻・
     *       一時トークンの未発行）で確認した。正常系も併せて張っている。</li>
     * </ul>
     *
     * <p><b>583 → 564</b>（2026-07-30 / 第2波 ロットA・ロットBの束ね統合）: 上記ロットA
     * （contact / family、17 行解消）とロットB（payment / pointcard、19 行解消）は、strict
     * required status checks（main 更新のたびに全 PR が {@code BEHIND} になり CI 再走が必要になる
     * ruleset）による CI 再走コストを避けるため、個別に main へマージせず 1 本の PR に束ねて
     * マージした。両ロットは対象ドメインが<b>互いに素</b>（contact/family と payment/pointcard は
     * 一切重ならない）であるため、削除行数は単純合算でよい。起点は
     * {@code origin/main} の実測 600 行、ロットAが 17 行・ロットBが 19 行を解消したので
     * 600 − 17 − 19 = 564 となる。束ねた PR 自体は追加の認可是正を行っておらず、
     * 両ロットの成果をそのまま合成した値である。</p>
     *
     * <p><b>564 → 537</b>（2026-07-30 / 第1波 ロットC の main 追随マージ）: 上記の束ね統合
     * （第2波 ロットA・ロットB）が先に着地して main が 564 行になったため、第1波 ロットC
     * （reflection / inbox / favorite / corkboard・27 行解消）の期待値を合成し直した値である。
     * ロットC が削除する 27 行（reflection 12 / inbox 8 / favorite 3 / corkboard 4）と、
     * 束ねが削除した 36 行（contact 9 / family 8 / payment 9 / pointcard 10）は
     * <b>互いに素</b>であることを集合差分で機械的に確認済み（重複 0 件）。したがって
     * 564 − 27 = 537 となる。ロットC 自身は追加の認可是正を行っておらず、値の合成のみである。</p>
     *
     * <p><b>537 → 509</b>（2026-08-04 / 第2波 残務: gdpr・jobmatching・resume・payment 一部）:
     * 対象 28 EP を Controller → Service → Repository まで 1 件ずつ追跡し、認可判定が
     * 情報開示・副作用より<b>前</b>に位置することを確認したうえで、性質に応じてマーカーを付与した。
     * 分類は次のとおり:</p>
     * <ul>
     *   <li><b>実体由来の当事者・所有者照合（18 件）</b>: 履歴書は
     *       {@code findByIdAndUserId} の複合条件で引き当て（不一致は不存在と同じ 404 で存在を秘匿）、
     *       求人契約は {@code JobContractService#isParticipant} と
     *       {@code JobPolicy#canReportCompletion} / {@code canApproveCompletion}、
     *       QR は {@code JobPolicy#canIssueQrToken}、チェックインは
     *       {@code JobPolicy#canRecordCheckIn}、応募取り下げは応募行の
     *       {@code applicant_user_id} 照合が担う。認可の所在を各 EP の Javadoc に明記のうえ
     *       {@code @AuthorizedInService} をメソッド単位で付与した（第1波と同方針）。</li>
     *   <li><b>自己スコープ（10 件）</b>: 検索・作成のスコープが
     *       {@code SecurityUtils#getCurrentUserId()} に束縛され、リクエストで他人の識別子を
     *       指定する余地が構造的に無い EP 群。{@code @SelfScopedEndpoint} を付与し、
     *       {@code SelfScopedEndpointMarkerGuardTest} が要求する契約テストを併せて新設した。</li>
     * </ul>
     * <p>同一コミットに以下の実装是正・契約テストを含む:</p>
     * <ul>
     *   <li>{@code ResumePhotoService#uploadPhoto}: 所有者確認を入力検証・画像再エンコードより
     *       <b>前</b>へ移した。所有者以外に対して「形式は妥当だが履歴書が無い」と
     *       「形式が不正」の差分を返さないことで、履歴書の存在有無が推測される余地を無くす。</li>
     *   <li>契約テスト: {@code JobContractLifecycleScopeContractIT}（新設・11 EP）／
     *       {@code ResumeOwnerScopeContractIT}（新設・11 EP）／
     *       {@code GdprSelfScopeContractIT}（新設・4 EP）／
     *       {@code MembershipSubscriptionSelfListScopeContractIT}（新設・1 EP）。
     *       「当事者・所有者以外 → 403 / 404」「他ユーザーのデータが結果に混入しないこと」を
     *       実測で固定し、書き込み系では<b>操作が成立していないことを DB の実値</b>
     *       （契約ステータス・応募ステータス・履歴書のタイトルと photo_key・
     *       チェックイン行の件数・複製の不発生）で確認した。正常系も併せて張っている。</li>
     * </ul>
     * <p>なお {@code SubscriptionController} の 2 EP（Phase 4 未実装のプレースホルダ）は、
     * 実装するか撤去するかの設計判断が未了のため本ロットでも触らず凍結を維持する。</p>
     *
     * <p>本ロットの基点は当初 564 行（第1波 ロットC が main へ着地する前）であり、単独では
     * 564 − 28 = 536 であった。ロットC が先に main へ着地して 537 行となったため、
     * main 追随マージで期待値を合成し直している。ロットC が削除した 27 行
     * （reflection / inbox / favorite / corkboard）と本ロットが削除する 28 行
     * （gdpr / jobmatching / resume / payment）は<b>互いに素</b>であることを集合差分で
     * 機械的に確認済み（重複 0 件）。したがって 537 − 28 = 509 となる。</p>
     *
     * <p>509 → 504（2026-08-04）: #2531「todo ドメイン認可ガードの一元化」で
     * {@code PersonalBlogController.listMyPosts} と {@code UserTodoStatusLabelController} の
     * create/delete/list/update の計5件が Service 層（{@code TodoStatusLabelService#validateScopeAccess}
     * 等）へ認可判定を集約したことで検出条件（Controller 直下の認可シグナル）から外れ、違反が解消。
     * ただし #2531 のマージ時に凍結ストア更新が PR に含まれず取り残されていたため、本更新で棚卸しした。
     * 認可自体は Service 層で実施されており（PERSONAL スコープの actorId 照合、契約テスト
     * {@code TodoStatusLabelScopeContractIT} で他人アクセスの拒否も確認済み）、違反隠蔽ではなく
     * 実態にストアを合わせる是正。</p>
     *
     * <p>認可漏れ(IDOR)全域監査戦役・第3波「村」ロットA（2026-08-04）: 504 → 467（37 行削除）。
     * 本ロットの基点は分岐時点の 509 であり単独では 509 − 37 = 472 だが、上記 #2531 の棚卸し（5 行）が
     * 先に main へ着地したため、main 追随マージで合成し直した値である。両者が削除する行は
     * <b>互いに素</b>であることを集合差分で機械的に確認済み（重複 0 件）。したがって 504 − 37 = 467。
     * 対象は {@code VillageMatchRecruitController}（11 EP）/ {@code VillageMeetupController}
     * （在庫 10 EP。出欠・コメント・宿題系は別ロット担当のため対象外）/
     * {@code VillageJoinRequestController}（6 EP）/ {@code VillageRecruitCategoryController}
     * （5 EP）/ {@code VillageMembershipController}（5 EP）。全 37 EP は Service 層で
     * {@code findActiveByVillageIdAndSubject} を根拠に認可判定済みであることを確認し、
     * {@code @AuthorizedInService} を付与（{@code VillageJoinRequestController#listMine} のみ
     * IDOR 閉塞（他人の識別子を受け取らない構造）を理由に {@code @SelfScopedEndpoint} を付与）。
     * 監査の結果、2 箇所で認可条件を村内の標準の流儀へ揃えた:</p>
     * <ul>
     *   <li>{@code VillageMatchRecruitController#list}: 一覧も詳細取得（{@code get}）と同じく
     *       村人限定とする。{@code VillageMatchRecruitService#listRecruits} に
     *       {@code ensureVillager} を敷設し、兄弟メソッドと判定基準を一致させた。</li>
     *   <li>{@code VillageMatchRecruitController#update} / {@code VillageMeetupController} の
     *       update・cancel・confirm・candidate-dates 系: 投稿者/幹事の本人判定に、状態遷移系
     *       （{@code ensureRecruitReviewer}）と同一の現役性述語
     *       {@code findActiveByVillageIdAndSubject} を先行させ、更新系と状態遷移系の判定を
     *       同一基準に揃えた（#2284 §12 と同型）。{@code ensureAuthor} / {@code requireOrganizer}
     *       の双方に適用。</li>
     * </ul>
     *
     * <p>467 → 434（2026-08-04 / 第3波「村」ロットB）: 村ドメインの 33 エンドポイントを全数監査し、
     * 主張の内容ごとにマーカーを付与して返済した。内訳は
     * {@code VillagePin} 4 / {@code VillageNewsletter} 4 / {@code VillageReport} 3 /
     * {@code VillagePilgrimage} 3 / {@code VillageLobby} 3 / {@code VillageCreationRequest} 3 /
     * {@code VillageCalendar} 3 / {@code VillageRepresentative} 2 / {@code VillageNickname} 2 /
     * {@code VillageSerendipity} 1 / {@code VillageSearch} 1 / {@code VillageLobbyPresence} 1 /
     * {@code VillageFeed} 1 / {@code VillageController} 1 / {@code PostingIdentity} 1。</p>
     * <ul>
     *   <li>認可を新設した 3 EP —
     *       {@code VillageNewsletterController.getSettings}（掲示板と同一の閲覧認可へ委譲）/
     *       {@code listSendLogs}（現役 HEADMAN・ELDER のみ）/
     *       {@code VillageFeedController.feed}（村内コンテンツを現役の村人である村に限定）</li>
     *   <li>残りは Service 層に実効的な認可が実在すること、または検索条件が認証主体に
     *       束縛され他人のデータへ到達し得ないことを追跡して確認済み。契約テストは
     *       {@code VillageLotBScopeContractIT} / {@code VillageSelfScopeContractIT} に張っている。</li>
     * </ul>
     * <p>本ロットの基点は分岐時点の 504 であり単独では 504 − 33 = 471 だが、上記ロットA（37 行）が
     * 先に main へ着地したため、main 追随マージで合成し直した値である。ロットA が削除する 37 行と
     * 本ロットが削除する 33 行は <b>互いに素</b>であることを集合差分で機械的に確認済み（重複 0 件）。
     * したがって 467 − 33 = 434。</p>
     *
     * <p>434（変化なし、2026-08-04）: {@code scopefolder.entity.ScopeType} を
     * {@code scopefolder.entity.enums.ScopeType} へ移設（D-1 番人の「共有される値オブジェクトは
     * entity.enums 配下」除外規定に実体を合わせる是正）した副作用として、本ストアのキーが
     * メソッド完全修飾シグネチャ（引数の完全修飾型名を含む）で構成されているため、
     * {@code ScopeType} を引数に取る6エンドポイント（{@code NotificationController.listNotifications} /
     * {@code MyScopeFolderController.createFolder / getDefaultFolder / getFolders /
     * getNotificationSummary / reorderFolders}）のキー文字列がパッケージ名の変更分だけ変わった。
     * 旧キー6件が解消・新キー6件が追加され、差引ゼロで行数は変わらない。
     * 認可の実態（未認可であること自体）は一切変わっておらず、新規の認可違反ではなく
     * 既存負債のキー改名である。この同一性は同一コミット内の
     * {@code git diff .../9ed4737d-c74f-4374-923e-4663d3c9e256} が
     * 「6行削除・6行追加（内容はパッケージ名のみ差分）」という形で機械的に検証可能である。</p>
     *
     * <p>405 → 369（第4波ロットB・2026-08-05）: circulation 22 行 / committee 14 行を返済。
     * 内訳は次のとおりで、いずれも「実体由来スコープでの認可が呼び出しグラフ上で到達可能である」
     * 状態にしたうえでの削除である（マーカー付与による沈黙ではない）。</p>
     * <ul>
     *   <li>circulation の押印 5 EP とコメント削除 1 EP — {@code CirculationAccessGuard} を新設し、
     *       受信者行・コメント行が<b>当該文書に属し、かつ操作者本人のものである</b>ことを検証する</li>
     *   <li>circulation の文書ライフサイクル 8 EP（Org/Team 各 4）・あて先増減 2 EP・添付管理 3 EP・
     *       エクスポート 2 EP — 既存の {@code AccessControlService} による per-scope 判定を
     *       委譲 1 段で到達できる形に整理（判定内容は不変）</li>
     *   <li>{@code MyCirculationController.listCreatedDocuments} — 検索条件が認証主体に束縛されるため
     *       {@code @SelfScopedEndpoint}（契約テストは {@code CirculationStampRecipientAclScopeContractIT}）</li>
     *   <li>committee 14 EP — {@code CommitteeAccessGuard} を新設し、委員会メンバーシップ・
     *       委員会内ロール・招集状の宛先本人性の判定を集約</li>
     * </ul>
     *
     * <p>369 → 331（第4波ロットC・2026-08-05）: schedule 28 行 / scopefolder 10 行を返済。
     * 内訳は次のとおりで、いずれも認可の所在をコード上に確立したうえでの削除である。</p>
     * <ul>
     *   <li>{@code ScheduleAccessGuard} を新設し、個人スケジュールの所有者判定と
     *       代理委任のあて先本人判定を集約（{@code PersonalScheduleController} の
     *       詳細・更新・削除・一括削除、{@code ScheduleDelegationController} の承諾・辞退）</li>
     *   <li>{@code CalendarSyncAccessGuard} を新設し、チーム／組織のカレンダー同期トグルの
     *       アクティブメンバー判定を集約（拒否は存在秘匿の 404 に畳む）</li>
     *   <li>{@code ScopeFolderAccessGuard} を新設し、マイスコープフォルダの所有者判定を集約
     *       （更新・削除・アイテム追加削除・一括振り分け。一括系も 1 件ずつ判定を通す）</li>
     *   <li>代理委任の指定・取り消し・自状況照会は、スケジュール実体由来スコープに対する
     *       {@code ScheduleService#checkScopeViewAccess} を public 入口で行う</li>
     *   <li>出欠一括更新は {@code ScheduleService#checkScopeAdminAccess} を public 入口で行う</li>
     *   <li>チーム／組織のスケジュール一覧は {@code ContentVisibilityChecker#filterAccessible} を
     *       入口メソッドから直接呼ぶ形へ整理（判定内容は不変）</li>
     *   <li>対象の識別子を一切受け取らない 19 EP は {@code @SelfScopedEndpoint}
     *       （契約テストは {@code ScheduleAuthzScopeContractIT} /
     *       {@code ScopeFolderAuthzScopeContractIT}）</li>
     * </ul>
     *
     * <h3>Wave6 ロットE（74 → 50 単独時点）</h3>
     * <p>contact / favorite / inbox の 24 EP を監査し、いずれも
     * {@code SecurityUtils.getCurrentUserId()} のみを検索条件・保存条件に渡す自己スコープ
     * （{@code @SelfScopedEndpoint}）、ないしサービス層で開示制御を行う
     * （{@code @AuthorizedInService}）であることを確認したうえで、該当 24 行を削除した。
     * 契約テストは {@code ContactScopeContractIT} / {@code FavoriteScopeContractIT} /
     * {@code InboxScopeContractIT}。</p>
     *
     * <h3>Wave6 ロットE と Wave7 ロットA の合流（74 → 22）</h3>
     * <p>本ロットの基点は分岐時点の 74 であり単独では 74 − 24 = 50 だが、並行して進んでいた
     * Wave7 ロットA（金銭・記録系17コントローラ31EP、PR #2670）が先に main へ着地したため、
     * main 追随マージで合成し直した値である。ロットA は 74 → 43（31 行削除）で、その31行の内訳は
     * favorite 3 行（listFavorites / checkFavorite / reorderFavorites）＋
     * notification/payment/pointcard/receipt/ticket/todo 系 28 行。
     * 本ロットの24行（contact 15・favorite 3・inbox 6）とロットA の31行は
     * <b>favorite 3 行のみが重複</b>し（同一 EP を両ロットが別々に認可監査した）、
     * それ以外（本ロットの contact 15・inbox 6 の計21行、ロットAの28行）は互いに素である。
     * 重複除去した和集合は 24 + 31 − 3 = 52 行。したがって 74 − 52 = 22。
     * 実際の解消手順は、main の43行（ロットA適用後）から本ロット独自の contact・inbox 計21行を
     * 追加削除する形で行った（favorite 3 行は既に main 側の削除で消えているため二重に触れていない）。
     * 削除後の実行数は {@code grep -c . <ストアファイル>} で 22 であることを実測確認済み。</p>
     *
     * <h3>Wave6 ロットF の合流（22 → 9）</h3>
     * <p>Wave6 ロットF（reflection 10・corkboard 2・advertising 1 の計13EP、本ファイル）を
     * ロットE 着地後の main（22行）へ追随マージした。ロットFが監査した13EPは、いずれも
     * ロットE・ロットAの対象と重複しない（ドメインが完全に独立）。対象データの検索・更新条件が
     * 認証主体（{@code SecurityUtils.getCurrentUserId()}）に構造的に束縛されていることを確認し、
     * {@code @SelfScopedEndpoint} を付与（契約テストは {@code ReflectionPersonalScopeContractIT} /
     * {@code CorkboardBoardScopeContractIT} / {@code AdReportIT}）。したがって 22 − 13 = 9。
     * 削除後の残行数は {@code grep -c . <ストアファイル>} で 9（family 7・tournament 2）であることを
     * 実測確認済み。</p>
     *
     * <p><b>9 → 0</b>（第7波ロットB・戦役最終ロット）: 本ロットの基点は分岐時点の 43 であり、
     * 独立に family 7 / inbox 6 / reflection 10 / corkboard 2 / advertising 1 /
     * tournament fee 2 / contact 15 の計 43 EP を全数監査してストアを空にする形で作業していたが、
     * 並行して進んでいた Wave6 ロットE（contact 15・inbox 6 を含む 24 EP）およびロットF
     * （reflection 10・corkboard 2・advertising 1 の計13EP）が先に main へ着地したため、
     * main 追随マージで合成し直した。本ロットが監査した contact 15・inbox 6・reflection 10・
     * corkboard 2・advertising 1（計 34 行）は、ロットE・ロットFが削除した行と<b>完全に重複</b>し
     * （同一 EP を両ロットが別々に認可監査し、いずれも同一結論・自己スコープに到達）、二重差分は
     * 生じない。ロットE・ロットFが未着手だった family 7 / tournament fee 2（計 9 行）が
     * 本ロット固有の追加解消であり、両ロット合流後の 9 行とちょうど一致する。したがって
     * 9 − 9 = 0。内訳:</p>
     * <ul>
     *   <li><b>実装是正（1件）</b>: {@code TournamentFeeCheckoutController#checkout} は
     *       fee 実体の主催組織・対象チームと払い手を照合する認可判定が無く、対象外の
     *       fee でも決済が実行できる状態だった。{@code TournamentFeePaymentService#requireEligible}
     *       を新設し、{@code getMyTournamentFees} と同一基準（主催組織のアクティブメンバー・
     *       {@code SPECIFIC_TEAMS} は対象チームのアクティブメンバー）で fee 実体から検証し、
     *       対象外は不存在と同じ {@code FEE_NOT_FOUND}（404）で秘匿するよう是正した。</li>
     *   <li><b>自己スコープ（大半）</b>: 検索・作成・登録先が
     *       {@code SecurityUtils#getCurrentUserId()} に束縛され、リクエストで他人の識別子を
     *       指定する余地が構造的に無い EP 群。{@code @SelfScopedEndpoint} を付与し、
     *       {@code SelfScopedEndpointMarkerGuardTest} が要求する契約テストを併せて新設・拡張した。</li>
     *   <li><b>認可済み・番人から不可視</b>: {@code ContactHandleController#searchByHandle}
     *       （開示は対象ユーザー自身の公開設定に従うサイレント方式）・
     *       {@code ContactInviteController#acceptInvite}（capability トークンで認可）・
     *       {@code TournamentFeeCheckoutController#checkout}（上記 requireEligible）は
     *       {@code @AuthorizedInService} で明示した。</li>
     * </ul>
     * <p>契約テスト: {@code ContactScopeContractIT} / {@code CareLinkInvitationScopeContractIT} /
     * {@code InboxScopeContractIT} / {@code ReflectionPersonalScopeContractIT} /
     * {@code CorkboardBoardScopeContractIT} 拡張、{@code AdReportServiceTest} 新設、
     * {@code TournamentFeePaymentServiceTest} 拡張（対象外 fee の決済拒否を追加）。
     * 本 PR をもって認可漏れ(IDOR)全域監査戦役の凍結ストア全数返済が完結する。</p>
     */
    private static final int EXPECTED_LINES_AUTHZ_WAVE4 = 0;

    /**
     * クロスドメイン Entity 参照禁止ストア（D-1）の期待行数。
     * 更新手順は {@link #EXPECTED_LINES_AUTHZ_WAVE4} と同様（対象ファイル:
     * {@code 584c3a46-b9c1-4cc2-bf74-e0a18eab1bef}）。
     *
     * <p>2138 → 2135（2026-07-23）: {@code admin.controller.SystemAdminDashboardController} の
     * 一覧3エンドポイントを Summary DTO 返却に是正し、Controller からの他ドメイン Entity 参照
     * 3 件（auth.UserEntity / organization.OrganizationEntity / team.TeamEntity）が根治で解消。
     * 違反隠蔽ではなく正当な負債返済に伴う縮小。</p>
     *
     * <p>2135 → 2129（2026-08-04）: {@code scopefolder.entity.ScopeType}（フィールド・振る舞いを
     * 持たない純粋な2値enum）を {@code scopefolder.entity.enums.ScopeType} へ移設。D-1 番人は
     * {@code ..entity.enums..} 配下の enum を「共有される値オブジェクト」としてドメイン越境import
     * の対象外に除外しており、本 enum はこの除外規定に該当する実体であるにも関わらず
     * {@code entity} 直下にあったため対象外になっていなかった。規約に実体を合わせた結果、
     * dashboard / notification（2箇所） / role の計4クラスから参照していた既存違反6行が解消。
     * 違反隠蔽ではなく、共有値オブジェクトの置き場所を規約どおりに是正した結果の縮小。</p>
     *
     * <p>2129 → 2068（2026-08-27）: origin/main とのマージ（CMP-042 / #2787 復活作業）で、
     * このブランチの分岐後に main 側で解消された D-1 越境依存 61 行が chip-away
     * （FreezingArchRule の既定挙動・解消済み違反の自動削除）で反映された。フルビルド
     * （{@code ./gradlew build}、{@code --tests} 絞り込みなし）で実測した値へ追随。</p>
     * <p>正式1e8の全量解析と原因検分で確認した旧原因17件の削減（2063→2046）。</p>
     */
    // CMP-261012-0313: SkillMatrixService がマトリクスの行を role の UserRoleRepository（UserRoleEntity）から引くのをやめ、
    //   在籍メンバーの userId を tx の外（SkillMatrixController → AccessControlService#listActiveRegularMemberIds）で
    //   解決して渡す形にしたため、SkillMatrixService を主語とする行がすべて解消（追加 0・削除 2）。
    // CMP-260925-0905: ConfirmableNotificationReminderBatchService が UserEntity に依存しなくなり6行減。2044→2038。
    // Issue #3892: OrganizationService の InviteTokenEntity 直接依存解消で1行減（追加0）。
    private static final int EXPECTED_LINES_CROSS_DOMAIN_ENTITY_D1 = 2037;

    /**
     * 越境 {@code @Transactional} 禁止ストア（D-3）の期待行数。
     * 更新手順は {@link #EXPECTED_LINES_AUTHZ_WAVE4} と同様（対象ファイル:
     * {@code f14374b1-655e-4df2-8e82-2d79c8df9174}）。
     *
     * <p>1505 → 1459（2026-08-28）: origin/main とのマージ（CMP-042 / #2787 復活作業）で、
     * このブランチの分岐後に main 側で解消された D-3 越境依存 46 行が chip-away
     * （FreezingArchRule の既定挙動・解消済み違反の自動削除）で反映された。フルビルド
     * （{@code ./gradlew build}、{@code --tests} 絞り込みなし）で実測した値（JUnit XML の
     * AssertionFailedError メッセージ「1505 → 1459 に減少（-46件）」）へ追随。</p>
     *
     * <p>CMP-260820-1014 で所属スコープ列挙を正本サービスへ集約後、CIフル解析で実測した
     * {@code 1450 → 1407}（43件解消）へ追随。</p>
     * <p>正式1e8の削減41件は旧原因3件と注釈入口scope38件。scope分は越境解消としない。</p>
     */
    // origin/main の CMP-260922-2230（1459→1447、12件解消）は上記1407行版の
    // 削除集合に全件包含されるため、並行ブランチの削除数を二重加算しない。
    // F01.2.1 6-C: DashboardService からクラス単位の @Transactional を外したため、
    // DashboardService の越境依存 46 行が解消（追加 0・削除 46）。
    // 6-A 側の期待値 1363 − 46 = 1317（6-A 統合後の実数）。
    // Issue #2997 G8: 1317 -> 1308（-9）。ActionMemoReminderBatchService と TodoDueReminderBatch が
    //   業務TX（クラス/メソッドの @Transactional）を持たなくなり、UserRepository / NotificationRepository への
    //   依存行が各3件ずつ消えた。CI shard1・2 の実測 -9 件と一致。
    // CMP-261012-0313: SkillMatrixService がマトリクスの行を role の UserRoleRepository（UserRoleEntity）から引くのをやめ、
    //   在籍メンバーの userId を tx の外（SkillMatrixController → AccessControlService#listActiveRegularMemberIds）で
    //   解決して渡す形にしたため、SkillMatrixService を主語とする行がすべて解消（追加 0・削除 4）。
    // Issue #2997 G7-a: 1304 -> 1298（-6）。DigestAsyncExecutor と TeamSlotNoteNotifyListener が @Transactional を外した（各 3 行、追加 0・削除 6）。
    // Issue #3892: OrganizationService の InviteTokenRepository 直接依存解消で3行減（追加0）。
    // CMP-261012-0315: TeamFriendsService が TeamRepository を TeamService（team ドメインの公開 Service）に置き換え、
    //   TeamRepository への依存行が3件解消（追加 0・削除 3）。1295 -> 1292。
    private static final int EXPECTED_LINES_CROSS_DOMAIN_TX_D3 = 1292;

    /**
     * 推移的クロスドメイン {@code @Transactional} 番人（D-3T）の初期凍結行数。
     * CMP-260820-1016 の未絞り込み全量解析に先立ち、同一の本番クラス集合を読むD-3T単体で
     * 初回生成したストア（{@code 296295dd-06cf-4f7b-bf82-315ba12ff501}）を実測。
     * PR #3462 の main 追従で追加された27件を再凍結し、期待件数へ反映した。
     * PR #3447 の main 追従で追加された5件も同様に反映した。
     *
     * <p>PR #3387 D-3T 根治（軍議書 gungi-3387-d3t.md 第3版 §3・AC-D3T-2）: member の閲覧系
     * （TeamPageService・MemberProfileService・TeamPageSectionService）からクラス単位の readOnly TX を
     * 外したことで発火しなくなる旧凍結 21 行（MemberProfileService getProfile/listProfiles/lookupMembers
     * 各3・TeamPageSectionService listSections 3・TeamPageService checkPageAdminOrNotFound 2/
     * checkPageMembershipOrNotFound 3/getPage 3/listPages→MembershipRepository 1）を削除。追記は 0 行。
     * {@code 7684 → 7663}。</p>
     *
     * <p>CMP-260923-0954 W2（認可をトランザクションの外のファサードへ）: ShiftSwapService 20 行・
     * ShiftChangeRequestService 13 行（凍結済みの旧 private 認可ヘルパーを含む）・ShiftAutoAssignService 18 行、
     * 計 51 行が解消。origin/main のストアとの差分は「追加 0・削除 51（上記 3 サービスのキーのみ）」。
     * {@code 7661（#3544 取込み後の main） → 7610}。</p>
     *
     * <p>CMP-260923-0954 W1 の作り替え（シフト希望・ポジション。{@code ShiftRequestFacade} / {@code ShiftPositionFacade}）:
     * ShiftRequestService 17 行のうち 14 行・ShiftPositionService 14 行、計 28 行が解消。origin/main のストアとの差分は
     * 「追加 0・削除 28（上記 2 サービスのキーのみ）」。残す 2 行は認可と無関係な越境:
     * ShiftRequestService の submitRequest → ProxyInputRecordRepository と buildAndSaveProxyInputRecord →
     * ProxyInputRecordRepository（代理入力の記録。K3: 名前・引数・クラスの {@code @Transactional} を維持して入口のまま保つ）。
     * {@code 7610 → 7582}。</p>
     *
     * <p>同 W1 の Codex 検分1巡目 P2: getRequestSummary → UserRoleRepository の 1 行も解消（提出対象メンバーの列挙を
     * {@code ShiftRequestFacade} が {@code RoleService#getMemberCandidateUserIdsByTeamId} から取得して tx 本体へ
     * 引数で渡す形にし、tx 本体から role の Repository 依存を除去。死んだ引数 actorUserId も削除）。
     * origin/main のストアとの差分は「追加 0・削除 29（W1 の 2 サービスのキーのみ）」。{@code 7582 → 7581}。</p>
     *
     * <p>CMP-260923-0954 W4（recruitment 金銭・制裁。{@code RecruitmentMoneyFacade}）: 認可を tx の外へ出したことで、
     * RecruitmentCancellationPolicyService の getPolicy / updatePolicy / archivePolicy（各 role の 2 行、計 6）・
     * RecruitmentPenaltyService.liftPenalty（role の 2 行）・旧シグネチャの RecruitmentCancellationFeeWaiveService.waive（10 行）、
     * 計 18 行を削除。追加 0。{@code 7581 → 7563 → 7564}（waive の引数追加によるキー改名: 旧キーの AuditLogRepository 行を削除し新シグネチャの同行を追加。到達先は同じ）。残した行: confirmApplication → RoleRepository / UserRoleRepository の 2 行
     * （通知経路から到達しないことを静的に証明できなかったため）。</p>
     *
     * <p>CMP-260923-0954 W3b（確認通知の recipients/page を {@code ConfirmableNotificationRecipientPageFacade} へ）:
     * {@code ConfirmableNotificationQueryService.getRecipientsPage} → RoleRepository / UserRoleRepository と
     * {@code ConfirmableNotificationService.getRecipientsPage} → RoleRepository / UserRoleRepository の計 4 行が解消
     * （認可を tx の外へ出し、tx 本体は AccessControlService に依存しない。Service 側の委譲メソッドは廃止）。
     * 残す 2 行は認可と無関係な越境: {@code ConfirmableNotificationService.cancel} /
     * {@code ConfirmableNotificationConfirmService.cancel} → UserRepository（K3: 名前・引数・{@code @Transactional} を維持）。
     * main のストアとの差分は「追加 0・削除 4（上記のキーのみ）」。{@code 7564（W4 取込み後の main） → 7560}。</p>
     *
     * <p>CMP-260923-0954 W5（recruitment 募集・テンプレート。{@code RecruitmentListingFacade}）: 認可を tx の外へ出したことで
     * 22 行を削除。追加 0。{@code 7560（W3b 取込み後の main） → 7538}。内訳: RecruitmentListingService の archive・cancelByAdmin・cancelInternal・
     * getDistributionTargets（旧シグネチャ）・setDistributionTargets（旧シグネチャ）が各 role の 2 行（計 10）、
     * publish・update・updateInternal が RoleRepository の各 1 行（計 3。UserRoleRepository は通知対象の列挙・個人札の
     * 対象スコープ検証が直接読むため残す）、RecruitmentParticipantService の listParticipants（旧シグネチャ）・markAttended が
     * 各 role の 2 行（計 4）、RecruitmentTemplateService の getTemplate（旧シグネチャ）が MembershipRepository の 1 行・
     * archive（旧シグネチャ）・update（旧シグネチャ）が各 role の 2 行（計 5）。
     * 残した行: updatePersonalDraft・cancelPersonalListing・publishPersonal（個人札の専用経路は本人判定を tx 内に持つ）、
     * create・createFromTemplate・checkListingManagementAccess、validateAndNormalizePayee → MembershipRepository
     * （受領者の所属検証は {@code AccessControlService} ではなく {@code MembershipScopeQueryService} 経由に替えたが、
     * 到達先の Repository は同じ）。</p>
     *
     * <p>CMP-260923-0954 W6a（shift の schedules・slots・remind・PDF を {@code ShiftScheduleFacade} /
     * {@code ShiftSlotFacade} / {@code ShiftPdfFacade} へ）: 認可を tx の外へ出し、tx 本体の
     * ShiftScheduleService（42 行）・ShiftSlotService（29 行）・ShiftPdfService（10 行）は
     * AccessControlService・Gate にクラスごと依存しなくなったため、計 81 行が解消（すべて認可由来の
     * MembershipRepository / RoleRepository / UserRoleRepository への到達）。さらに
     * ShiftPreferenceReminderBatchService.triggerManualReminder → RoleRepository の 1 行も解消
     * （認可の {@code checkAdminOrAbove} 経由の到達のみだったため）。同メソッドの UserRoleRepository・通知・監査ログ・
     * UserRepository への行は、未提出者の抽出・通知・監査ログという業務由来の到達なので残す。
     * main のストアとの差分は「追加 0・削除 82（上記のキーのみ）」。{@code 7538（W5 #3600 取込み後の main） → 7456}。</p>
     * <p>正式1e8の削減47件は旧原因35件と注釈入口scope12件。scope分は越境解消としない。</p>
     *
     * <p>学校出欠の認可（{@code SchoolAttendanceAccessPolicy} / 各 {@code *Facade}。PR #3598）: 認可を tx の外へ出し、
     * tx 本体の AttendanceLocationService（4 行）・AttendanceRequirementEvaluationService（8 行）・
     * AttendanceStatisticsService（2 行）・AttendanceSummaryService（3 行）・DailyAttendanceService（3 行）・
     * PeriodAttendanceService（4 行）・TransitionAlertService（3 行）は AccessControlService にクラスごと依存しなくなった
     * ため計 27 行が解消。FamilyAttendanceNoticeService は acknowledgeNotice・applyToAttendanceRecord・getTeamNotices の
     * checkAdminOrAbove を除去して role の 6 行が解消（submitNotice の {@code checkCareLink} → UserCareLinkRepository の
     * 1 行は tx 内に残すので残す）。計 33 行（すべて認可由来の MembershipRepository / RoleRepository / UserRoleRepository /
     * UserCareLinkRepository 等への到達）。ClassHomeroomService・DisclosureService・AttendanceRequirementService は
     * 本 PR の対象外で残す。main のストアとの差分は「追加 0・削除 33（上記のキーのみ）」。{@code 7409 → 7376}。</p>
     *
     * <p>CMP-261007-2052（ブログ一覧の非所属者開放）: {@code BlogPostService.listByTeam} / {@code listByOrganization} から
     * メンバー限定（{@code AccessControlService#checkMembership}）を外し、スコープの門は取引を持たない
     * {@code BlogScopeAccessGuard} へ出した（Controller が先に呼ぶ）。これにより両入口から MembershipRepository への
     * 到達 2 行が解消。追加 0（FreezingArchRule の既定挙動・解消済み違反の自動削除で反映）。{@code 7364 → 7362}。</p>
     *
     * <p>F01.2.1 6-A（組織グループ宛て告知）: {@code AnnouncementBroadcastService.validateTargetTeamIds} を廃止し、
     * 宛先の検証・展開を tx の外の {@code BroadcastAudienceResolver} へ出したため、その入口の 1 行
     * （→ UserRoleRepository）が解消。追加 0・削除 1。{@code 7376 → 7375}。</p>
     *
     * <p>F01.2.1 6-C（組織告知のダッシュボード表示判定）: {@code DashboardService} からクラス単位の
     * {@code @Transactional(readOnly = true)} を外し、各ドメインの部品が自分の tx で読む形にしたため、
     * {@code DashboardService} を入口とする 93 行がすべて解消（getPersonalDashboard 24・getTeamDashboard 21・
     * getOrgDashboard 21・loadRecentActivity 14・filterAnnouncementGated 3・loadUnreadThreads 3・buildGreeting 2・
     * buildScopeCoverage 1・getActivePlatformAnnouncements 1・getPersonalTodos 1・loadMyPosts 1・
     * loadPersonalCalendarCounts 1）。追加 0・削除 93。{@code 7375 → 7282}。</p>
     *
     * <p>6-A と 6-C の統合（merge）: 6-A 側の期待値 7357 から 6-C の返済 93 行を引いた実数 7264 に合わせた。</p>
     *
     * <p>F01.2.1 6-E（グループ宛て告知の push）: 公開の印を渡すため {@code SurveyService.publishSurvey} の入口を
     * 3引数版から4引数版（{@code boolean} 付き）1本に差し替えた。既存負債 2 行（→ OrganizationRepository /
     * UserRoleRepository）の入口名を付け替えただけで、追加 0・削除 0。増減なし。
     * 告知の push は social ドメインの outbox（{@code social_notification_outbox}）へ書くだけで、notification の
     * Repository へは届かない（ストア変更なし）。</p>
     */
    // CMP-260820-1018: Proxy の一覧・アップロードURL生成を非TX認可入口へ整理したため4行減。Role依存自体は残る。
    // main: BetaGrantService の通知RepositoryへのTX到達12行減も統合。独立した削除16行で7376→7360。
    // Issue #2997 jobmatching: apply / acceptApplication / reportCompletion / recordCheckIn(fireNotifications) の
    // 通知を AFTER_COMMIT リスナーへ移したため、通知系Repository(4)+UserRepository への到達25行減。7264→7239。
    // 内訳: fireNotifications 5・recordCheckIn 5・apply 5・acceptApplication 5・reportCompletion 5（CI 実測 7239 と一致）。
    // Issue #2997 recruitment(G2): publish / confirmApplication / sendPublishedNotifications /
    // distributeFriendListing の通知を AFTER_COMMIT リスナーへ移したため、通知系Repository+UserRepository への到達26行減。
    // 一方、受信者解決の private 化（sendPublishedNotifications→resolvePublishedRecipients の改名）で
    // UserRoleRepository/FollowRepository への到達2行が同債務のまま付け替わった（+2）。7239→7215（実測一致、差し引き-24）。
    // 内訳: distributeFriendListing 9・confirmApplication 5・publish 5・sendPublishedNotifications 7（改名で+2のため実減は26-2）。
    // D-1 API境界（93124b52）も distributeFriendListing の Entity 露出1行が消え 603→602。
    // D-3（他の6ストア）は CI の整合性テストが不一致を報告していないため変更なし。

    // Issue #2997 G8: 軽量バッチ群の付随通知を業務TXから切り離し 7264 -> 7238（-26。G1 と併せた最終値は 7213）。
    //   @Transactional を外した actionmemo execute 3 / repairplan execute 3 / todo 2メソッド 10 /
    //   reflection processDueReminders 5、および sendRemind が NotificationHelper を呼ばなくなり
    //   到達しなくなった 5（UserRepository と通知系4）。sendRemind の RoleRepository/UserRoleRepository は
    //   AccessControlService 経由で残る。CI shard1 の実測 -26 件と一致。
    // CMP-261012-0313: SkillMatrixService がマトリクスの行を role の UserRoleRepository（UserRoleEntity）から引くのをやめ、
    //   在籍メンバーの userId を tx の外（SkillMatrixController → AccessControlService#listActiveRegularMemberIds）で
    //   解決して渡す形にしたため、SkillMatrixService を主語とする行がすべて解消（追加 0・削除 2）。
    // G2(recruitment)との合算: 7213 - 24 = 7189（ストア実数と一致）。
    // main: CMP-260821-1027 の cancel/agree が解消した role の RoleRepository/UserRoleRepository 到達4行を除外し 7185。
    // Issue #2997 G6(shift / ticket): 付随通知を業務TXから切り離し 7185 -> 7163（-22）。
    //   ShiftPreferenceReminderBatchService.processReminders は @Transactional を外したため 7、
    //   triggerManualReminder は通知を AFTER_COMMIT リスナーへ移したため UserRepository と通知系4の 5
    //   （UserRoleRepository・AuditLogRepository への到達は監査ログ・未提出者抽出という業務由来のため残す）、
    //   TicketExpiryBatchService.expireTickets は @Transactional を外したため 5、sendExpiryNotifications は
    //   通知を呼ばなくなったため 5。追加 0・削除 22（解消済みの main 側4行は残していない）。
    // CMP-261012-0313: main の 7163 から SkillMatrixService を主語とする 2 行が解消し 7161（ストア実数と一致）。
    // CMP-260925-0905: ConfirmableNotificationReminderBatchService#processAlertIfNeeded の@Transactional解消で1行減。7158→7157。
    // Issue #2997 G7-a: 最新 main の 7157 -> 7145（-12）。DigestAsyncExecutor と TeamSlotNoteNotifyListener が @Transactional を外した（各 6 行、追加 0・削除 12）。
    // CMP-261015-1152: 共通セッション発行へ統合し旧AuthWebAuthnService.issueTokenPairを削除。全Arch走査で旧入口1行のみ消滅（追加0）、7145 -> 7144。
    // CMP-261016-0950: MemberCardServiceのclassTX除去でprivate3入口×2repoのみ分類対象外。
    // 旧public read6本は明示readOnlyを維持し、越境根治による減少とは扱わない。
    // Issue #3892: deleteOrganization の InviteTokenRepository 推移到達解消でさらに1行減（追加0）。
    // Issue #2997 G3: 最新 main の 7137 -> 7115（-22）。EmergencyClosureService#sendClosure（通知系 5 行。UserRepository への到達は残る）、
    //   ReservationReminderDispatchBatchService（dispatchDueReminders 5・sendReminder 5・resolveLocale 1 の計 11 行）、
    //   ReservationWaitlistService#notifySlotReopened（5 行）が通知を業務TXで呼ばなくなった（追加 0・削除 22）。
    // Issue #2997 G5(survey / role): 付随通知を業務TXから切り離し 最新 main の 7115 -> 7099（-16）。
    //   SurveyRemindService.remind は UserRepository と通知系3の 4、SurveyService.extendDeadline は 4、
    //   OwnershipTransferOfferService.createOffer は 4、declineOffer は 4 が、通知を業務TX内で呼ばなくなったため解消
    //   （追加 0・削除 16。Organization / Role / UserRole への到達は母集団解決・認可という業務由来のため残る）。
    //   G3 を取り込んだ最新 main 上で archUnitTest（--tests 絞込みなし）を実行して実測した値。
    // CMP-261021-2157 L1-G0: 単一interface実装・合成TXの全体再解析で新規226行を検出。既存行の消失0。
    // 計画§5.2のL1-F完了前特例により7099 -> 7325（追加226・削除0、他ストア不変更）。
    private static final int EXPECTED_LINES_CROSS_DOMAIN_TX_D3T = 7325;

    /**
     * {@code UuidV7Entity} 継承ストア（D-2b）の期待行数。
     * 更新手順は {@link #EXPECTED_LINES_AUTHZ_WAVE4} と同様（対象ファイル:
     * {@code 2c0ba995-682e-4f80-a5a5-f68c835b720d}）。
     *
     * <p>F20.3（2026-07-22）: {@code billing.beta.BetaPerkCriteriaEntity}（付与条件マスタ）を 1 件追加し
     * 564 → 565。マスタ例外（全テナント共通・複合自然キー {@code (beta_phase, grant_kind)}・独立発番不要）で
     * CLAUDE.md 原則 #6 の明記された例外に該当し、設計是認済み（設計書 F20.3 01 §0/§2）。違反隠蔽ではなく
     * 設計是認例外の正規登録（{@code village.VillageFestivalLivePostEntity} と同型）。</p>
     *
     * <p>CMP-260901-1538 柱③-A 検分第3巡（2026-09-05）: {@code common.duplicatename.DuplicateNameLockEntity}
     * （同名確認フロー用の行ロック専用テーブル）を 1 件追加し 565 → 566。マスタ例外に準じる
     * （テナント・ユーザーごとに行が増える通常のドメインテーブルではなく、正規化名の種類数だけ
     * 存在するロック専用の恒久データ。シャーディング時は全シャードへ同じ行をコピーする運用が自然で、
     * 原則 #6 の意図＝各ノード独立発番に該当しない）。実データを持たず、
     * {@code DuplicateNameGuardServiceImpl} がネイティブ SQL で直接ロックを取得するために存在する
     * （{@code docs/architecture/domain_db_design_principles.md} 参照）。違反隠蔽ではなく
     * 設計是認例外の正規登録。</p>
     *
     * <p>Billing Center PR6a（2026-09-12）: {@code billing.ActiveBillingContractOperationPointerEntity}
     * （1契約につき進行中の操作 Saga を高々1件に限る lease 表）を 1 件追加し 566 → 567。
     * <b>該当する例外区分</b>: {@code docs/architecture/domain_db_design_principles.md} 原則 6 の
     * 「1:1 従属表（主キーが親の UUIDv7 そのもの）」。主キーは {@code billing_contracts.id} そのもの
     * （{@code PRIMARY KEY (contract_id)}）で、DDL に {@code id} 列が存在しない。原則 6 の意図は
     * <b>将来シャーディングしたときに各ノードが独立して主キーを発番できること</b>であり、本表の主キーは
     * 親が発番した UUIDv7 をそのまま用いるため、その意図は既に完全に満たされている（BIGINT
     * AUTO_INCREMENT のような中央発番はどこにも現れない）。むしろ代理キーを足すと「1契約1 lease」を
     * 別途 UNIQUE 制約で守る必要が生じ、排他の不変条件の担保が弱くなる。DDL は V196 で確定済みであり
     * 新規 migration での作り直しは行わない。違反隠蔽ではなく設計是認例外の正規登録。</p>
     *
     * <p>CMP-019 Wave7: {@code publicview.PublicPostCommentEntity} は既存 DDL の主キーが
     * {@code CHAR(36)} であり、Hibernate の UUID バイナリバインドでは保存できない。
     * 既存データを保つため {@code UuidV7CharEntity} に切り替え、567 → 568。
     * UUIDv7 の採番規約は維持する。</p>
     *
     * <p>ScheduleMediaUploadEntity が {@code UuidV7Entity} を継承済みとなり、凍結ストアから解消行 1 件が
     * 自動で縮退したため 568 → 567（PR #3387 の main 追従で反映）。</p>
     */
    // RanchCollectibleCatalogEntity は承認済み置物の自然キーを主キーとする設計是認例外。
    // 凍結ストアへの当該1行追加を正確に追随し、新規 Entity の検出規則は維持する。
    // V245のid=1固定管理行は独立発番を持たないsingleton設計是認例外。追加は当該1型だけ。
    private static final int EXPECTED_LINES_UUID_V7_D2B = 569;

    /**
     * 越境 Repository 依存禁止ストア（D-5）の期待行数。
     * 更新手順は {@link #EXPECTED_LINES_AUTHZ_WAVE4} と同様（対象ファイル:
     * {@code 427c445d-37ce-4d6e-b095-a1733efe209f}）。
     *
     * <p>D-5 導入（2026-07-24）: D-3 の {@code @Transactional} 前提を外した一般化ルール
     * （{@link CrossDomainRepositoryDependencyArchTest}）の初期凍結。既存負債の台帳であり、
     * 新規の越境 Repository 依存のみを fail させる。返済（chip-away）で行数が減った場合のみ
     * この定数を実測値へ更新する。</p>
     *
     * <p>2026-08-04 更新（2025→2022）: 通知 fan-out Wave-1 で
     * {@code ShiftPublishedNotificationListener}（shift ドメイン）の {@code UserRoleRepository}（role ドメイン）
     * 越境依存を耐久ジョブ enqueue への載せ替えで解消し、当該 3 行が正当に返済されたため実測値へ追随。</p>
     *
     * <p>2026-08-15 更新（2022→2013）: CMP-042 / Issue #2787（アンケートの対象人数スナップショット）で、
     * survey ドメインの 4 クラス（{@code SurveyService} / {@code SurveyResultService} /
     * {@code SurveyRemindService} / {@code SurveyPublishNotificationListener}）に重複していた
     * {@code UserRoleRepository}（role ドメイン）越境依存を、母集団解決の唯一の窓口
     * {@code SurveyUniverseResolver} 1 クラスへ集約した。13 行が消え 4 行が増えて差引 9 行の返済。
     * 越境依存そのものは残るが、母集団の定義を 1 箇所に閉じたことで返済対象が 1 クラスに縮んだ。</p>
     *
     * <p>2026-08-27 更新（2013→1972）: origin/main とのマージ（CMP-042 / #2787 復活作業）で、
     * このブランチの分岐後に main 側で解消された D-5 越境依存が chip-away（FreezingArchRule の
     * 既定挙動・解消済み違反の自動削除）で反映された。フルビルド（{@code ./gradlew build}、
     * {@code --tests} 絞り込みなし）で凍結ストアを実際に生成し直して実測した値。
     * このマージ作業で {@code SurveyUniverseResolver}（survey ドメイン）の
     * {@code UserRoleRepository}（role ドメイン）依存 4 行を新規の許容違反として凍結ストアへ
     * 追記した（母集団解決の唯一の窓口という設計意図があり、意図的に凍結許容する）。</p>
     *
     * <p>2026-09-19 更新（1955→1947）: D-5 の次ロットで
     * {@code TeamRegionNormalizer} が matching 所有の Repository を直接参照する8違反を、
     * {@code RegionMasterLookupService} の読取窓口へ置換したため。</p>
     *
     * <p>2026-09-08 更新（1972→1967）: 柱③-B PR-3（CMP-260901-1538）で
     * {@code WithdrawalStripeHandler}（gdpr ドメイン）がスタブのまま直接 DI していた
     * {@code StripeCustomerRepository} 3 行・{@code TeamSubscriptionRepository} 2 行の計 5 行を返済した。
     * 退会時の決済連携を実装するにあたり、payment ドメインへは
     * {@code MembershipSubscriptionService} 経由（Service 経由・CLAUDE.md のモジュラーモノリス原則）で
     * のみ触れる形に是正し、Repository への直接依存を撤去したため。
     * {@code TeamSubscriptionEntity} は実際の継続課金を担っていない旧テーブルのガワであり、参照ごと廃止した。</p>
     * <p>正式1e8の全量解析と原因検分で確認した旧原因73件の削減（1938→1865）。</p>
     */
    // CMP-261012-0313: SkillMatrixService がマトリクスの行を role の UserRoleRepository（UserRoleEntity）から引くのをやめ、
    //   在籍メンバーの userId を tx の外（SkillMatrixController → AccessControlService#listActiveRegularMemberIds）で
    //   解決して渡す形にしたため、SkillMatrixService を主語とする行がすべて解消（追加 0・削除 4）。
    // CMP-261017-0549: Collector の未使用 AuditLogRepository 依存（field・ctor）2 件を解消。
    // Issue #3892: OrganizationService の InviteTokenRepository 直接依存解消で3行減（追加0）。
    // 共通base 1858から独立した2件と3件を両方除去し、1853を維持する。
    // CMP-261012-0315: TeamFriendsService が TeamRepository を TeamService に置き換え、TeamRepository への依存行が3件解消（追加 0・削除 3）。1853 -> 1850。
    private static final int EXPECTED_LINES_CROSS_DOMAIN_REPO_D5 = 1850;

    /**
     * ServiceAPIの正本行数。更新は実削減の原因検分と同一コミットに限る。
     * <p>正式1e8の全量解析と原因検分で旧原因2件の削減を確認（607→605）。</p>
     *
     * <p>学校出欠の認可（PR #3598）: {@code AttendanceLocationService.getTimeline} の戻り値を Entity から
     * {@code LocationChangeResponse}（DTO）へ替えたため 1 行が解消（605→604）。{@code recordLocationChange} は
     * 戻り値が Entity のままなので残す。</p>
     */
    // CMP-260820-1018: Proxy 一覧を Page<ProxyInputConsentResponse> に変更し、公開APIのEntity露出1件を解消。
    // Issue #2997 recruitment(G2): MarketFriendTargetService#distributeFriendListing の Entity 露出が消え 603→602。
    // CMP-260925-0905: ConfirmableNotificationReminderBatchService の processAlertIfNeeded / processReminders 削除で2行減。602→600。
    private static final int EXPECTED_LINES_SERVICE_API = 600;

```

## 2026-10-22 L1-F初回記録移行の承認補正

CMP-261021-2213 / PR #4045。ユーザーの「許可。進めて」により、初回だけD-1上限2037→2156（+119）、D-3上限1292→1325（+33）、D-5上限1850→1876（+26）へ補正した。延べ178件は旧文言群内の未記録依存であり、返済ではない。削減0・新class-pair0、判定/除外不変、他4store・UUID・stored.rules・他4上限は不変。旧prefix頻度Mapの全72増分群、原本SHA、根因、CI原本は [初回移行証拠](../evidence/CMP-261021-2213-l1-f-recording-migration.md) に記録する。上の旧履歴原文は省略・変更せず維持する。この補正は今後の無断baseline追加を認めない。

## 2026-10-23 main統合時のR1返済履歴

main の PR #4023（`bdc5379ed38c2a8920f87c886da58ad2cc39da9a`）から、以下の履歴を内容を省略せず引き継ぐ。移設済みの旧履歴原文は変更しない。

```java
    // CMP-261021-0021 R1: AI依頼をcommit後イベントへ分離し既3行を解消（追加0・7325 -> 7322）。
```

D-3Tストアの追加0・削除3と上限7322を引き継ぐ。L1-Fの初回補正（D-1/D-3/D-5）は維持する。

## 2026-10-24 main PR4070のgetSlug追加1件に対する限定承認

PR #4070（`28d99fcd06d61810c198ead78f830512d536fb29`）で `ScopeWidgetSummaryService.buildLatestBlogPosts` に追加された `BlogPostEntity.getSlug()` の1依存だけを、初回承認178件とは別の新規依存として許容することをユーザーが「承認」と明示した。この限定承認に基づきD-1ストアに当該descriptionをoccurrence=1で1行追加し、D-1上限2156→2157とする。既存prefix群の頻度は6→7で、新class-pairは追加しない。他のbaseline・上限・タグ・判定・除外・実行時間制限は変更しない。この承認は当該getSlug依存1件に限り、以後の無断baseline追加を認めない。

## 2026-10-25 L1-A移設由来の限定同期

CMP-261022-0914 / PR #4049。L1-A再開時のユーザー裁可（移設由来の実測追加に限り、旧全キー・多重度を維持してストア・対応上限・履歴を同期）に基づく。全量Backend CI [run 40194647331](https://github.com/kenta-0420/mannschaft/actions/runs/40194647331)、測定HEAD `a9676a432eadf0cea7063d8292b45958c8d9f4ba` のowner解析XML本文から、D-3はshard2の21件（1325→1346）、D-3Tはshard1の30件（7322→7352）、D-5はshard4の21件（1876→1897）を採取した。各suiteは1case・1failure・error/skip 0で、ヘッダ件数と本文の追加行数は一致する。追加はすべて `role.service.DefaultAccessControlService` の移設由来であり、返済とは扱わない。

旧全キー・occurrenceを含む多重度は全件保持し、削減0。各ownerの解析後8ストア原本は測定前と全行一致し、候補への追加以外の4ストア・UUID・`stored.rules`・他4上限・判定・除外は変更しない。PR #4023の既返済3件とD-3T基準7322を維持する。原本ZIPのdigest・XML・8ストア・追加候補・照合結果は測定用Tempに保存した。Non-JSTジョブの失敗も同じ3番人の21/30/21件であり、通常のtimezone試験には未到達。測定runと同期後HEADの全量CI最終greenは未確定で、未完了・未実行を合格扱いしない。

## 2026-11-04 CMP-261103-1225 N+1解消に伴うコンストラクタ署名の付け替え（要オーナー裁可）

CMP-261103-1225 / #4270 P1-B。ダッシュボード・チャットの N+1 解消では、一括取得を他ドメインの照会 Service（`ChatMemberBatchQueryService`・`BulletinUnreadQueryService`・`ScheduleScopeQueryService`・`PermissionScopeQueryService`）経由にした。その結果、次の 4 クラスでコンストラクタ引数が変わった: `AdminBusinessAlertService`・`DashboardController`・`ChatHubService`・`ScopeWidgetSummaryService`。D-5/D-3 の既存行は `Constructor <…<init>(引数列)> has parameter of type <X>` の形でコンストラクタ署名全体をキーに含むため、依存先 Repository は変わらなくても、署名が変わっただけで新規違反として扱われる。

ストアは手作業で同期した（`archUnitTest` の失敗本文を正規化キー「クラス＋依存先＋コンストラクタ署名を伏せたもの」で旧行と突き合わせた）。
- D-5（427c445d）: 付け替え 18、削除 6（1892→1886）。削除は、コンストラクタ引数から外れた依存（`DashboardController` の `BulletinThreadRepository`・`BulletinReadStatusRepository`・`OrganizationRepository`、`ScopeWidgetSummaryService` の `ChatChannelMemberRepository`・`BulletinReadStatusRepository`、`AdminBusinessAlertService` の `ChatChannelMemberRepository`）。
- D-3（f14374b1）: 付け替え 7、削除 1（1341→1340）。
- 新しい依存先の追加は 0。D-1・D-3T・D-1 API 境界・上限定数・UUID・`stored.rules` は変更していない。D-3T は、新しい private 入口を作らないように実装を直して違反 0 にした。

PR の検分でオーナーの裁可を得ること。裁可が無い場合は、本節とストア差分を取り下げる。

## 2026-11-05 CMP-261105-0755 L-SHIME 週次締め

[限定裁可・対象宣言](https://github.com/kenta-0420/mannschaft/issues/4022#issuecomment-6646486176)に基づき、10月29日以降の追加・顕在化記録を今回に限り受け入れる。将来の追加を承認するものではない。

- 先行8件: PR #4277 の `VillageFeedService` grouping getter 7 call occurrence と、PR #4280 の `ProjectService.listProjects` から既存の method-reference 経路が顕在化した D-3T 1件。前者は旧10行のメソッド移動と区別し、後者を新しい業務関係と断定しない。
- 後続2件: PR #4294 の `OrganizationMembershipService.getAllMembers` から `RoleEntity.getId()` と `UserRoleEntity.getTeamId()` への新規getter呼出。上記8件とは別に裁可された。

固定親 `bb9e81532ee8b6b24445dd50332a8e909110ef23` の全7 storeは AUTHZ 0、D-1 2153、D-2b 569、D-3 1335、D-3T 7352、D-5 1881、ServiceAPI 600。登録・重複・Java自然順を集計し、上限を D-1 2157→2153、D-3 1346→1335、D-3T 7353→7352、D-5 1897→1881（計32）に下げる。store本体・判定は変更しない。

10月29日以降、PR #4247 は直接Repository依存を D-1 7・D-3 5・D-5 5行返済した（D-3T 4行はService経由に残る）。PR #4277 は D-3 3・D-5 3・D-3T 1行を返済し、D-3/D-5/D-3T各4行はメソッド署名の置換。D-1の旧10→新17は旧10の移動と上記getter 7件である。PR #4280 は既存経路のD-3T 1件顕在化と上限7352→7353を行い、今回実測7352へ戻す。

PR #4288 の固定親blobでの D-5 1889→1883・D-3 1338→1337 は、前節およびPR本文の1892→1886・1341→1340と異なる。固定blob値を採る。constructor occurrence 7行（D-5 6・D-3 1）の実減と署名置換25行（D-5 18・D-3 7）を区別する。同じRepositoryに対するField/Method行は残り、class-pairの全解消を意味しない。

PR #4294 は D-1 の旧7行を新3行へ、D-3/D-5の旧9行を新7行へ置換した。D-1はUserEntity getter 4行とTeamEntity.getIdの第2 occurrence 1行の消失、RoleEntity.getNameの参照2→呼出1への統合、新getter 2件。D-3/D-5は各々findById各2→findAllById各1などの一括呼出への置換で、call occurrence減少は越境先の全解消を意味しない。PR本文のD-3 1338→1336・D-5 1889→1887は#4288先行前のsnapshotであり、固定blob比較は1337→1335・1883→1881。詳細と再生成原本の範囲は [締め証拠](../evidence/CMP-261105-0755/summary.md) に記す。

## 2026-11-08 CMP-261108-2000 L-SHIME 早期締め

[対象宣言](https://github.com/kenta-0420/mannschaft/issues/4022#issuecomment-6720882910)に基づき、前回締めmain `2557ef2a314076683df993376a8f4d0e4ac6da1f` から登録採用main `a91bc4ccf063a615a54b7e4cf178d03dafc7ce61` までの全7storeを照合した。前回11月5日から週次期限前の締めであり、計画§7.4の週1回以上の監査と全出口を維持する。

ストア変更は PR #4394（`bce74a785016f24da1a2097b0be49b24ce90759a`）の削除58行のみで、追加・置換は0。原因 PR #4371（`c65748ecfcbcaa07a6c8dfaa522400f09e042a5f`）で `InviteService` の承諾・辞退・配置・監査の旧入口と他ドメインRepository注入が撤去され、D-1 7行、D-3 15行、D-3T 21行、D-5 15行が消えた。削除行原文と原因対応は[照合証拠](../evidence/CMP-261108-2000/store-audit.json)に保持する。

上限を D-1 2153→2146、D-3 1335→1320、D-3T 7352→7331、D-5 1881→1866へ下げる。他3値は AUTHZ 0・D-2b 569・ServiceAPI 600のまま、全7上限がmain実測と一致する。store本体、判定・除外・タグ・UUID・`stored.rules` は変更しない。既存L0-Cの前後集計は両方exit0で、[親Issueの推移報告](https://github.com/kenta-0420/mannschaft/issues/4022#issuecomment-6720913549)の全非0差分はroleのみ、合計13890→13832（-58）。

移設先の `InviteAcceptanceFacade` と `InviteFolderPlacementService` はトランザクションを持たず、`InviteAcceptanceWriter` はrole内Repositoryを扱う。`MembershipGrantService` のrole/membership越境や、別の旧入口由来の残存記録は保持されている。58行の記録減少をrole全域の負債0、class-pair全解消、既知後続課題CMP-261107-1832/1833の解消と扱わない。

weightsは適格成功nightly `42416993329`（`bf427ea138eaa9e2ff31b85d469f19137fbea51a`、attempt1）の実測3181件から削除済み旧FQCN1件を除き、現存未計測2件の歴史値を維持した3182件とする。全keyの由来と現source分類、既存generatorの無改変再検証とcompiled全4profile/Integrity/全CIの検証範囲は[締め証拠](../evidence/CMP-261108-2000/summary.md)に分離する。failed/partial入力は使わず、85分内完走をこの更新だけで保証しない。親CMPとL5-Iの完了ではない。

## 2026-11-10 CMP-261030-0648 slug 解決用 TeamService の注入に伴うコンストラクタ署名の付け替え（マスター限定承認）

CMP-261030-0648。管理者向け予約通知・問い合わせ通知・業務アラートの遷移先を数値のチーム ID から slug にするため、次の 3 クラスのコンストラクタ末尾に `com.mannschaft.app.team.service.TeamService` を加えた: `ReservationAdminNotificationEventListener`・`InquiryChatEventListener`・`AdminBusinessAlertService`。D-5/D-3 の既存行はコンストラクタ署名全体をキーに含むため、依存先 Repository は変わらなくても署名が変わった行は新規違反として扱われる（2026-11-04 節と同じ型）。

マスターの限定承認（2026-11-10）: 範囲は D-5 の 6 行と D-3 の 4 行の署名の付け替えだけ。件数は変えず、新しいクラス対は 0、refreeze はしない。

| ストア | 行（origin/main 時点） | クラス | 依存先 Repository | 変更 |
|---|---|---|---|---|
| D-5（427c445d） | 66 | AdminBusinessAlertService | chat.repository.ChatChannelRepository | 署名末尾に TeamService を追加 |
| D-5（427c445d） | 69 | AdminBusinessAlertService | reservation.repository.ReservationRepository | 同上 |
| D-5（427c445d） | 73 | AdminBusinessAlertService | role.repository.UserRoleRepository | 同上 |
| D-5（427c445d） | 79 | AdminBusinessAlertService | team.repository.TeamRepository | 同上 |
| D-5（427c445d） | 286 | InquiryChatEventListener | role.repository.UserRoleRepository | 同上 |
| D-5（427c445d） | 1317 | ReservationAdminNotificationEventListener | role.repository.UserRoleRepository | 同上 |
| D-3（f14374b1） | 47 | AdminBusinessAlertService | chat.repository.ChatChannelRepository | 同上 |
| D-3（f14374b1） | 50 | AdminBusinessAlertService | reservation.repository.ReservationRepository | 同上 |
| D-3（f14374b1） | 54 | AdminBusinessAlertService | role.repository.UserRoleRepository | 同上 |
| D-3（f14374b1） | 60 | AdminBusinessAlertService | team.repository.TeamRepository | 同上 |

旧署名の末尾 `…, java.time.Clock)`・`…, com.mannschaft.app.common.i18n.UserLocaleCache)`・`…, org.springframework.context.MessageSource)` を、それぞれ `…, <同じ型>, com.mannschaft.app.team.service.TeamService)` に置き換えた。行の位置・自然順・occurrence は変わらない。

- 置き換え 10 行（D-5 6・D-3 4）。追加 0・削除 0。D-5 1866 行・D-3 1320 行のまま。
- D-1・D-2b・D-3T・D-1 API 境界・Wave4・`stored.rules`・UUID・上限定数（`ArchUnitFreezeStoreIntegrityTest`）は変更していない。
- D-3T: `AdminBusinessAlertService` では `getSlugsByIds` を `buildSummary` の中から直接呼び、新しい private ヘルパやラムダを作らなかった。`buildSummary` → `TeamRepository` の到達は既存行のままで、D-3T の新しい行は 0。
- ローカルの絞り込み無し `archUnitTest` は、既存の古い行（例: D-5 :63-65・:76-77、D-3 :44-46・:57-58）を自動で消してストアを書き戻す。これらは本変更の範囲外なので元に戻し、diff を上記 10 行の置き換えだけにした。
- 凍結ストアを触る open PR #3655・#4308 と並行マージしない。

## 2026-11-27 CMP-261124-0159 PR-D0 D-3T の認可境界（共通の門）と、移行で消える行の扱い（殿の裁定）

CMP-261124-0159 の第1波では、各ドメインの読み取り経路を F00 §20.3 の共通の門 `com.mannschaft.app.common.ScopeContentAccessGate` へ移す。D-3T（`CrossDomainTransactionalTransitiveArchTest`）は `@Transactional` 入口から呼び出しを BFS で辿り、common の中継も通り抜け、interface の単一実装へも展開するため、門を呼ぶと 門 → `AccessControlService.isRegularMemberOrAbove` → `DefaultAccessControlService` → `UserRoleRepository` / `RoleRepository` / `MembershipRepository` へ届く扱いになる。PR-D2（#4963）ではこれで新規違反が 73 件出た。第1波の約 30 本すべてに同じことが起きる。

殿の裁定: 案 (B) を門の 1 クラスに限って採る。

- 門は、ドメインがドメインの外の認可を問い合わせる正規の経路（Service 経由）であり、読み取り専用の認可ポートである。D-3T の趣旨は書き込みの整合性が他ドメインの Repository に広がらないことで、その趣旨に反しない。
- 採らない案: (D) 凍結ストアへ約千件を足す（負債が増え、約 30 本の PR が同じストアを触って直列マージになる）。(A) 門を native SQL に寄せる（精査 M-2「判定器を二つ作らない」に反する）。

実装（PR-D0）:

- D-3T は `AUTHORIZATION_BOUNDARIES`（門の完全修飾名 1 つだけ。ワイルドカード・パッケージ指定なし）への呼び出しで展開を止める。ほかの common の中継はこれまでどおり通り抜ける。メタテスト `CrossDomainTransactionalTransitiveGuardConditionTest` が「門では止まる（境界を外すと role / membership の Repository へ届くことも確かめる）」「ほかの common の中継は引き続き探索する」「境界は門の 1 クラスだけ」を固定する。
- 境界の前提条件として、新しい番人 `ScopeContentAccessGateReadOnlyArchTest` が、門の `@Transactional` は readOnly のみ・門から推移的に Repository の書き込み系（`save*` / `delete*` / `flush*` / `@Modifying`）や `EntityManager` / `Query#executeUpdate` / `JdbcTemplate` の書き込みへ到達しない・悲観ロック（`@Lock` / `FOR UPDATE` / `LockModeType.PESSIMISTIC_*`）を使わない、を強制する。自己検査は `ScopeContentAccessGateReadOnlyGuardConditionTest`。
- 本 PR の凍結ストアの変更: 本 PR では D-3T のストア（`296295dd-…`）と `EXPECTED_LINES_CROSS_DOMAIN_TX_D3T` を変更していない。現時点で門を呼ぶのは PR-01 の分だけで、境界によって消えうるのはその入口の行だけ（減る向きのみ。上限超過は起きない）。ローカルの絞り込み無し `archUnitTest` による実測は、計測時にマシンの `gradle-turnstile` ロックが他作業に約 5 時間占有されていたため未実施で、CI の診断原本で確かめる。

**返済として数えない**: 以後、各ドメインを門へ移す PR で、旧 `checkMembership` / `isMember` 経由で D-3T に載っていた行（入口 → `role.repository.*` / `membership.repository.*`）が chip-away で消える。これは越境の解消（負債の返済）ではなく、境界の定義による付け替えである。締めレーンは、これらの減少を返済件数に数えず、「門への移行による付け替え」として本節を参照して分類すること。門を経由しない越境（同じ入口から別の経路で他ドメインの Repository へ届くもの）は従来どおり残り、その解消だけが返済である。

## 2026-12-02 CMP-261124-0159 検分是正（非公開チーム）に伴う凍結ストアの付け替え（マスター承認済み（2026-12-02））

CMP-261124-0159 の検分是正（f44770d12d）で、確認通知の公開トークン確認 `ConfirmableNotificationConfirmService` に共通の門 `ScopeContentAccessGate` を注入し、公開コメントの対象判定 `PublicPostCommentService.validatePublicPost` に非公開チームの除外を足した。D-1・D-3・D-5 の既存行はコンストラクタ署名・呼び出し先メソッド名をキーに含むため、次の付け替えが要る（2026-11-04・2026-11-10 節と同じ型。追加 0・件数は増えない）。

- 確認通知: コンストラクタ末尾に `com.mannschaft.app.common.ScopeContentAccessGate` を加えた。D-5（427c445d）1 行・D-3（f14374b1）1 行（依存先は `auth.repository.UserRepository` のまま）の署名を置き換えた。宛先の users.id は新しい Entity 呼び出しを足さず、同ドメインの `getRecipientUserId()` で取り、D-1 の新規行は 0。
- 公開コメント: 記事の公開条件と「非公開チームの記事ではないこと」を cms 側の `BlogPostRepository.isPubliclyCommentable` 1 本に寄せた（論理削除済みの非公開チームを再公開しないよう、既存の `findPublicPostsByAuthorId` と同じ teams 直接参照の SQL 断片で判定）。`findById` と `BlogPostEntity` の getter 3 つ（getStatus・getVisibility・isPublicVisible）の呼び出しは消えた。D-5 1 行・D-3 1 行は `findById` から `isPubliclyCommentable` への置き換え（依存先 `cms.repository.BlogPostRepository` は同じ）、D-1（584c3a46）の `BlogPostEntity` 3 行は削除（-3）。コンストラクタは変えない。
- 合計: 置き換え 4 行（D-5 2・D-3 2）、削除 3 行（D-1）、追加 0。上限定数は変更しない（実測が下回るだけ）。D-3T・D-2b・`stored.rules`・UUID は変更していない。
- ローカルの絞り込み無し `archUnitTest` は、既存の古い D-3T 行 54 行を自動で消してストアを書き戻す。本変更の範囲外なので元に戻し、diff を上記だけにした。

## CMP-261126-2258（下書きは作成者と管理権限者のみ）による凍結ストアの変更（コンストラクタ署名の付け替えは要オーナー裁可）

下書きの可視性判定（作成者でもスコープ管理権限者でもない閲覧者には不在扱い）の追加に伴う凍結ストアの変更。新しい越境（クラス対）は 0、D-3T・D-2b・Wave4 のストアと `stored.rules`・上限定数は変更していない。

**構造の是正（D-3T・D-5 の新規違反をストアに載せずに解消）**
- D-3T: 下書きを見せる管理権限の照会（`isAdminOrAbove` / `hasAdminOrPermissionInScope` / `findAdminOrAboveScopeIds`）を、アンケート・回覧板・掲示板・お知らせ化の読み取りの `@Transactional` 入口から `AccessControlService` で直接呼ぶと、入口が role ドメインの Repository へ推移的に届く（CI で 104〜115 件）。照会を共通の門 `ScopeContentAccessGate`（越境読み取り専用の認可境界。`ScopeContentAccessGateReadOnlyArchTest` が読み取り専用を保証）へ同一判定の委譲メソッド（`isScopeAdminOrAbove` / `hasScopeAdminOrPermission` / `findScopeAdminOrAboveScopeIds`）として置き、`SurveyDraftVisibility` / `CirculationDraftVisibility` / `BulletinSurveyDraftGate` はここを経由する。コンストラクタ署名が凍結されている `SurveyResultService` / `SurveyResponseService` は注入済みの `SurveyService` から門を受け取る。回覧板の読取 ACL（監査ログを書く可視性基盤）は新設の private 補助に入れず各入口に置く（補助が監査ログの Repository へ届く新しい入口にならないように）。
- D-5: ダッシュボード（`DashboardService` / `ScopeWidgetSummaryService`）は掲示板スレッドの一覧・未読集計を bulletin の Repository から直接引かず、bulletin ドメインの照会 Service `BulletinUnreadQueryService`（`findVisibleThreadIds` / `findVisibleRecentThreads`。Entity を返さない要約 record）経由にした。下書きの判定も bulletin 側に閉じる。

**ストアの変更（main 比）**
- D-5（`427c445d-…`）: 削除 8（`DashboardService` / `ScopeWidgetSummaryService` → `BulletinThreadRepository` のコンストラクタ・フィールド・メソッド各行。返済）。コンストラクタ署名の付け替え 20（依存先 Repository は不変。`DashboardService` 8・`ScopeWidgetSummaryService` 4 は上記の注入差し替え、`AnnouncementSourceResolver` 6 は門の注入、`CirculationService` 1・`CirculationStampService` 1 は門の注入による）。`AnnouncementSourceResolver` のメソッド署名の付け替え 2（`resolveSurvey` / `resolveCirculationDocument` に依頼者 ID を追加）。
- D-3（`f14374b1-…`）: コンストラクタ署名の付け替え 2（`CirculationService` → `UserRepository`、`CirculationStampService` → `ProxyInputRecordRepository`。門の注入による）。
- D-1（`584c3a46-…`）: 削除 10（`DashboardService` 4・`ScopeWidgetSummaryService` 6 の `BulletinThreadEntity` 参照。返済）。`AnnouncementSourceResolver` のメソッド署名の付け替え 14（上記 2 メソッドの引数追加。同じ越境の言い換え）。
- D-1 サービス API 境界（`93124b52-…`）: 削除 1（`CirculationService.findDocumentById(Long)`（Entity を返す公開メソッド）を、Entity を返さない `resolveDocumentScope(Long, Long)` に置き換えた。返済）。
- 付け替えはいずれも行数・依存先が不変（2026-11-04 節・2026-11-10 節と同じ型）。PR の検分でオーナーの裁可を得ること。裁可が無い場合は、コンストラクタへの門の注入をやめる代替（呼び出し側で判定して真偽値を渡す等）へ差し戻す。

## 2026-12-04 CMP-261202-1047 ブログ一覧のメソッド署名の付け替え（ユーザー裁可）

CMP-261202-1047（ブログ記事の非公開状態 UNPUBLISHED）。チーム・組織のブログ一覧で、スコープの ADMIN/DEPUTY にだけ非公開記事を含めるため、`BlogPostService.listByTeam` と `listByOrganization` の引数末尾に `boolean viewerManagesScope` を加えた。管理権限の判定はトランザクションの外（`BlogScopeAccessGuard.isScopeManager`）で行い、真偽値だけを渡す（トランザクション内から `RoleRepository` 等へ新しく届く呼び出しは作らない）。D-3T の既存行は `@Transactional` の入口メソッドの署名全体をキーに含むため、依存先が変わらなくても署名が変わっただけで新規違反として扱われる。

ユーザー裁可（2026-12-04）: 範囲は D-3T の 10 行の署名の付け替えだけ。件数は変えず、新しい依存先・クラス対は 0、refreeze はしない。

| ストア | 行（origin/main 時点） | 入口 | 依存先 Repository | 変更 |
|---|---|---|---|---|
| D-3T（296295dd） | 1231〜1235 | `BlogPostService.listByOrganization(String, Pageable)` | organization・payment（3）・role の各 Repository | 署名末尾に `boolean` を追加 |
| D-3T（296295dd） | 1236〜1240 | `BlogPostService.listByTeam(String, Pageable)` | payment（3）・role・team の各 Repository | 同上 |

内部の `scanVisiblePage(Pageable, Long, Function)` は署名を変えていない（管理者に見せる条件は `Function` を実装する private record で渡す）。D-1・D-3・D-5・D-1 API 境界・上限定数・UUID・`stored.rules` は変更していない。

## 2026-12-18 CMP-261008-1704 FollowBatchService の境界追加・監査済み例外 2 件・コンストラクタ署名の付け替え（要オーナー裁可）

CMP-261008-1704（FOLLOWERS_ONLY の記事が誰にも見えない）PR-A。マスター御裁可（最終）1（2026-12-18）により、FOLLOWERS_ONLY の読取判定の SPI（IF）`com.mannschaft.app.common.visibility.FollowBatchService` を D-3T の読取側の認可境界 `AUTHORIZATION_BOUNDARIES` の 3 件目に加えた（呼出側 `AbstractContentVisibilityResolver` のフィールドの型が IF なので、実装クラスではなく IF を登録する）。唯一の実装 `com.mannschaft.app.social.visibility.FollowReadabilityQueryImpl` は `@Transactional` を持たない。前提条件として `ScopeContentAccessGateReadOnlyArchTest` に IF から唯一の実装を解決して推移的に検査する規則（`follow_batch_service_should_be_read_only`。実装 0 件・2 件以上は赤）を加え、既存の門 2 件を含めて推移先のメソッド・所属クラスの readOnly でない `@Transactional`（合成注釈を含む）も検出するよう拡張した（既存の門 2 件は拡張後も違反 0）。境界の追加による D-3T 凍結行の削除は 0（実装の新設と同時に境界にしたため、見かけの新規違反も 0）。

フォロー・ブロックの直列化（§2.3）のため、D-3T の監査済み例外 `AUDITED_CROSS_DOMAIN_TRANSACTIONS` に 2 件を加えた（Codex 検分で規則上可）。凍結ストアの新規行は 0。

- `FollowService.follow(String, Long, Long)` → `auth.repository.UserRepository`・`user.repository.UserBlockRepository`
- `UserBlockService.block(Long, Long)` → `auth.repository.UserRepository`・`social.repository.FollowRepository`（既存の凍結行 5 件 = chat・contact（2）・dashboard（2）はそのまま）

両 Service のコンストラクタに公開 Service（`FollowService` に `UserRowLockService`・`UserBlockQueryService`、`UserBlockService` に `UserRowLockService`・`FollowService`）を末尾に加えたため、D-5・D-3 の既存行のうちコンストラクタ署名をキーに含む行を付け替えた（2026-11-04・2026-11-10 節と同じ型。件数・依存先 Repository は不変、新しいクラス対は 0、refreeze はしない）。

| ストア | 対象 | 依存先 Repository | 付け替え行数 |
|---|---|---|---|
| D-5（427c445d） | `FollowService.<init>` | `auth.repository.UserRepository` | 1 |
| D-5（427c445d） | `UserBlockService.<init>` | auth（1）・chat（1）・contact（2） | 4 |
| D-3（f14374b1） | `FollowService.<init>` | `auth.repository.UserRepository` | 1 |
| D-3（f14374b1） | `UserBlockService.<init>` | auth（1）・chat（1）・contact（2） | 4 |

付け替えは PR の検分でオーナーの裁可を得ること。裁可が無い場合は差し戻し、コンストラクタを変えない代替設計を軍議に諮る（監査済み例外の鍵が `FollowService.follow`・`UserBlockService.block` なので、両入口が直接ロック・ブロック判定へ届く必要がある）。D-1・D-1 API 境界・D-3T・UUID・`stored.rules` は変更していない。

## 2026-12-18 CMP-261217-2355 陣 A4-7 T3a 管理用の権限グループ単件割当・解除の監査済み例外 2 件（オーナー裁可済み（2026-12-22））

管理用の単件割当・解除（`PATCH /api/v1/admin/permission-groups/{id}/assign|unassign/{userId}`）は、全件置換 `PermissionGroupService.assignUserPermissionGroups`（D-3T の凍結済み負債）に `List.of(id)`／`List.of()` を渡しており、ほかの割当が消えていた。変わる行だけを書く差分操作にするため、入口 `addUserPermissionGroup`・`removeUserPermissionGroup` を新設した。両入口は全件置換と同じ取引の型で、users 行のロック・在籍の読み取り・課金権限の監査だけが越境する。凍結ストアには足さず（新規行 0）、D-3T の監査済み例外 `AUDITED_CROSS_DOMAIN_TRANSACTIONS` に Repository 単位で 2 件を加えた。

- `PermissionGroupService.addUserPermissionGroup(Long, Long, Long, String, Long)`・`removeUserPermissionGroup(同)` → `auth.repository.UserRepository`（`UserRowLockService#lockAll`。一意制約の無い割当の重複防止と退会との直列化）・`membership.repository.MembershipRepository`（`AccessControlService` による在籍・実効ロールの読み取り）・`auth.repository.AuditLogRepository`（`BillingPermissionGroupGuard` の拒否・成功の監査）

書き込みは自ドメインの `user_permission_groups` だけ。到達先の集合は `PermissionGroupSingleAssignmentAuditedTxTest` が完全一致で固定し、全件置換の入口を免除していないことも確かめる。D-1・D-3・D-5・UUID・`stored.rules` と凍結ストアは変更していない。監査済み例外の追加は、到達先を 3 Repository に限ることを条件にオーナー裁可済み（2026-12-22）。

## 2026-12-22 CMP-261010-1128 サポーター承認の署名の付け替え（マスター裁可済み（2026-12-23））

CMP-261010-1128 PR-1（限定公開へのサポーター申請）。承認・一括承認が、Controller が取引の外で取ったスコープ絞りの申請者の投影（`ApplicantProjection`）を受け取るよう引数を 1 つ足した（陣立て書 §2.3。運営アカウントの判定に使った申請者と承認する申請者を同じにする）。到達する Repository は従来と同じ（`membershipService.join` 経由の `auth.repository.UserRepository`・`membership.repository.MembershipRepository`）で、D-3T の 4 行の署名だけを付け替えた。件数は変えず、新しい依存先・入口は 0、refreeze はしない。

| ストア | 入口 | 依存先 Repository | 変更 |
|---|---|---|---|
| D-3T（296295dd） | `SupporterService.approve(Long, String, Long)` | auth・membership の各 Repository（2） | 署名末尾に `ApplicantProjection` を追加 |
| D-3T（296295dd） | `SupporterService.bulkApprove(BulkApproveRequest, String, Long)` | 同上（2） | 同上 |

申請者の在籍の判定（一括でも 1 本）は membership の公開窓口 `MembershipService#findActiveRoleKinds`（値は `membership.dto.MembershipUserRoleKind` の record）で読み、Repository の射影 IF を supporter の取引から触らない。承認の共通手順（private）は membership に触れない手順 1〜4 だけに切り出し、入会は公開の 2 メソッドに置いた（クラス宣言の `@Transactional` で private メソッドも入口に数えられるため、共通手順が新しい入口の行を生まないようにした）。D-1・D-3・D-5・D-1 API 境界・UUID・`stored.rules` は変更していない。付け替えはマスター裁可済み（2026-12-23）。

## 2026-12-23 陣 A4-7 T1 モジュール上限の直列化とテンプレート適用の資格判定の監査済み例外 4 件（マスター裁可済み（2026-12-23））

モジュールの有効件数の上限（無料プラン 10）は「件数の数え → 保存」で守るので一意制約では守れず、管理者 2 人が同時に切替・適用すると 11 件目が入る。これを防ぐため、切替とテンプレート適用は、親のチーム行（組織行）を各ドメインの公開 port `team/service/TeamRowLockPort`・`organization/service/OrganizationRowLockPort` の `lockForModuleChange`（中身は既存の `findByIdForUpdate`）でロックしてから数えて保存する。port は REQUIRED で呼び出し側の取引に参加する（ドメインをまたぐ MANDATORY は D-3P-1 が禁じるので使わない）。テンプレート適用は、有料の候補があるとき `EntitlementQueryService#isEntitled` で資格を読み、無ければ `TMPL_004` で全体を拒否する。

D-3T の監査済み例外（`CrossDomainTransactionalTransitiveArchTest.MODULE_LIMIT_SERIALIZATION`）に次の 4 件を足した:

- `ModuleService.toggleTeamModule(Long, ToggleModuleRequest, Long)` → `team.repository.TeamRepository`（チーム行のロック）
- `ModuleService.applyTemplate(Long, Long, Long)` → `team.repository.TeamRepository`（チーム行のロック）・`organization.repository.OrganizationRepository`・`team.repository.TeamOrgMembershipRepository`（有料資格の読み取り。`toggleTeamModule` の凍結済みの到達と同じ）

書き込みは自ドメインの `team_enabled_modules` だけ。`toggleTeamModule` の資格判定の到達と `toggleOrganizationModule` → `OrganizationRepository` は従来の凍結のままで、免除していない。到達先は `ModuleLimitSerializationAuditedTxTest` が完全一致で固定し、`PermissionGroupSingleAssignmentAuditedTxTest` の監査済み例外の総数を 11 → 13 に移した。D-1・D-3・D-5・D-3P・UUID・`stored.rules` と凍結ストアは変更していない。

## 2026-12-24 管理画面の契約不一致の修正（管理者ダッシュボードのメンバー数）に伴う凍結行の付け替え（オーナー裁可済み（2026-12-24））

管理画面の契約不一致の修正で、`AdminDashboardService.countMembers(String, Long)` がチーム・組織ごとの `countByTeamId` / `countByOrganizationId` の代わりに、スコープ種別を引数に取る `UserRoleRepository.countMembersByScope(String, Long)` 1 本を呼ぶようになった。D-5・D-3 の既存行は呼び出し先のメソッド名をキーに含むため、依存先が変わらなくても付け替えが要る。

オーナー裁可（2026-12-24）: 範囲は下表の D-5・D-3 の行だけ。依存先 Repository は不変、新しいクラス対は 0、違反件数は各 1 減。refreeze はしない。

| ストア | 対象 | 依存先 Repository | 変更 | 行数 |
|---|---|---|---|---|
| D-5（427c445d） | `AdminDashboardService.countMembers` | `role.repository.UserRoleRepository` | 旧 2 行（`countByOrganizationId`・`countByTeamId`）→ 新 1 行（`countMembersByScope`） | 1639 → 1638 |
| D-3（f14374b1） | 同上 | 同上 | 同上 | 1141 → 1140 |

上限定数は規約（返済 PR では変えず、締めレーン L-SHIME が引き下げる）に従い変更しない（実測が上限を下回るだけ）。D-1・D-1 API 境界・D-3T・D-2b・UUID・`stored.rules` は変更していない。ローカルの絞り込み無し `archUnitTest` が自動で消す D-3T の行は範囲外なので元に戻した。

## 2026-12-25 CMP-261225-0240 予約管理の判定を取引の外へ出したことによる削除と署名の付け替え（要マスター裁可）

CMP-261225-0240 PR-2（予約管理を `MANAGE_RESERVATIONS` を持つ副管理者に絞る）。グループの取消と、メニュー一覧で無効メニューを含めるかの判定を、Controller が取引の外で予約管理の門（`ReservationManageAccessGate#canManage`）を評価して引数で渡す形にした（取引の中で役割を判定しない）。予約通知の宛先は `ScopeContentAccessGate#listActiveTeamAdminRecipients` で選ぶようにし、リスナーが `UserRoleRepository` を直接引かなくなった。

| ストア | 入口・クラス | 依存先 Repository | 変更 |
|---|---|---|---|
| D-3T（296295dd） | `ReservationGroupService.cancelGroup(Long, UUID, Long, String)` | `role.repository.RoleRepository`・`role.repository.UserRoleRepository`（2） | 削除（取引の中の管理者判定をなくした） |
| D-3T（296295dd） | 同上 | `auth.repository.AuditLogRepository`・`team.repository.TeamRepository`（2） | 署名末尾に `boolean`（予約を管理できるか）を足した付け替え。到達先は従来と同じ |
| D-3T（296295dd） | `ReservationMenuService.listMenus(Long, Long)` | `role.repository.RoleRepository`・`role.repository.UserRoleRepository`（2） | 削除（同上。新しい署名 `listMenus(Long, Long, boolean)` は他ドメインの Repository に到達しない） |
| D-5（427c445d） | `ReservationAdminNotificationEventListener` | `role.repository.UserRoleRepository`（4） | 削除（宛先の選定を共通の門へ寄せた） |

D-3T は 6 行削除・2 行追加（差し引き −4）、D-5 は 4 行削除。新しい依存先・入口は 0、refreeze はしない。D-1・D-3・D-1 API 境界・UUID・`stored.rules` は変更していない。`cancelGroup` の付け替え 2 行は従来から凍結されていた到達（監査ログ・チーム）のキー改名で、新規の違反ではない。付け替えはマスター裁可待ち。

### 追記（PR #6399 検分指摘 3: 業務アラートの予約の件数の対象を在籍で絞る）

`AdminBusinessAlertService` に、予約管理の門と同じ在籍条件でチーム群を絞るため `common.ScopeContentAccessGate`（越境読み取り専用の認可境界）を注入した。コンストラクタの引数が 1 つ増えたので、従来から凍結されていた同クラスのコンストラクタ由来の行が、署名の文字列だけ変わった。

| ストア | クラス | 依存先 Repository | 変更 |
|---|---|---|---|
| D-5（427c445d） | `AdminBusinessAlertService.<init>` | `chat.ChatChannelRepository`・`reservation.ReservationRepository`・`role.UserRoleRepository`・`team.TeamRepository`（4） | 署名に `ScopeContentAccessGate` を足した付け替え。依存先は従来と同じ |
| D-3（f14374b1） | 同上 | 同上（4） | 同上 |

D-5・D-3 とも 4 行の付け替えのみ（行数の増減 0）。新しい依存先・入口は 0、refreeze はしない。D-3T は変わらない（門は D-3T の認可境界で、展開はそこで止まる）。付け替えはマスター裁可待ち。

## 2026-12-27 CMP-261217-1436 募集管理の判定を取引の外へ出したことによる D-3T の削除（縮むだけ）

CMP-261217-1436 PR-1（募集の管理を「在籍中の ADMIN」か「`MANAGE_RECRUITMENTS` を持つ在籍中の DEPUTY_ADMIN」に揃える）。募集の作成・テンプレートからの作成・テンプレートの作成の認可を、tx 本体（`RecruitmentListingService#create` / `#createFromTemplate`、`RecruitmentTemplateService#create`）から外し、tx の外の `RecruitmentListingFacade` が募集管理の門（`RecruitmentManageAccessGate#canManage`）で行う形にした。tx 本体が役割の Repository に届かなくなったため、絞り込み無しの `archUnitTest` が次の D-3T の行を自動で消した。

| ストア | 入口 | 依存先 Repository | 変更 |
|---|---|---|---|
| D-3T（296295dd） | `RecruitmentListingService.create(...)` | `role.repository.RoleRepository`（1） | 削除（取引の中の管理者判定をなくした） |
| D-3T（296295dd） | `RecruitmentListingService.createFromTemplate(...)` | `role.repository.RoleRepository`（1） | 削除（同上） |
| D-3T（296295dd） | `PersonalMarketListingService.create(...)` | `role.repository.RoleRepository`（1） | 削除（`RecruitmentListingService#create` 経由の到達が消えた） |
| D-3T（296295dd） | `RecruitmentTemplateService.create(...)` | `role.repository.RoleRepository`・`role.repository.UserRoleRepository`（2） | 削除（同上） |

D-3T は 5 行削除・追加 0。新しい依存先・入口は 0、refreeze はしない。D-1・D-3・D-5・D-1 API 境界・UUID・`stored.rules` は変更していない。門は `AuthzTxFacadeRegistryArchTest` の認可クラスに登録し、tx 本体から届かないこと（R1）を確かめている。

## 2026-12-29 CMP-261229-0332 ダイジェストの生成・設定変更の認可を共通の門へ移したことによる削除と署名の付け替え（マスター裁可済み（2026-12-29））

非公開チームのロールだけの元管理者を拒否するため、`DigestGenerationService#generate`・`DigestConfigService#createOrUpdateConfig` / `#deleteConfig` の管理者判定を `common.ScopeContentAccessGate#isScopeAdminOrAboveWithoutExemption` に置き換え、`DigestGenerationService` に門を注入した。

| ストア | クラス・メソッド | 依存先 Repository | 変更 |
|---|---|---|---|
| D-3T（296295dd） | `DigestGenerationService.generate`・`DigestConfigService.createOrUpdateConfig`・`deleteConfig` | `role.repository.RoleRepository`・`role.repository.UserRoleRepository`（6） | 削除（門は D-3T の認可境界で、展開はそこで止まる。境界の定義による付け替えで返済ではない） |
| D-5（427c445d） | `DigestGenerationService.<init>` | `cms.BlogPostRepository`・`timeline.TimelinePostRepository`（2） | 署名に `ScopeContentAccessGate` を足した付け替え。依存先は従来と同じ |
| D-3（f14374b1） | 同上 | 同上（2） | 同上 |

D-3T は 6 行削除、D-5・D-3 は 2 行ずつの付け替え（行数の増減 0）。新しい依存先・入口は 0、refreeze はしない。付け替えは 2026-12-29 にマスター裁可済み（PR #6825 のコメントに記録）。

## 2026-12-29 CMP-261012-2337 第 8 ストアの新設（金銭系 Service の認可経由の番人。マスター御裁可済み（2026-12-29））

新しい番人 `MoneyServiceAuthzEntryArchTest`（β1 `[MONEY-ENTRY]`・γ `[MONEY-ORPHAN]`）の凍結ストア `51f34aa5-95b9-401b-a9fb-a3413dafa0ac` を新設した。ルール説明は `money service methods must not be callable without authorization (CMP-261012-2337)`、上限 `EXPECTED_LINES_MONEY_AUTHZ = 77`。

初回生成は陣立て書 第3.1版 AC-5 の 8 段階で行った。`archunit.properties` の `allowStoreCreation=true` はコミットしない一時変更として 1 回の `archUnitTest`（41 件・全成功）にだけ使い、`trap` で元に戻した（`git diff --quiet` で確認）。予期した失敗は後段の `archUnitFreezeStoreIntegrityTest` の 2 件（新しい UUID の未登録）だけだった。生成後、未追跡の新しいストアは 1 つだけで、`stored.rules` の変更は 1 行の追加とヘッダの時刻だけ、既存 7 ストアは `git diff --exit-code` でバイト単位で不変だった。

| 内訳 | 行数 | 説明 |
|---|---:|---|
| β1（EP が認可なしの金銭メソッドを局所の認可なしに直接呼ぶ） | 3 | `TeamPaymentRequestController#detail`・`RecruitmentListingController#estimateCancellationFee`・`RecruitmentNoShowController#resolveDispute`（裁可事項 6 で凍結） |
| β1 の帰属できない呼び出し | 0 | |
| γ（認可なし・本番の呼び出し元なし・起動注釈なし） | 74 | 呼び出し 0 が 56、同じクラスの中だけが 18。M-A 43・M-B 31。プリミティブ型の引数を含む行は 16 |
| **合計** | **77** | 偵察の見積もり 77 行（β1 3 ＋ γ 74）と一致 |

偵察の一覧（`out22.txt`）とは、凍結キーの単純名表示への射影で全件一致した（入れ子クラスの表記が `$` の binary name になる 4 件は表示の差で、同じメソッド）。既存 7 ストア・その上限・UUID は変更していない。

番人の走査の除外（マスター裁可済み 2026-12-29）: `MonthlyCloseCorrectionBoundaryArchTest` 試練15 と `ShiftBudgetClosePeriodArchTest` 試練133a・133b の凍結ストア走査から、第 8 ストア `51f34aa5-95b9-401b-a9fb-a3413dafa0ac` の 1 本だけを除外した（認可の入口の負債は、締めのクラスに凍結させないことを見張る境界の負債と種類が違うため。今後増えるストアは走査に入る）。

## 2026-12-31 CMP-261230-0622 アルバム詳細の公開範囲の判定を取引の中の `decide` に置き換えたことによる削除

ID を受ける入口の公開範囲の判定を、取引の中の `ContentVisibilityChecker#decide` にした。`ADMIN_ONLY` の拒否の監査は `decide` が拒否の時点で記録し、非同期の別取引なので業務の取引がロールバックしても残る。`PhotoAlbumService#getAlbum` は `assertCanView` を呼ばなくなり、番人 D-3T が辿る監査の Repository への依存が無くなった。

| ストア | クラス・メソッド | 依存先 Repository | 変更 |
|---|---|---|---|
| D-3T（296295dd） | `PhotoAlbumService.getAlbum` | `auth.repository.AuditLogRepository`（1） | 削除（違反の解消） |

追加・付け替えは 0、refreeze はしない。

## 2026-12-31 CMP-261230-1946 ゲートの強制解除・初期化に所属プロジェクトの照合を足したことによる署名の付け替え（マスター裁可済み（2026-12-31））

他のプロジェクトのマイルストーンのロックを操作できた欠陥の修正で、`MilestoneGateService` の 2 メソッドに `projectId` を足した。

| ストア | クラス・メソッド | 依存先 Repository | 変更 |
|---|---|---|---|
| D-3T（296295dd） | `MilestoneGateService.forceUnlock`・`initializeGate` | `auth.repository.AuditLogRepository`（2） | 引数の追加による署名の付け替え。依存先は従来と同じ |

D-3T は 2 行の付け替えのみ（行数の増減 0）。新しい依存先・入口は 0、refreeze はしない。上限定数と他のストアは変更していない。マスター裁可（2026-12-31）: 範囲は上の表の 2 行。

## 2026-12-31 CMP-261230-1946 プロジェクトの可否を窓口へ集めたことによる削除と署名の付け替え（マスター裁可済み（2026-12-31））

プロジェクトの一覧に「見られる公開範囲」を検索条件として渡すため `ProjectService#listProjects` に引数を足し、マイページの集約 2 本は所属の解決を `MembershipService` から窓口 `ProjectAccessGuard#findViewableScopes`（`common.ScopeContentAccessGate`）へ移した。

| ストア | クラス・メソッド | 依存先 Repository | 変更 |
|---|---|---|---|
| D-3T（296295dd） | `ProjectService.listTeamProjectsForUser`・`listOrgProjectsForUser` | `membership.repository.MembershipRepository`（2） | 削除（門は D-3T の認可境界で、展開はそこで止まる。境界の定義による付け替えで返済ではない） |
| D-3T（296295dd） | `ProjectService.listProjects` | `auth.repository.UserRepository`（1） | 署名に `Set`（見られる公開範囲）を足した付け替え。依存先は従来と同じ |

D-3T は 2 行削除・1 行付け替え（差し引き −2）。新しい依存先・入口は 0、refreeze はしない。上限定数は変更しない。他のストアは変更していない。マスター裁可（2026-12-31）: 範囲は上の表の 3 行。

## 2027-01-01 CMP-270102-2127 公開イベント一覧の参照を各ドメインの公開 Service 経由へ移したことによる削除

公開イベント一覧に題名と予定の日時を足す際、`PublicEventQueryService` が他ドメインの Repository・Entity を直接触る形をやめ、team・organization・event・schedule の公開 Service へ ID で問い合わせる形にした。複数ドメインの読み取りを並べるだけなので、クラス単位の readOnly トランザクションも外した。

| ストア | クラス | 依存先 | 変更 |
|---|---|---|---|
| D-5（427c445d） | `PublicEventQueryService` | `TeamRepository`・`OrganizationRepository`・`EventRepository`（10） | 削除 |
| D-3（f14374b1） | 同上 | 同上（10） | 削除 |
| D-3T（296295dd） | `getTeamEvents`・`getOrganizationEvents` | 同上（4） | 削除 |
| D-1（584c3a46） | 同上 | `TeamEntity`・`OrganizationEntity`・`EventEntity`（16） | 削除 |

追加・付け替えは 0 行、refreeze はしない。上限定数は変更していない（締めレーン L-SHIME が引き下げる）。ローカルの `archUnitTest` が自動で消した他クラスの解消済みの行は範囲外なので元に戻した。
