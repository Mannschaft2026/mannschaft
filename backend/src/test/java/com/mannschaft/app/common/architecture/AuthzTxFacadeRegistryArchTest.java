package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.security.AuthorizedInService;
import org.junit.jupiter.api.Tag;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.domain.JavaModifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 認可をトランザクションの外のファサードへ出した型（CMP-260923-0954 / plan4 の AC-8・AC-15・K7）の<b>横断の番人</b>（W6b）。
 *
 * <p>W1〜W6a で「Controller → 非 tx の Facade（認可）→ tx 本体（認可なし）」に作り替えた Controller メソッドを、
 * 1 つの登録表（{@link #ENTRIES}: Controller#メソッド → Facade）と、Facade ごとの tx 本体の表（{@link #TX_BODIES}）に集め、
 * 共通の規則を一括で検査する。波ごとに型がばらばらだった既存の ArchTest の共通部をここへ寄せ、各テストには
 * その波に固有の項目だけを残している（ep_tables_w6.md §3.5・「殿の判断（2026-10-03）」W6b）。</p>
 * <ol>
 *   <li>R1: 登録メソッドは指定の Facade を呼び、tx 本体（登録された tx 本体と、同じドメインの {@code *Service}）を
 *       直接呼ばない。指定以外の登録 Facade も呼ばない。</li>
 *   <li>R2: Facade にクラス・メソッドとも {@code @Transactional}（Spring・Jakarta）が無い。</li>
 *   <li>R3: Facade の public メソッドはすべて {@code ScopeConcealingAccessGate} か {@code AccessControlService} へ届く
 *       （直接か、同クラスのメソッド・ラムダ経由で深さ 2 まで）。</li>
 *   <li>R4: tx 本体は認可クラスに依存しない。{@link TxMode#CLASS} はクラスごと、{@link TxMode#METHOD}（他の EP の
 *       旧来の認可が同じクラスに残る recruitment）は Facade から呼ばれるメソッドだけを、同クラス内を深さ 3 までたどって検査する。
 *       登録メソッドごとに tx 本体の呼び出しが 1 本以上あること、Facade が同ドメインの未登録 {@code *Service} を呼ばないことも固定する。</li>
 *   <li>R5: 登録メソッドに {@code @AuthorizedInService}・{@code @SelfScopedEndpoint} が付いていない
 *       （印だけで AuthzControllerGuard を通る偽陽性を残さない）。</li>
 *   <li>R6（AC-8）: Facade と tx 本体で、{@code AccessControlService} の throw 形（{@code check*}）の直接呼び出しを禁じる。
 *       越境を 403 で返すと実在が割れる（存在オラクル）ため。正当な例外は {@link #THROW_FORM_ALLOWLIST}（理由必須）。
 *       tx 本体は R4 が認可クラスへの到達そのものを禁じているので、R6 が新たに縛るのは Facade 側である。</li>
 *   <li>R7: Facade の名前は {@code *Facade}（{@code *AccessService} / {@code *AccessGuard} / {@code *AccessGate} にすると
 *       呼んだだけで認可シグナル扱いになり、Facade 内の認可漏れを AuthzControllerGuard が見逃す）。</li>
 *   <li>完全性: 「いずれかの登録 Facade を呼ぶ Controller メソッド」を全 Controller から自動で列挙し、登録表にも
 *       {@link #UNREGISTERED_FACADE_CALLERS}（理由必須）にも無ければ赤（登録漏れで番人が空振りしない）。
 *       逆に登録表・許可リスト・除外表の項目が実在しなければ赤（リネームで空振りしない）。</li>
 * </ol>
 *
 * <p>凍結（FreezingArchRule）は使わない。規則の検出力は {@code AuthzTxFacadeRegistryScanningLogicTest} が
 * 合成クラスの陽性・陰性対照で示す。</p>
 */
@DisplayName("認可ファサード型（W1〜W6a）の横断の番人（登録表）")
@Tag(ArchUnitTestTag.ARCHUNIT)
class AuthzTxFacadeRegistryArchTest {

    static final String ACCESS_CONTROL = "com.mannschaft.app.common.AccessControlService";
    static final String GATE = "com.mannschaft.app.common.ScopeConcealingAccessGate";
    /**
     * W8（chat）の認可クラス。chat の認可と存在秘匿（{@code isAwareOfChannel} による 404/403 の作り分け）は
     * 種別ごとの正準判定（大会・イベント・村）を束ねるため Gate に寄せられず、このガードに集約している。
     * R3 では Facade がここへ届くことを、R4 では tx 本体がここへ届かないことを検査する。
     */
    static final String CHAT_GUARD = "com.mannschaft.app.chat.service.ChatChannelAccessGuard";
    /** summary専用Policy。Facadeでのみ呼び、計算TXからの到達をR4で拒否する。 */
    static final String SHIFT_BUDGET_SUMMARY_POLICY = "com.mannschaft.app.shiftbudget.service.ShiftBudgetSummaryAccessPolicy";
    /**
     * CMP-260909-2152（シフト予算の締め期間）の認可クラス。組織の実所属＋権限（BUDGET_VIEW／BUDGET_ADMIN）を判定する。
     * R3 では Facade がここへ届くことを、R4 では tx 本体・段取り役がここへ届かないことを検査する。
     */
    static final String SHIFT_BUDGET_POLICY = "com.mannschaft.app.shiftbudget.service.ShiftBudgetScopeAccessPolicy";

    /**
     * シフト管理の認可クラス（CMP-261125-2114）。ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけに管理操作を許し、
     * 閲覧は切替で DEPUTY_ADMIN にも許す判定を束ねる。R3 では shift の Facade がここへ届くことを、
     * R4 では tx 本体がここへ届かない（切替の値・privileged は Facade で解決して引数で渡す）ことを検査する。
     */
    static final String SHIFT_GATE = "com.mannschaft.app.shift.service.ShiftManageAccessGate";

    /**
     * 予約管理の認可クラス（CMP-261225-0240）。ADMIN と MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN だけに予約の管理を許す。
     * R3 では予約詳細の Facade がここへ届くことを、R4 では tx 本体がここへ届かない（判定は Facade・Controller で行い引数で渡す）
     * ことを検査する。SYSTEM_ADMIN を特別扱いしないので、Facade が {@code AccessControlService} を直接引かない形もある。
     */
    static final String RESERVATION_GATE = "com.mannschaft.app.reservation.service.ReservationManageAccessGate";

    /**
     * 募集管理の認可クラス（CMP-261217-1436）。ADMIN と MANAGE_RECRUITMENTS を持つ在籍中の DEPUTY_ADMIN だけに募集（札）と
     * テンプレートの管理を許す。R3 では募集の Facade がここへ届くことを、R4 では tx 本体がここへ届かない（判定は Facade で行う）
     * ことを検査する。SYSTEM_ADMIN を特別扱いしない。
     */
    static final String RECRUITMENT_GATE = "com.mannschaft.app.recruitment.service.RecruitmentManageAccessGate";

    private static final String SHIFT = "com.mannschaft.app.shift.";
    private static final String REC = "com.mannschaft.app.recruitment.";
    private static final String RSV = "com.mannschaft.app.reservation.";
    private static final String CNF = "com.mannschaft.app.notification.confirmable.";
    private static final String SKL = "com.mannschaft.app.skill.";
    private static final String CHAT = "com.mannschaft.app.chat.";
    private static final String SBUDGET = "com.mannschaft.app.shiftbudget.";
    private static final String BUDGET = "com.mannschaft.app.budget.";

    /** 登録表の 1 行（Controller#メソッド → 呼ぶべき Facade）。 */
    record Entry(String wave, String controller, String method, String facade) {
        String key() {
            return controller + "#" + method;
        }
    }

    /** tx 本体の検査の粒度。 */
    enum TxMode {
        /** クラスごと認可クラスに依存しない（認可用の private・ラムダも残さない）。 */
        CLASS,
        /** Facade から呼ばれるメソッドだけが認可クラスに届かない（他 EP の旧来の認可が同じクラスに残る）。 */
        METHOD
    }

    record TxBody(String fqn, TxMode mode) {
    }

    /** 番人の入力一式（本番の表と、対照テストの合成の表を同じ規則に通すため）。 */
    record Rules(
            List<Entry> entries,
            Map<String, List<TxBody>> txBodiesByFacade,
            Set<String> authzClasses,
            String throwFormOwner,
            Map<String, String> throwFormAllowlist,
            Map<String, String> unregisteredFacadeCallers) {

        Set<String> facades() {
            return new LinkedHashSet<>(txBodiesByFacade.keySet());
        }

        Set<String> txBodyClasses() {
            return txBodiesByFacade.values().stream().flatMap(List::stream).map(TxBody::fqn)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        Rules withThrowFormAllowlist(Map<String, String> allowlist) {
            return new Rules(entries, txBodiesByFacade, authzClasses, throwFormOwner, allowlist,
                    unregisteredFacadeCallers);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 登録表
    // ═════════════════════════════════════════════════════════════════════

    static final List<Entry> ENTRIES = entries();

    private static List<Entry> entries() {
        List<Entry> list = new ArrayList<>();
        // W1: シフト希望・ポジション（listMyRequests は @SelfScopedEndpoint で tx 本体の直呼びを許すので対象外）
        add(list, "W1", SHIFT + "controller.ShiftRequestController", SHIFT + "service.ShiftRequestFacade",
                "listRequests", "submitRequest", "updateRequest", "deleteRequest", "getRequestSummary");
        // CMP-261204-2259: シフト管理者による希望の管理者入力（同じ Facade で ShiftManageAccessGate の管理者判定を通す）
        add(list, "2259", SHIFT + "controller.ShiftRequestController", SHIFT + "service.ShiftRequestFacade",
                "submitAdminInput");
        add(list, "W1", SHIFT + "controller.ShiftPositionController", SHIFT + "service.ShiftPositionFacade",
                "listPositions", "createPosition", "updatePosition", "deletePosition");
        // W2: 交代・変更依頼・自動割当
        add(list, "W2", SHIFT + "controller.ShiftSwapController", SHIFT + "service.ShiftSwapFacade",
                "listSwapRequests", "createSwapRequest", "acceptSwapRequest", "resolveSwapRequest", "cancelSwapRequest");
        add(list, "W2", SHIFT + "controller.ShiftChangeRequestController", SHIFT + "service.ShiftChangeRequestFacade",
                "createChangeRequest", "listChangeRequests", "getChangeRequest", "reviewChangeRequest",
                "withdrawChangeRequest");
        add(list, "W2", SHIFT + "controller.ShiftAutoAssignController", SHIFT + "service.ShiftAutoAssignFacade",
                "runAutoAssign", "confirmAutoAssign", "revokeAutoAssign", "getAssignmentRuns", "getAssignmentRunDetail",
                "confirmVisualReview");
        // CMP-261125-2114: 勤務制約の個別 upsert（権限判定と対象の在籍検査を tx の外へ。他の勤務制約 EP は旧来どおり Service 内認可）
        add(list, "2114", SHIFT + "controller.MemberWorkConstraintController",
                SHIFT + "service.MemberWorkConstraintFacade", "upsertConstraint",
                // 同 CMP-261125-2114: 一覧・削除・チームデフォルトの upsert/削除も Facade 経由へ移したため登録（件数 +4）
                "listConstraints", "deleteConstraint", "upsertTeamDefault", "deleteTeamDefault");
        // W3a: 予約詳細
        add(list, "W3a", RSV + "controller.TeamReservationController", RSV + "service.ReservationDetailFacade",
                "getReservation");
        // W3b: 確認通知の受信者ページ（Team・Org）
        add(list, "W3b", CNF + "controller.TeamConfirmableNotificationController",
                CNF + "service.ConfirmableNotificationRecipientPageFacade", "getRecipientsPage");
        add(list, "W3b", CNF + "controller.OrgConfirmableNotificationController",
                CNF + "service.ConfirmableNotificationRecipientPageFacade", "getRecipientsPage");
        // W4: 金銭・制裁
        add(list, "W4", REC + "controller.RecruitmentCancellationRecordController", REC + "service.RecruitmentMoneyFacade",
                "waive");
        add(list, "W4", REC + "controller.RecruitmentListingController", REC + "service.RecruitmentMoneyFacade",
                "confirmApplication");
        add(list, "W4", REC + "controller.CancellationPolicyController", REC + "service.RecruitmentMoneyFacade",
                "get", "update", "archive");
        add(list, "C09", REC + "controller.RecruitmentNoShowWaiverController",
                REC + "service.RecruitmentNoShowWaiverFacade", "findAnchors", "findCandidates", "preview", "confirm");
        // W5: 募集の書込系・参加者管理・テンプレート
        add(list, "W5", REC + "controller.RecruitmentListingController", REC + "service.RecruitmentListingFacade",
                "update", "publish", "cancel", "archive", "getDistributionTargets", "setDistributionTargets");
        add(list, "W5", REC + "controller.RecruitmentApplicationController", REC + "service.RecruitmentListingFacade",
                "listParticipants", "markAttended");
        add(list, "W5", REC + "controller.RecruitmentTemplateController", REC + "service.RecruitmentListingFacade",
                "getTemplate", "updateTemplate", "archiveTemplate");
        // W5 周辺: W5 の 11 本には含めなかったが Facade 経由になった参加申込。同じ規則に通す
        add(list, "W5周辺", REC + "controller.RecruitmentApplicationController", REC + "service.RecruitmentListingFacade",
                "apply");
        // 1436: CMP-261217-1436 募集の作成・テンプレートからの作成・テンプレートの作成も Facade で募集管理の門を通す
        // （tx 本体 RecruitmentListingService#create / createFromTemplate・RecruitmentTemplateService#create から認可を抜いた）
        add(list, "1436", REC + "controller.TeamRecruitmentListingController", REC + "service.RecruitmentListingFacade",
                "create");
        add(list, "1436", REC + "controller.OrganizationRecruitmentListingController",
                REC + "service.RecruitmentListingFacade", "create");
        add(list, "1436", REC + "controller.RecruitmentTemplateController", REC + "service.RecruitmentListingFacade",
                "createForTeam", "createForOrg", "createFromTemplateForTeam", "createFromTemplateForOrg");
        // 1435: CMP-261217-1435 チーム・組織の募集一覧も Facade で閲覧の門と下書きの閲覧範囲（募集管理の門・在籍中の作成者）を判定し、
        // 結果だけを tx 本体 RecruitmentListingService#listByScope へ渡す（旧: Controller が共通の門を呼び、Service を直接呼んでいた）
        add(list, "1435", REC + "controller.TeamRecruitmentListingController", REC + "service.RecruitmentListingFacade",
                "list");
        add(list, "1435", REC + "controller.OrganizationRecruitmentListingController",
                REC + "service.RecruitmentListingFacade", "list");
        add(list, "CMP1817", REC + "controller.RecruitmentListingController", REC + "service.RecruitmentListingFacade",
                "get", "estimateCancellationFee");
        // W6a: schedules・slots・remind・PDF
        add(list, "W6a", SHIFT + "controller.ShiftScheduleController", SHIFT + "service.ShiftScheduleFacade",
                "listSchedules", "getSchedule", "createSchedule", "updateSchedule", "deleteSchedule", "transitionStatus",
                "getScheduleSummary", "remindUnsubmitted", "duplicateSchedule",
                "unarchiveSchedule", "getStatusImpact"); // CMP-261203-1211 PR-2
        add(list, "W6a", SHIFT + "controller.ShiftSlotController", SHIFT + "service.ShiftSlotFacade",
                "listSlots", "createSlot", "bulkCreateSlots", "updateSlot", "deleteSlot", "patchSlotAssignments",
                "moveSlotAssignment"); // moveSlotAssignment: CMP-261010-1432 枠間移動
        add(list, "W6a", SHIFT + "controller.ShiftPdfController", SHIFT + "service.ShiftPdfFacade", "exportPdf");
        add(list, "1142", SHIFT + "controller.ShiftAuthoringCandidatesController",
                SHIFT + "service.ShiftAuthoringCandidatesFacade", "getAuthoringCandidates");
        // 2155: CMP-260909-2155 労基法34条の休憩不足の警告（閲覧。充足サマリーと同じ認可の作り分け）
        add(list, "2155", SHIFT + "controller.ShiftBreakWarningController", SHIFT + "service.ShiftBreakWarningFacade",
                "listBreakWarnings");
        // W7: 資格 API（個別 ID の取得・更新・削除・証明書 URL。CMP-261010-2226）
        add(list, "W7", SKL + "controller.SkillController", SKL + "service.MemberSkillFacade",
                "getSkill", "updateSkill", "deleteSkill", "getCertificateUrl");
        // W8: チャット（CMP-261105-1507。チャンネル ID・メッセージ ID 指定の EP の存在秘匿と認可を tx の外へ出した）
        add(list, "W8", CHAT + "controller.ChatChannelController", CHAT + "service.ChatChannelFacade",
                "createChannel", "getChannel", "updateChannel", "deleteChannel", "archiveChannel", "unarchiveChannel", "inviteToZimmer",
                "convertToGroup", "updateInquiryChannel", "addMembers", "removeMember", "joinChannel", "changeRole",
                "updateSettings", "updateMySettings");
        add(list, "W8", CHAT + "controller.ChatReadController", CHAT + "service.ChatChannelFacade", "markAsRead");
        // CMP-261230-0000: 承諾型招待の発行は、入口の存在秘匿を Facade（tx なし）で済ませてから role の Service を呼ぶ
        add(list, "W8", CHAT + "controller.ChatMembershipInviteController", CHAT + "service.ChatChannelFacade",
                "issueMembershipInvite");
        add(list, "W8", CHAT + "controller.ChatChannelController", CHAT + "service.ChatMessageFacade",
                "getActiveThreads");
        add(list, "W8", CHAT + "controller.ChatMessageController", CHAT + "service.ChatMessageFacade",
                "listMessages", "sendMessage", "editMessage", "deleteMessage", "getThread", "togglePin",
                "forwardMessage", "searchMessages");
        add(list, "W8", CHAT + "controller.ChatBoardMigrationController", CHAT + "service.ChatBoardMigrationFacade",
                "migrateToBoard");
        add(list, "W8", CHAT + "controller.ChatReactionController", CHAT + "service.ChatMessageInteractionFacade",
                "addReaction", "removeReaction");
        add(list, "W8", CHAT + "controller.ChatBookmarkController", CHAT + "service.ChatMessageInteractionFacade",
                "addBookmark");
        // WebSocket の投稿（/app/chat.send）も REST と同じ Facade を通す（経路で認可が抜ける非対称を作らない）
        add(list, "W8", CHAT + "controller.ChatWebSocketController", CHAT + "service.ChatMessageFacade",
                "handleSendMessage");
        // CMP2152: シフト予算の締め期間（α）。手動締め・締め日設定・締め期間一覧と未計上勤務。認可は ShiftBudgetScopeAccessPolicy
        add(list, "CMP2152", SBUDGET + "controller.MonthlyShiftBudgetCloseController",
                SBUDGET + "service.MonthlyShiftBudgetCloseFacade", "close");
        add(list, "CMP2152", SBUDGET + "controller.ShiftBudgetClosingSettingController",
                SBUDGET + "service.ShiftBudgetClosingSettingFacade", "getClosingSetting", "changeClosingDay");
        add(list, "CMP2152", SBUDGET + "controller.ShiftBudgetClosePeriodController",
                SBUDGET + "service.ShiftBudgetClosePeriodFacade", "listByAllocation", "listClosePeriodsByOrganization", "uncountedShifts");
        add(list, "CMP1559", "com.mannschaft.app.shiftbudget.controller.ShiftBudgetSummaryController",
                "com.mannschaft.app.shiftbudget.service.ShiftBudgetSummaryFacade", "getConsumptionSummary");
        return List.copyOf(list);
    }

    private static void add(List<Entry> list, String wave, String controller, String facade, String... methods) {
        for (String m : methods) {
            list.add(new Entry(wave, controller, m, facade));
        }
    }

    /** Facade → tx 本体（Facade が認可の後に呼ぶ、認可を持たない本体）。 */
    static final Map<String, List<TxBody>> TX_BODIES = txBodies();

    private static Map<String, List<TxBody>> txBodies() {
        Map<String, List<TxBody>> map = new LinkedHashMap<>();
        // ShiftRequestAdminInputService は管理者入力（CMP-261204-2259）の tx 本体。認可・監査ログは Facade 側
        map.put(SHIFT + "service.ShiftRequestFacade", List.of(cls(SHIFT + "service.ShiftRequestService"),
                cls(SHIFT + "service.ShiftRequestAdminInputService")));
        map.put(SHIFT + "service.ShiftPositionFacade", List.of(cls(SHIFT + "service.ShiftPositionService")));
        map.put(SHIFT + "service.ShiftSwapFacade", List.of(cls(SHIFT + "service.ShiftSwapService")));
        map.put(SHIFT + "service.ShiftChangeRequestFacade", List.of(cls(SHIFT + "service.ShiftChangeRequestService")));
        map.put(SHIFT + "service.ShiftAutoAssignFacade", List.of(cls(SHIFT + "service.ShiftAutoAssignService")));
        map.put(RSV + "service.ReservationDetailFacade", List.of(cls(RSV + "service.ReservationService")));
        // ConfirmableNotificationService は Facade から呼ばれないが、W3b で認可を外した tx 本体としてクラスごと固定する
        map.put(CNF + "service.ConfirmableNotificationRecipientPageFacade", List.of(
                cls(CNF + "service.ConfirmableNotificationQueryService"),
                cls(CNF + "service.ConfirmableNotificationService")));
        map.put(REC + "service.RecruitmentMoneyFacade", List.of(
                cls(REC + "service.RecruitmentCancellationFeeWaiveService"),
                method(REC + "service.RecruitmentPenaltyService"),
                method(REC + "service.RecruitmentListingService"),
                method(REC + "service.RecruitmentCancellationPolicyService")));
        map.put(REC + "service.RecruitmentNoShowWaiverFacade", List.of(
                cls(REC + "service.RecruitmentNoShowWaiverService")));
        map.put(REC + "service.RecruitmentListingFacade", List.of(
                method(REC + "service.RecruitmentListingService"),
                method(REC + "service.RecruitmentParticipantService"),
                method(REC + "service.RecruitmentTemplateService")));
        // scope 解決（readOnly・認可なし）に ShiftSlotService#resolveScheduleScope を使うため、それも tx 本体として固定する
        map.put(SHIFT + "service.ShiftAuthoringCandidatesFacade", List.of(
                cls(SHIFT + "service.ShiftAuthoringCandidatesService"), cls(SHIFT + "service.ShiftSlotService")));
        map.put(SHIFT + "service.ShiftBreakWarningFacade", List.of(
                cls(SHIFT + "service.ShiftBreakWarningService"),
                cls(SHIFT + "service.ShiftSlotService")));
        map.put(SHIFT + "service.ShiftScheduleFacade", List.of(
                cls(SHIFT + "service.ShiftScheduleService"),
                cls(SHIFT + "service.ShiftPreferenceReminderBatchService")));
        map.put(SHIFT + "service.ShiftSlotFacade", List.of(cls(SHIFT + "service.ShiftSlotService")));
        // 勤務制約は Facade を経ない EP（一覧・取得・削除・チームデフォルト）の認可が同じクラスに残るため METHOD
        map.put(SHIFT + "service.MemberWorkConstraintFacade", List.of(method(SHIFT + "service.MemberWorkConstraintService")));
        map.put(SHIFT + "service.ShiftPdfFacade", List.of(
                cls(SHIFT + "service.ShiftScheduleService"),
                cls(SHIFT + "service.ShiftPdfService")));
        // SkillCategoryService は Facade がカテゴリ名の解決に使う認可を持たない参照（同ドメインの未登録 Service を禁じる R4 のため登録）
        map.put(SKL + "service.MemberSkillFacade", List.of(
                cls(SKL + "service.MemberSkillService"),
                cls(SKL + "service.SkillCategoryService")));
        // W8: chat の tx 本体は、Facade を経ない EP（会話開始・添付 URL 等）の認可が同じクラスに残るため METHOD
        map.put(CHAT + "service.ChatChannelFacade", List.of(
                cls(CHAT + "service.ChatChannelWriteTransaction"),
                method(CHAT + "service.ChatChannelService"),
                method(CHAT + "service.ChatMemberService")));
        map.put(CHAT + "service.ChatMessageFacade", List.of(
                cls(CHAT + "service.ChatChannelWriteTransaction"),
                method(CHAT + "service.ChatMessageService"),
                method(CHAT + "service.ChatChannelService")));
        map.put(CHAT + "service.ChatBoardMigrationFacade", List.of(
                cls(CHAT + "service.ChatChannelWriteTransaction"),
                cls(CHAT + "service.ChatBoardMigrationService")));
        map.put(CHAT + "service.ChatMessageInteractionFacade", List.of(
                cls(CHAT + "service.ChatChannelWriteTransaction"),
                method(CHAT + "service.ChatMessageService"),
                cls(CHAT + "service.ChatReactionService"),
                cls(CHAT + "service.ChatBookmarkService")));
        // CMP2152（α）: 段取り役と各段の TX は認可を持たない（認可は Facade が Policy で行う）。機能フラグ・監査も TX の外
        map.put(SBUDGET + "service.MonthlyShiftBudgetCloseFacade", List.of(
                cls(SBUDGET + "service.MonthlyShiftBudgetCloseCoordinator"),
                cls(SBUDGET + "service.ShiftBudgetCloseStageService"),
                cls(BUDGET + "service.ShiftBudgetMonthlyJournalService"),
                cls(SBUDGET + "service.ShiftBudgetClosePeriodResolver"),
                cls(SBUDGET + "ShiftBudgetFeatureService")));
        map.put(SBUDGET + "service.ShiftBudgetClosingSettingFacade", List.of(
                cls(SBUDGET + "service.ShiftBudgetClosingSettingService"),
                cls(SBUDGET + "service.ShiftBudgetClosePeriodResolver"),
                cls(SBUDGET + "ShiftBudgetFeatureService")));
        // CMP-260909-2152 β: 未計上勤務から締め後追加済みの勤務を除くため、budget の読取 TX（訂正の照会）も TX の外から呼ぶ
        map.put(SBUDGET + "service.ShiftBudgetClosePeriodFacade", List.of(
                cls(SBUDGET + "service.ShiftBudgetClosePeriodResolver"),
                cls(SBUDGET + "service.ShiftBudgetUncountedShiftService"),
                cls("com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService"),
                // CMP-260909-2152 Codex r9 P1: 訂正できない締め（汎用取消済み・明細集合を特定できない旧締め）の判定に、
                // 訂正の登録・履歴と同じ締めの事実（shiftbudget の読取 TX）を読む
                cls(SBUDGET + "service.ShiftBudgetCorrectionSnapshotService"),
                cls(SBUDGET + "ShiftBudgetFeatureService")));
        // project集計の旧認可は対象外。summary計算だけをMETHODで検査する。
        // FeatureServiceは認可を持たない他ドメイン設定の参照（TX外）。既存SkillCategoryServiceと同じ登録。
        map.put("com.mannschaft.app.shiftbudget.service.ShiftBudgetSummaryFacade", List.of(
                method("com.mannschaft.app.shiftbudget.service.ShiftBudgetSummaryService"),
                cls("com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService")));
        return map;
    }

    private static TxBody cls(String fqn) {
        return new TxBody(fqn, TxMode.CLASS);
    }

    private static TxBody method(String fqn) {
        return new TxBody(fqn, TxMode.METHOD);
    }

    /**
     * R6 の許可リスト: 「Facade FQN#メソッド名（ラムダは囲むメソッド名）」→ throw 形を直接呼んでよい理由。
     * 理由が空なら {@link #許可リストと除外表に理由がある()} が落ちる。使われなくなった項目も赤にする（陳腐化の防止）。
     */
    static final Map<String, String> THROW_FORM_ALLOWLIST = Map.of();

    /**
     * 登録 Facade を呼ぶが登録表に載せない Controller メソッド（「Controller FQN#メソッド名」→ 理由）。理由必須。
     */
    static final Map<String, String> UNREGISTERED_FACADE_CALLERS = Map.of();

    static final Rules RULES = new Rules(ENTRIES, TX_BODIES, Set.of(ACCESS_CONTROL, GATE, CHAT_GUARD, SHIFT_GATE, RESERVATION_GATE, RECRUITMENT_GATE,
            SHIFT_BUDGET_POLICY, SHIFT_BUDGET_SUMMARY_POLICY), ACCESS_CONTROL,
            THROW_FORM_ALLOWLIST, UNREGISTERED_FACADE_CALLERS);

    private final JavaClasses classes = ProductionClasses.get();

    // ═════════════════════════════════════════════════════════════════════
    // テスト
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("登録表の件数（波ごと）を固定する（足し忘れ・消し忘れを差分で見せる）")
    void 登録表の件数() {
        Map<String, Long> byWave = ENTRIES.stream()
                .collect(Collectors.groupingBy(Entry::wave, TreeMap::new, Collectors.counting()));
        assertThat(byWave).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("1142", 1L), // CMP-260909-1142: 作成候補の管理認可 Facade
                Map.entry("1435", 2L), // CMP-261217-1435: チーム・組織の募集一覧 2（下書きの閲覧範囲を Facade で判定）
                Map.entry("1436", 6L), // CMP-261217-1436: 募集の作成 2・テンプレートの作成 2・テンプレートからの作成 2
                Map.entry("2114", 5L),
                Map.entry("2259", 1L),
                Map.entry("2155", 1L),
                Map.entry("CMP2152", 6L),
                Map.entry("CMP1817", 2L),
                Map.entry("C09", 4L),
                Map.entry("W1", 9L),
                Map.entry("W2", 16L),
                Map.entry("W3a", 1L),
                Map.entry("W3b", 2L),
                Map.entry("W4", 5L),
                Map.entry("W5", 11L),
                Map.entry("W5周辺", 1L),
                Map.entry("W6a", 19L), // CMP-261203-1211: アーカイブ解除・影響件数照会の 2 EP を追加
                Map.entry("W7", 4L),
                Map.entry("W8", 31L),
                Map.entry("CMP1559", 1L))); // CMP1559: summary認可/TX分離で +1 / 2114: CMP-261125-2114 勤務制約 Facade の 5 メソッド / 2259: CMP-261204-2259 シフト希望の管理者入力 1 メソッド / CMP2152: シフト予算の締め期間 α / W6a: CMP-261010-1432 枠間移動で +1 / W8: CMP-261105-1507 chat
        assertThat(ENTRIES).hasSize(128); // 1142: 作成候補の管理認可 Facade を +1。 1435: CMP-261217-1435 の +2。 1436: CMP-261217-1436 の +6。main の117件に CMP-261004-1817 の募集詳細・試算を追加（+2）。CMP-261230-0000 承諾型招待の発行の +1。掲示板移行を +1。チャット作成・個人設定・既読・リアクション・ブックマーク追加を +7。CMP1559 の +1。main の 105 に CMP-261203-1211（アーカイブ解除・影響件数照会）の +2。main の 99 に CMP2152 α の +6。 2155: CMP-260909-2155 休憩不足の警告で +1 / 2259: CMP-261204-2259 管理者入力で +1
        assertThat(ENTRIES.stream().map(Entry::key).distinct().count()).as("登録表に重複が無い").isEqualTo(128);
        assertThat(ENTRIES.stream().map(Entry::facade).collect(Collectors.toSet()))
                .as("登録表の Facade と tx 本体の表の Facade が一致する").isEqualTo(TX_BODIES.keySet());
    }

    @Test
    @DisplayName("登録表・tx 本体・許可リスト・除外表の項目が実在する（リネームで番人が空振りしない）")
    void 登録項目が実在する() {
        assertThat(registryTargetsExist(classes, RULES)).isEmpty();
    }

    @Test
    @DisplayName("完全性: 登録 Facade を呼ぶ Controller メソッドはすべて登録表（または理由付きの除外表）にある")
    void 登録Facadeを呼ぶControllerメソッドはすべて登録されている() {
        assertThat(completeness(classes, RULES)).isEmpty();
    }

    @Test
    @DisplayName("R1/K7: 登録メソッドは指定の Facade を呼び、tx 本体・他の登録 Facade を直接呼ばない")
    void R1_登録メソッドは指定のFacadeを呼びtx本体を直接呼ばない() {
        assertThat(r1ControllerCallsFacadeNotTxBody(classes, RULES)).isEmpty();
    }

    @Test
    @DisplayName("R2/AC-15: Facade にクラス・メソッドとも @Transactional が無い")
    void R2_Facadeにtransactionalが無い() {
        assertThat(r2FacadeHasNoTransactional(classes, RULES)).isEmpty();
    }

    @Test
    @DisplayName("R3/AC-15: Facade の public メソッドはすべて Gate か AccessControlService へ届く（深さ 2）")
    void R3_Facadeのpublicメソッドは認可へ届く() {
        assertThat(r3FacadePublicMethodsReachAuthz(classes, RULES)).isEmpty();
    }

    @Test
    @DisplayName("R4/AC-15: tx 本体は Gate・AccessControlService に依存しない（CLASS はクラスごと、METHOD は呼ばれるメソッド）")
    void R4_tx本体は認可クラスに依存しない() {
        assertThat(r4TxBodiesDoNotReachAuthz(classes, RULES)).isEmpty();
    }

    @Test
    @DisplayName("R5/K7: 登録メソッドに @AuthorizedInService・@SelfScopedEndpoint が付いていない")
    void R5_登録メソッドに認可の印が無い() {
        assertThat(r5NoAuthzMarkers(classes, RULES)).isEmpty();
    }

    @Test
    @DisplayName("R6/AC-8: Facade・tx 本体での throw 形（check*）の直接呼び出しは理由付きの許可リストだけ")
    void R6_throw形の直接呼び出しは許可リストだけ() {
        assertThat(r6ThrowFormOnlyInAllowlist(classes, RULES)).isEmpty();
    }

    @Test
    @DisplayName("R6 のカナリア: 許可リストを空にすると、現行の許可項目がちょうど赤になる（検出が生きている）")
    void R6_許可リストを空にすると赤になる() {
        List<String> violations = r6ThrowFormOnlyInAllowlist(classes, RULES.withThrowFormAllowlist(Map.of()));
        assertThat(violations).hasSize(THROW_FORM_ALLOWLIST.size());
        for (String key : THROW_FORM_ALLOWLIST.keySet()) {
            assertThat(violations).anyMatch(v -> v.startsWith(key + " "));
        }
    }

    @Test
    @DisplayName("R7: Facade の名前は *Facade で、*AccessService / *AccessGuard / *AccessGate でない")
    void R7_Facadeの命名() {
        assertThat(r7FacadeNaming(RULES)).isEmpty();
    }

    @Test
    @DisplayName("許可リスト（R6）と除外表（完全性）の各項目に理由がある")
    void 許可リストと除外表に理由がある() {
        assertThat(blankReasons(RULES)).isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 規則（対照テストからも呼ぶ）
    // ═════════════════════════════════════════════════════════════════════

    static List<String> registryTargetsExist(JavaClasses classes, Rules rules) {
        List<String> violations = new ArrayList<>();
        for (Entry e : rules.entries()) {
            if (!classes.contain(e.controller())) {
                violations.add(e.key() + ": Controller が無い");
            } else if (logicalMethods(classes.get(e.controller()), e.method()).isEmpty()) {
                violations.add(e.key() + ": メソッドが無い");
            }
        }
        for (String facade : rules.facades()) {
            if (!classes.contain(facade)) {
                violations.add(facade + ": Facade が無い");
            }
        }
        for (String tx : rules.txBodyClasses()) {
            if (!classes.contain(tx)) {
                violations.add(tx + ": tx 本体が無い");
            }
        }
        for (String key : rules.throwFormAllowlist().keySet()) {
            String[] parts = key.split("#", 2);
            if (!classes.contain(parts[0]) || logicalMethods(classes.get(parts[0]), parts[1]).isEmpty()) {
                violations.add(key + ": R6 の許可リストの項目が実在しない");
            }
        }
        for (String key : rules.unregisteredFacadeCallers().keySet()) {
            String[] parts = key.split("#", 2);
            if (!classes.contain(parts[0]) || logicalMethods(classes.get(parts[0]), parts[1]).isEmpty()) {
                violations.add(key + ": 除外表の項目が実在しない");
            }
        }
        return violations;
    }

    static List<String> completeness(JavaClasses classes, Rules rules) {
        Set<String> facades = rules.facades();
        Set<String> registered = rules.entries().stream().map(Entry::key).collect(Collectors.toSet());
        Set<String> callers = new LinkedHashSet<>();
        for (JavaClass c : classes) {
            if (!c.getSimpleName().endsWith("Controller")) {
                continue;
            }
            for (JavaMethod m : c.getMethods()) {
                if (m.getMethodCallsFromSelf().stream().anyMatch(call -> facades.contains(call.getTargetOwner().getName()))) {
                    callers.add(c.getName() + "#" + logicalName(m));
                }
            }
        }
        List<String> violations = new ArrayList<>();
        for (String caller : callers) {
            if (!registered.contains(caller) && !rules.unregisteredFacadeCallers().containsKey(caller)) {
                violations.add(caller + " は登録 Facade を呼ぶが登録表に無い（登録するか、理由を付けて除外表へ）");
            }
        }
        for (String exempt : rules.unregisteredFacadeCallers().keySet()) {
            if (!callers.contains(exempt)) {
                violations.add(exempt + " は除外表にあるが登録 Facade を呼んでいない（除外表から消す）");
            }
            if (registered.contains(exempt)) {
                violations.add(exempt + " は登録表と除外表の両方にある");
            }
        }
        return violations;
    }

    static List<String> r1ControllerCallsFacadeNotTxBody(JavaClasses classes, Rules rules) {
        Set<String> txBodies = rules.txBodyClasses();
        Set<String> facades = rules.facades();
        List<String> violations = new ArrayList<>();
        for (Entry e : rules.entries()) {
            if (!classes.contain(e.controller())) {
                violations.add(e.key() + ": Controller が無い");
                continue;
            }
            JavaClass controller = classes.get(e.controller());
            List<JavaMethodCall> calls = callsOfLogical(controller, e.method());
            if (calls.stream().noneMatch(c -> c.getTargetOwner().getName().equals(e.facade()))) {
                violations.add(e.key() + " が " + e.facade() + " を呼んでいない");
            }
            String domain = domainRoot(controller.getPackageName());
            for (JavaMethodCall c : calls) {
                JavaClass owner = c.getTargetOwner();
                String name = owner.getName();
                if (txBodies.contains(name)) {
                    violations.add(e.key() + " が認可を飛ばして tx 本体 " + name + "#" + c.getName() + " を直接呼んでいる");
                } else if (isSameDomainService(owner, domain)) {
                    violations.add(e.key() + " が同ドメインの " + name + "#" + c.getName() + " を直接呼んでいる");
                } else if (facades.contains(name) && !name.equals(e.facade())) {
                    violations.add(e.key() + " が指定外の登録 Facade " + name + " を呼んでいる");
                }
            }
        }
        return violations;
    }

    static List<String> r2FacadeHasNoTransactional(JavaClasses classes, Rules rules) {
        List<String> violations = new ArrayList<>();
        for (String name : rules.facades()) {
            if (!classes.contain(name)) {
                violations.add(name + ": Facade が無い");
                continue;
            }
            JavaClass facade = classes.get(name);
            if (isTransactional(facade)) {
                violations.add(name + " のクラスに @Transactional がある");
            }
            for (JavaMethod m : facade.getMethods()) {
                if (isTransactional(m)) {
                    violations.add(m.getFullName() + " に @Transactional がある");
                }
            }
        }
        return violations;
    }

    static List<String> r3FacadePublicMethodsReachAuthz(JavaClasses classes, Rules rules) {
        List<String> violations = new ArrayList<>();
        Set<JavaMethod> checked = new LinkedHashSet<>();
        for (String name : rules.facades()) {
            if (!classes.contain(name)) {
                violations.add(name + ": Facade が無い");
                continue;
            }
            JavaClass facade = classes.get(name);
            // 継承した public メソッドも含める（子がオーバーライド済みの親宣言・Object 由来・抽象・合成は除く）
            List<JavaMethod> publicMethods = new ArrayList<>(effectivePublicMethods(facade));
            // 登録 Controller が実際に呼ぶ Facade のメソッド（解決先の宣言所有型で検査する）
            for (Entry e : rules.entries()) {
                if (!e.facade().equals(name) || !classes.contain(e.controller())) {
                    continue;
                }
                for (JavaMethodCall call : callsOfLogical(classes.get(e.controller()), e.method())) {
                    if (!call.getTargetOwner().getName().equals(name)) {
                        continue;
                    }
                    call.getTarget().resolveMember()
                            .filter(m -> !m.getOwner().isEquivalentTo(Object.class))
                            .filter(m -> !publicMethods.contains(m))
                            .ifPresent(publicMethods::add);
                }
            }
            if (publicMethods.isEmpty()) {
                violations.add(name + " に public メソッドが無い");
            }
            for (JavaMethod m : publicMethods) {
                if (!checked.add(m)) {
                    continue;
                }
                if (!reachesAuthorization(facade, m, 2, rules.authzClasses())) {
                    violations.add(m.getFullName() + " は認可クラスへ届かない（認可が空洞化している）");
                }
            }
        }
        return violations;
    }

    static List<String> r4TxBodiesDoNotReachAuthz(JavaClasses classes, Rules rules) {
        List<String> violations = new ArrayList<>();
        // CLASS: クラスごと認可クラスに依存しない
        Set<String> checkedClass = new LinkedHashSet<>();
        for (List<TxBody> bodies : rules.txBodiesByFacade().values()) {
            for (TxBody body : bodies) {
                if (body.mode() != TxMode.CLASS || !checkedClass.add(body.fqn())) {
                    continue;
                }
                if (!classes.contain(body.fqn())) {
                    violations.add(body.fqn() + ": tx 本体が無い");
                    continue;
                }
                classes.get(body.fqn()).getDirectDependenciesFromSelf().stream()
                        .filter(d -> rules.authzClasses().contains(d.getTargetClass().getName()))
                        .map(d -> body.fqn() + " → " + d.getTargetClass().getName() + "（" + d.getDescription() + "）")
                        .distinct()
                        .forEach(violations::add);
            }
        }
        // 登録メソッドごと: Facade から呼ばれる tx 本体のメソッドを集め、METHOD は認可へ届かないことを見る
        for (Entry e : rules.entries()) {
            if (!classes.contain(e.controller()) || !classes.contain(e.facade())) {
                continue;
            }
            JavaClass facade = classes.get(e.facade());
            Set<JavaMethod> reached = new LinkedHashSet<>();
            for (JavaMethodCall call : callsOfLogical(classes.get(e.controller()), e.method())) {
                if (!call.getTargetOwner().getName().equals(e.facade())) {
                    continue;
                }
                call.getTarget().resolveMember().ifPresent(fm -> collectCallsFromFacade(facade, fm, reached));
            }
            checkR4FacadeTargets(facade, reached, e.key(), rules, violations);
        }
        return violations;
    }

    static List<String> r4InternalFacadeTxBodiesDoNotReachAuthz(JavaMethod entry, Rules rules) {
        JavaClass facade = entry.getOwner();
        Set<JavaMethod> reached = new LinkedHashSet<>();
        collectCallsFromFacade(facade, entry, reached);
        List<String> violations = new ArrayList<>();
        checkR4FacadeTargets(facade, reached, entry.getFullName(), rules, violations);
        return violations;
    }

    private static void checkR4FacadeTargets(JavaClass facade, Set<JavaMethod> reached, String entry,
            Rules rules, List<String> violations) {
        List<TxBody> bodies = rules.txBodiesByFacade().getOrDefault(facade.getName(), List.of());
        Map<String, TxMode> modeByClass = new LinkedHashMap<>();
        bodies.forEach(b -> modeByClass.put(b.fqn(), b.mode()));
        String facadeDomain = domainRoot(facade.getPackageName());
        boolean anyTxBody = false;
        for (JavaMethod target : reached) {
            JavaClass owner = target.getOwner();
            TxMode mode = modeByClass.get(owner.getName());
            if (mode == null) {
                if (isSameDomainService(owner, facadeDomain)) {
                    violations.add(entry + ": " + facade.getName() + " が tx 本体の表に無い同ドメインの "
                            + target.getFullName() + " を呼んでいる（tx 本体として登録する）");
                }
                continue;
            }
            anyTxBody = true;
            if (mode == TxMode.METHOD
                    && reachesAuthorization(owner, target, 3, rules.authzClasses())) {
                violations.add(entry + ": tx 本体 " + target.getFullName() + " が認可クラスへ届く");
            }
        }
        if (!anyTxBody) {
            violations.add(entry + ": " + facade.getName() + " が tx 本体を呼んでいない（検査が空振りする）");
        }
    }

    static List<String> r5NoAuthzMarkers(JavaClasses classes, Rules rules) {
        List<String> violations = new ArrayList<>();
        for (Entry e : rules.entries()) {
            if (!classes.contain(e.controller())) {
                continue;
            }
            for (JavaMethod m : logicalMethods(classes.get(e.controller()), e.method())) {
                if (m.isAnnotatedWith(AuthorizedInService.class)) {
                    violations.add(m.getFullName() + " に @AuthorizedInService が残っている");
                }
                if (m.isAnnotatedWith(SelfScopedEndpoint.class)) {
                    violations.add(m.getFullName() + " に @SelfScopedEndpoint が付いている");
                }
            }
        }
        return violations;
    }

    static List<String> r6ThrowFormOnlyInAllowlist(JavaClasses classes, Rules rules) {
        Set<String> scanned = new LinkedHashSet<>(rules.facades());
        rules.txBodiesByFacade().values().stream().flatMap(List::stream)
                .filter(b -> b.mode() == TxMode.CLASS).map(TxBody::fqn).forEach(scanned::add);
        Map<String, List<String>> found = new LinkedHashMap<>();
        for (String name : scanned) {
            if (!classes.contain(name)) {
                continue;
            }
            for (JavaMethod m : classes.get(name).getMethods()) {
                for (JavaMethodCall call : m.getMethodCallsFromSelf()) {
                    if (call.getTargetOwner().getName().equals(rules.throwFormOwner()) && isThrowForm(call)) {
                        found.computeIfAbsent(name + "#" + logicalName(m), k -> new ArrayList<>())
                                .add(call.getName() + "（行 " + call.getLineNumber() + "）");
                    }
                }
            }
        }
        List<String> violations = new ArrayList<>();
        found.forEach((key, calls) -> {
            if (!rules.throwFormAllowlist().containsKey(key)) {
                violations.add(key + " が throw 形 " + calls + " を直接呼んでいる（越境を 403 で返すと実在が割れる。"
                        + "Gate か boolean 形へ寄せるか、理由を付けて許可リストへ）");
            }
        });
        for (String key : rules.throwFormAllowlist().keySet()) {
            if (!found.containsKey(key)) {
                violations.add(key + " は許可リストにあるが throw 形を呼んでいない（許可リストから消す）");
            }
        }
        return violations;
    }

    static List<String> r7FacadeNaming(Rules rules) {
        List<String> violations = new ArrayList<>();
        for (String name : rules.facades()) {
            String simple = name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1);
            if (!simple.endsWith("Facade") || simple.endsWith("AccessService") || simple.endsWith("AccessGuard")
                    || simple.endsWith("AccessGate")) {
                violations.add(name + " の名前が *Facade でない（*AccessService/*AccessGuard/*AccessGate は認可シグナル扱いになる）");
            }
        }
        return violations;
    }

    static List<String> blankReasons(Rules rules) {
        List<String> violations = new ArrayList<>();
        rules.throwFormAllowlist().forEach((k, v) -> {
            if (v == null || v.isBlank()) {
                violations.add("R6 の許可リスト " + k + " に理由が無い");
            }
        });
        rules.unregisteredFacadeCallers().forEach((k, v) -> {
            if (v == null || v.isBlank()) {
                violations.add("除外表 " + k + " に理由が無い");
            }
        });
        return violations;
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** ラムダ（{@code lambda$create$0}）は囲むメソッド名（{@code create}）に寄せる。 */
    static String logicalName(JavaMethod m) {
        String name = m.getName();
        if (name.startsWith("lambda$")) {
            String[] parts = name.split("\\$");
            if (parts.length >= 2) {
                return parts[1];
            }
        }
        return name;
    }

    /** 同名のメソッド（オーバーロード）とそのラムダ。 */
    private static List<JavaMethod> logicalMethods(JavaClass owner, String name) {
        return owner.getMethods().stream().filter(m -> logicalName(m).equals(name)).toList();
    }

    private static List<JavaMethodCall> callsOfLogical(JavaClass owner, String name) {
        List<JavaMethodCall> calls = new ArrayList<>();
        logicalMethods(owner, name).forEach(m -> calls.addAll(m.getMethodCallsFromSelf()));
        return calls;
    }

    /** method 自身と、そのラムダ（{@code lambda$<name>$N}）からの呼び出し。 */
    private static List<JavaMethodCall> callsWithLambdas(JavaClass owner, JavaMethod method) {
        List<JavaMethodCall> calls = new ArrayList<>(method.getMethodCallsFromSelf());
        for (JavaMethod m : owner.getMethods()) {
            if (m.getName().startsWith("lambda$" + method.getName() + "$")) {
                calls.addAll(m.getMethodCallsFromSelf());
            }
        }
        return calls;
    }

    /**
     * Facade が外へ公開する public メソッドのうち、シグネチャ（名前＋引数型）ごとに継承階層で最も子側の
     * 有効な実装だけを返す。子がオーバーライド済みの親クラス・interface の宣言は呼ばれないので除外する。
     * Object 由来と、選んだ結果が抽象・合成のものは除く。総称 override の bridge は親の消去後シグネチャを
     * 隠すため、合成メソッドも遮蔽判定には残し、返す結果からだけ除く。
     */
    static List<JavaMethod> effectivePublicMethods(JavaClass facade) {
        Map<String, List<JavaMethod>> bySignature = new LinkedHashMap<>();
        for (JavaMethod m : facade.getAllMethods()) {
            if (!m.getModifiers().contains(JavaModifier.PUBLIC)
                    || m.getOwner().isEquivalentTo(Object.class)) {
                continue;
            }
            String signature = m.getName() + m.getRawParameterTypes().stream()
                    .map(JavaClass::getName).toList();
            bySignature.computeIfAbsent(signature, k -> new ArrayList<>()).add(m);
        }
        List<JavaMethod> result = new ArrayList<>();
        for (List<JavaMethod> candidates : bySignature.values()) {
            List<JavaMethod> pool = candidates;
            // クラス上の実装は interface の default より優先する
            if (pool.stream().anyMatch(m -> !m.getOwner().isInterface())) {
                pool = pool.stream().filter(m -> !m.getOwner().isInterface()).toList();
            }
            // より子側の型が同じシグネチャを宣言していれば、その親宣言は隠される
            for (JavaMethod m : pool) {
                boolean hidden = pool.stream().anyMatch(o -> o != m
                        && !o.getOwner().equals(m.getOwner())
                        && o.getOwner().isAssignableTo(m.getOwner().getName()));
                if (!hidden && !m.getModifiers().contains(JavaModifier.ABSTRACT)
                        && !m.getModifiers().contains(JavaModifier.SYNTHETIC)) {
                    result.add(m);
                }
            }
        }
        return result;
    }

    /**
     * method から認可クラスへ届くか。幅優先で探索し、メソッドごとに最初（= 最小深さ）の到達だけを展開するため、
     * 長い経路を先に辿って短い経路を捨てることがない。同クラス内の呼び出し（継承メソッドは宣言所有型を辿る）だけを追う。
     */
    private static boolean reachesAuthorization(JavaClass root, JavaMethod method, int maxDepth,
            Set<String> authzClasses) {
        return bfsReaches(method, maxDepth,
                current -> callsWithLambdas(current.getOwner(), current).stream()
                        .anyMatch(call -> authzClasses.contains(call.getTargetOwner().getName())),
                current -> {
                    List<JavaMethod> callees = new ArrayList<>();
                    for (JavaMethodCall call : callsWithLambdas(current.getOwner(), current)) {
                        Optional<JavaMethod> resolved = call.getTarget().resolveMember();
                        if (resolved.isPresent() && isSameClassCall(root, current, call, resolved.get())) {
                            callees.add(resolved.get());
                        }
                    }
                    return callees;
                });
    }

    /**
     * 探索ロジック本体（グラフ走査のみ）。ノードごとに最初（= 最小深さ）の到達だけを展開する幅優先探索。
     * 呼び先の列挙順（{@code callees} の返す順）に結果が依存しないことを、順序を明示した入力で検証できるよう切り出している。
     *
     * @param directlyAuthz そのノード自身が認可クラスを呼ぶか
     * @param callees       そのノードの呼び先（同クラス内）
     */
    static <N> boolean bfsReaches(N start, int maxDepth, java.util.function.Predicate<N> directlyAuthz,
            java.util.function.Function<N, List<N>> callees) {
        Set<N> visited = new LinkedHashSet<>();
        List<N> frontier = new ArrayList<>(List.of(start));
        visited.add(start);
        for (int depth = 0; depth <= maxDepth && !frontier.isEmpty(); depth++) {
            List<N> next = new ArrayList<>();
            for (N current : frontier) {
                if (directlyAuthz.test(current)) {
                    return true;
                }
                if (depth == maxDepth) {
                    continue;
                }
                for (N callee : callees.apply(current)) {
                    if (visited.add(callee)) {
                        next.add(callee);
                    }
                }
            }
            frontier = next;
        }
        return false;
    }

    private static boolean isSameClassCall(JavaClass root, JavaMethod current, JavaMethodCall call, JavaMethod resolved) {
        return call.getTargetOwner().equals(root) || call.getTargetOwner().equals(current.getOwner())
                || resolved.getOwner().equals(current.getOwner());
    }

    /** Facade のメソッド（と同クラスのメソッド・ラムダを深さ 2 まで、幅優先）から呼ばれる、他クラスのメソッドを集める。 */
    private static void collectCallsFromFacade(JavaClass facade, JavaMethod method, Set<JavaMethod> out) {
        Set<JavaMethod> visited = new LinkedHashSet<>();
        List<JavaMethod> frontier = new ArrayList<>(List.of(method));
        visited.add(method);
        for (int depth = 0; depth <= 2 && !frontier.isEmpty(); depth++) {
            List<JavaMethod> next = new ArrayList<>();
            for (JavaMethod current : frontier) {
                for (JavaMethodCall call : callsWithLambdas(current.getOwner(), current)) {
                    Optional<JavaMethod> resolved = call.getTarget().resolveMember();
                    if (resolved.isEmpty()) {
                        continue;
                    }
                    if (isSameClassCall(facade, current, call, resolved.get())) {
                        if (depth < 2 && visited.add(resolved.get())) {
                            next.add(resolved.get());
                        }
                    } else {
                        out.add(resolved.get());
                    }
                }
            }
            frontier = next;
        }
    }

    /** throw 形 = {@code check*} で戻り値が void のメソッド。 */
    private static boolean isThrowForm(JavaMethodCall call) {
        return call.getName().startsWith("check")
                && call.getTarget().getRawReturnType().getName().equals("void");
    }

    /** パッケージ末尾の controller / service を落としたドメインの根（例: com.mannschaft.app.shift）。 */
    static String domainRoot(String packageName) {
        for (String suffix : List.of(".controller", ".service")) {
            int i = packageName.lastIndexOf(suffix);
            if (i > 0 && (i + suffix.length() == packageName.length() || packageName.charAt(i + suffix.length()) == '.')) {
                return packageName.substring(0, i);
            }
        }
        return packageName;
    }

    private static boolean isSameDomainService(JavaClass owner, String domain) {
        String pkg = owner.getPackageName();
        return (pkg.equals(domain) || pkg.startsWith(domain + "."))
                && owner.getSimpleName().endsWith("Service")
                && !owner.getSimpleName().endsWith("Facade");
    }

    private static boolean isTransactional(JavaClass c) {
        return c.isAnnotatedWith(org.springframework.transaction.annotation.Transactional.class)
                || c.isMetaAnnotatedWith(org.springframework.transaction.annotation.Transactional.class)
                || c.isAnnotatedWith(jakarta.transaction.Transactional.class);
    }

    private static boolean isTransactional(JavaMethod m) {
        return m.isAnnotatedWith(org.springframework.transaction.annotation.Transactional.class)
                || m.isMetaAnnotatedWith(org.springframework.transaction.annotation.Transactional.class)
                || m.isAnnotatedWith(jakarta.transaction.Transactional.class);
    }
}
