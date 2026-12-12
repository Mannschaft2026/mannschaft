package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.service.CirculationService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.dashboard.dto.ActionRequiredSummaryResponse;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationQueryService;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.service.ScheduleAttendanceService;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.service.SurveyService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * F22.1 第二波: 統合「要対応」集計のファサード（dashboard ドメイン）。
 *
 * <p>回覧板（circulation）・アンケート（survey）・出席確認（schedule attendance）・確認通知
 * （notification.confirmable、CMP-261002-1602）の 4 ドメインを跨ぐ <b>読み取り集計</b>を 1 つのレスポンスに集約する。各ドメインの Service メソッドを呼び、
 * 各メソッド内で per-scope 認可が必ず適用される（集計バイパス禁止）。ファサード自身も、
 * エンドポイントの所属検証とは別に、集約の入口で所属検証を通して二重防御する。</p>
 *
 * <p><b>欠陥Z 根治（組織→配下チーム配信）</b>: ORGANIZATION スコープでは、配下チームのみに所属する
 * メンバーも組織発の出欠/アンケートに回答できる必要があるため、入口および survey/attendance の
 * per-scope 認可は {@code checkMembershipOrDescendant}（純 SUPPORTER 除外）を用いる。circulation は
 * 組織→配下チーム配信の対象外であり、従来どおり直接所属の {@code checkMembership} を用いる
 * （配下メンバーの回覧区分は per-recipient ACL に登録が無ければ 0 件＝縮退でなく正しい結果）。</p>
 *
 * <p><b>原則 5 遵守</b>: {@code @Transactional} をドメイン跨ぎにしない。本ファサードはトランザクション
 * 境界を持たず（読み取り集計）、各ドメイン Service の読み取りメソッドを個別に呼ぶだけ。</p>
 *
 * <p><b>確認通知区分（CMP-261002-1602）</b>: 確認通知は受信者行（本人宛て・未除外）そのものが ACL のため、
 * 確認通知の側は認可クラスに依存せず（W3b の tx 本体の規則）、所属の検証は本ファサードの入口が担う。
 * 確認通知の側は COUNT とスカラー投影だけを返し、並行実行の中で遅延読み込みをしない。</p>
 *
 * <p><b>縮退設計</b>: 4 区分を {@link CompletableFuture} で並行集計し、1 ドメインが例外を投げても
 * 当該区分のみ 0 件に縮退し、他区分は返す（02 §3.4 / 04 §5.3）。例外は握り潰さずログに出す
 * （対処療法禁止: 症状を隠さない）。</p>
 *
 * <p>設計書: docs/features/F22.1_swipe_scope_dashboard/02_api_design.md §3.4 /
 * 04_widgets.md §5</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScopeActionRequiredFacade {

    private final CirculationService circulationService;
    private final SurveyService surveyService;
    private final ScheduleAttendanceService scheduleAttendanceService;
    private final AccessControlService accessControlService;
    /** CMP-261002-1602: 確認通知（未確認）区分の材料（ドメイン間は Service 経由）。 */
    private final ConfirmableNotificationQueryService confirmableNotificationQueryService;
    /**
     * CMP-261124-0159: チームの中身を読む共通の門（親チーム上限）。ダッシュボードの集約（{@link DashboardService}）は
     * コンストラクタ署名が凍結ストア（D-3 / D-5）の照合キーに含まれるため、注入済みの本ファサードから門を受け取る
     * （{@link #checkScopeContentAccess}。{@code SurveyService#draftAccessGate} と同じ型）。
     */
    private final ScopeContentAccessGate scopeContentAccessGate;
    /** CMP-261124-0159: 個人ダッシュボードの TODO から親チーム上限で除くものの判定（todo ドメインの照会 Service）。 */
    private final com.mannschaft.app.todo.service.TodoTeamContentCapQueryService todoTeamContentCapQueryService;
    /** CMP-261124-0159: 個人ダッシュボードの「自分の投稿」から閲覧できなくなったチームの投稿を除く照会（timeline ドメイン）。 */
    private final com.mannschaft.app.timeline.service.TimelineOwnPostContentCapQueryService timelineOwnPostContentCapQueryService;
    /**
     * CMP-261124-0159 PR-N: 個人ダッシュボードのお知らせ欄（最新 5 件・未読件数・総件数・詳細一覧・挨拶の未読件数）から、
     * 送り元が非公開チームで正式メンバー未満の通知を外す（通知一覧と同じ述語。F00 §20.3.1）。{@link DashboardService} と
     * {@code DashboardController} は注入を変えられない（凍結ストアの照合キー）ため本ファサードを経由する。
     */
    private final com.mannschaft.app.notification.service.NotificationService notificationService;
    private final com.mannschaft.app.notification.service.NotificationTeamContentCap notificationTeamContentCap;

    /** 各区分の直近アイテム最大件数（04 §5.1: 直近 3 件）。 */
    private static final int RECENT_ITEM_LIMIT = 3;
    private static final int CANDIDATE_BATCH_SIZE = 1000;

    /**
     * ダッシュボード集約（チーム・組織ダッシュボード）の読み取り入口の門（CMP-261124-0159・AC-0159-23）。
     *
     * <p>{@link ScopeContentAccessGate#checkScopeContentAccess} への委譲（判定は門そのもの。二つ目の判定器を作らない）。
     * {@link DashboardService} はコンストラクタ署名が凍結ストア（D-3 / D-5）の照合キーに含まれ門を注入できないため、
     * 注入済みの本ファサードを経由する。拒否は {@code checkMembership} の部外者拒否と同一の 403（COMMON_002）。</p>
     */
    public void checkScopeContentAccess(Long userId, Long scopeId, String scopeType) {
        scopeContentAccessGate.checkScopeContentAccess(userId, scopeId, scopeType);
    }

    /**
     * 個人ダッシュボードの「自分の TODO」の表示候補（TODO ID）のうち、所属チームで親チーム上限を越えるもの
     * （CMP-261124-0159・AC-0159-23。todo ドメインの照会 Service への委譲）。
     *
     * <p>表示候補として取得した行の ID をそのまま渡し、同じ行のチーム ID で 1 回だけ判定する（状態で引き直さないため、途中で
     * 完了した TODO も除外から漏れない）。呼び出し側は除外後の同じ集合から一覧と件数を出す。
     * {@link DashboardService} は注入を変えられない（凍結ストアの照合キー）ため本ファサードを経由する。</p>
     */
    public Set<Long> findTodoIdsBeyondTeamContentCap(Long userId, java.util.Collection<Long> candidateTodoIds) {
        return todoTeamContentCapQueryService.findTodoIdsBeyondTeamContentCap(userId, candidateTodoIds);
    }

    /**
     * 複数チームのうち、閲覧者が親チーム上限を越えるチーム ID（{@link ScopeContentAccessGate#findTeamIdsBeyondContentCap}
     * への委譲。判定は門そのもの。CMP-261124-0159・AC-0159-23）。個人ダッシュボードの直近予定のシフト（チームが本人に
     * 割り当てた勤務）を、集計前にまとめて除くために使う。
     */
    public Set<Long> findShiftTeamIdsBeyondContentCap(Long userId, java.util.Collection<Long> teamIds) {
        // シフトはプラットフォーム権限の短絡を認めない機能で、割り当ては現在の在籍を保証しないため、
        // SYSTEM_ADMIN の上限免除をしない区分 (b)（CMP-261124-0159 PR-SA・F00 §20.2 規則 6）
        return scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId, teamIds);
    }

    /**
     * 自分の最新投稿（新しい順に最大 {@code limit} 件）。閲覧できなくなったチーム（親チーム上限を越えるチーム）への投稿は
     * 件数の制限より前に除く（CMP-261124-0159・AC-0159-23。timeline ドメインの照会 Service への委譲）。
     * 個人ダッシュボードの一括取得と {@code GET /dashboard/my-posts} が共有する。
     */
    public List<java.util.Map<String, Object>> findOwnRecentPostsWithinTeamContentCap(Long userId, int limit) {
        return timelineOwnPostContentCapQueryService.findOwnRecentPostsWithinTeamContentCap(userId, limit);
    }

    /**
     * 個人ダッシュボードのお知らせ欄から外す送り元チーム（CMP-261124-0159 PR-N・F00 §20.3.1・AC-0159-39）。
     * 本人宛ての通知の送り元のうち、非公開チームで本人が正式メンバー以上でないチーム（門の一括版 1 回）。
     * 空なら呼び出し側は従来の取得をそのまま使う。
     */
    public Set<Long> findHiddenNotificationTeamIds(Long userId) {
        return notificationTeamContentCap.findHiddenTeamIds(userId);
    }

    /**
     * 個人ダッシュボードのお知らせ欄の件数から、指定チームの通知を除いた件数（CMP-261124-0159 PR-N）。
     *
     * @param isRead 既読状態（null なら総件数、false なら未読件数）
     */
    public long countPersonalNoticesExcludingTeams(Long userId, Boolean isRead, Set<Long> hiddenTeamIds) {
        return notificationService.countExcludingTeams(userId, isRead, hiddenTeamIds);
    }

    /**
     * 個人ダッシュボードのお知らせ欄の通知（新しい順）から、指定チームの通知を除いたもの（CMP-261124-0159 PR-N）。
     *
     * @param isRead 既読状態（null なら両方、false なら未読のみ）
     */
    public org.springframework.data.domain.Page<com.mannschaft.app.notification.dto.NotificationResponse>
            listPersonalNoticesExcludingTeams(Long userId, Boolean isRead, Set<Long> hiddenTeamIds, int limit) {
        return notificationService.listExcludingTeams(userId, isRead, hiddenTeamIds,
                org.springframework.data.domain.PageRequest.of(0, limit));
    }

    /** 空scopeの集計だけを省く候補集合。実データ取得と認可は従来のfacadeを使う。 */
    public Set<ScopeKey> findCandidateScopes(Long userId, Set<Long> teamIds, Set<Long> orgIds) {
        Set<ScopeKey> all = new LinkedHashSet<>();
        teamIds.forEach(id -> all.add(new ScopeKey("TEAM", id)));
        orgIds.forEach(id -> all.add(new ScopeKey("ORGANIZATION", id)));
        Set<ScopeKey> candidates = new LinkedHashSet<>();
        candidates.addAll(candidateScopes(all, "circulation",
                (type, ids) -> circulationService.findUnconfirmedScopeIds(type, ids, userId)));
        candidates.addAll(candidateScopes(all, "survey",
                (type, ids) -> surveyService.findUnansweredScopeIds(type, ids, userId)));
        candidates.addAll(candidateScopes(all, "attendance",
                (type, ids) -> scheduleAttendanceService.findUnansweredScopeIds(type, ids, userId)));
        candidates.addAll(candidateScopes(all, "confirmable",
                (type, ids) -> confirmableNotificationQueryService.findUnconfirmedScopeIds(type, ids, userId)));
        return candidates;
    }

    private Set<ScopeKey> candidateScopes(Set<ScopeKey> all, String domain,
            BiFunction<String, List<Long>, List<Long>> query) {
        Set<ScopeKey> result = new LinkedHashSet<>();
        try {
            for (String type : List.of("TEAM", "ORGANIZATION")) {
                List<Long> ids = all.stream().filter(scope -> type.equals(scope.scopeType()))
                        .map(ScopeKey::scopeId).toList();
                for (int offset = 0; offset < ids.size(); offset += CANDIDATE_BATCH_SIZE) {
                    List<Long> chunk = ids.subList(offset, Math.min(offset + CANDIDATE_BATCH_SIZE, ids.size()));
                    query.apply(type, chunk).forEach(id -> result.add(new ScopeKey(type, id)));
                }
            }
            return result;
        } catch (RuntimeException ex) {
            // 一部chunkの成功を確定ゼロと扱わず、当該domainは元の全所属を従来経路へ渡す。
            log.warn("ScopeActionRequiredFacade: '{}' の候補取得に失敗。元の全所属で集計します。", domain, ex);
            return all;
        }
    }

    /**
     * 指定スコープ・ユーザーの統合「要対応」集計を取得する。
     *
     * @param userId    閲覧ユーザー ID
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @return 統合「要対応」集計レスポンス
     */
    public ActionRequiredSummaryResponse getActionRequired(Long userId, String scopeType, Long scopeId) {
        // 集約の入口で所属検証（各ドメイン Service 内でも再度 checkMembershipOrDescendant される＝二重防御）。
        // 配信＝受信権 統一: 集約入口は単一コンテンツではないため広め（includeSupporters=true）で通す。
        // トグル ON で配信された出欠/アンケに回答できる配下 SUPPORTER も入口で弾かれないようにする。
        // per-content の絞りは各未回答クエリ（buildAttendance/buildSurvey）が userId の materialize 済み行で
        // 自然に効くため、過小排除も漏洩も起きない（母集団外ユーザーは未回答 0 件になる）。
        accessControlService.checkMembershipOrDescendant(userId, scopeId, scopeType, true);
        // CMP-261124-0159（AC-0159-23）: 非公開チームの「要対応」は正式メンバー以上にだけ見せる。上限を越える在籍者
        // （是正前のサポーター等）への拒否は、入口の所属検証が部外者に返すのと同一の 403（COMMON_002）にする。
        // 閲覧者本人の読み取り（区分 (a)）: 入口の所属検証を通過した SYSTEM_ADMIN は上限の対象外（F00 §20.2 規則 6・PR-SA）
        if ("TEAM".equals(scopeType)
                && scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        CompletableFuture<ActionRequiredSummaryResponse.CirculationSection> circulationFuture =
                CompletableFuture.supplyAsync(() -> buildCirculation(userId, scopeType, scopeId));
        CompletableFuture<ActionRequiredSummaryResponse.SurveySection> surveyFuture =
                CompletableFuture.supplyAsync(() -> buildSurvey(userId, scopeType, scopeId));
        CompletableFuture<ActionRequiredSummaryResponse.AttendanceSection> attendanceFuture =
                CompletableFuture.supplyAsync(() -> buildAttendance(userId, scopeType, scopeId));
        CompletableFuture<ActionRequiredSummaryResponse.ConfirmableSection> confirmableFuture =
                CompletableFuture.supplyAsync(() -> buildConfirmable(userId, scopeType, scopeId));

        ActionRequiredSummaryResponse.CirculationSection circulation =
                join(circulationFuture, "circulation", emptyCirculation());
        ActionRequiredSummaryResponse.SurveySection survey =
                join(surveyFuture, "survey", emptySurvey());
        ActionRequiredSummaryResponse.AttendanceSection attendance =
                join(attendanceFuture, "attendance", emptyAttendance());
        ActionRequiredSummaryResponse.ConfirmableSection confirmable =
                join(confirmableFuture, "confirmable", emptyConfirmable());

        long total = circulation.unconfirmedCount()
                + survey.unansweredCount()
                + attendance.unansweredCount()
                + confirmable.unconfirmedCount();

        return ActionRequiredSummaryResponse.builder()
                .circulation(circulation)
                .survey(survey)
                .attendance(attendance)
                .confirmable(confirmable)
                .totalActionCount(total)
                .build();
    }

    // ─────────────────────────────────────────────
    // 区分別ビルダー（各ドメイン Service 呼び出し・per-scope 認可は Service 内で実施）
    // ─────────────────────────────────────────────

    private ActionRequiredSummaryResponse.CirculationSection buildCirculation(
            Long userId, String scopeType, Long scopeId) {
        CirculationService.UnconfirmedCirculations result =
                circulationService.getUnconfirmedForUserInScope(scopeType, scopeId, userId, RECENT_ITEM_LIMIT);
        List<ActionRequiredSummaryResponse.CirculationItem> items = result.items().stream()
                .map(this::toCirculationItem)
                .toList();
        return ActionRequiredSummaryResponse.CirculationSection.builder()
                .unconfirmedCount(result.unconfirmedCount())
                .items(items)
                .build();
    }

    private ActionRequiredSummaryResponse.SurveySection buildSurvey(
            Long userId, String scopeType, Long scopeId) {
        SurveyService.UnansweredSurveys result =
                surveyService.getUnansweredForUserInScope(scopeType, scopeId, userId, RECENT_ITEM_LIMIT);
        List<ActionRequiredSummaryResponse.SurveyItem> items = result.items().stream()
                .map(this::toSurveyItem)
                .toList();
        return ActionRequiredSummaryResponse.SurveySection.builder()
                .unansweredCount(result.unansweredCount())
                .items(items)
                .build();
    }

    private ActionRequiredSummaryResponse.AttendanceSection buildAttendance(
            Long userId, String scopeType, Long scopeId) {
        ScheduleAttendanceService.UnansweredAttendances result =
                scheduleAttendanceService.getUnansweredForUserInScope(scopeType, scopeId, userId, RECENT_ITEM_LIMIT);
        List<ActionRequiredSummaryResponse.AttendanceItem> items = result.items().stream()
                .map(this::toAttendanceItem)
                .toList();
        return ActionRequiredSummaryResponse.AttendanceSection.builder()
                .unansweredCount(result.unansweredCount())
                .items(items)
                .build();
    }

    private ActionRequiredSummaryResponse.ConfirmableSection buildConfirmable(
            Long userId, String scopeType, Long scopeId) {
        ConfirmableNotificationQueryService.UnconfirmedConfirmables result =
                confirmableNotificationQueryService.getUnconfirmedForUserInScope(
                        scopeType, scopeId, userId, RECENT_ITEM_LIMIT);
        List<ActionRequiredSummaryResponse.ConfirmableItem> items = result.items().stream()
                .map(ScopeActionRequiredFacade::toConfirmableItem)
                .toList();
        return ActionRequiredSummaryResponse.ConfirmableSection.builder()
                .unconfirmedCount(result.unconfirmedCount())
                .items(items)
                .build();
    }

    // ─────────────────────────────────────────────
    // エンティティ → アイテム DTO 変換
    // ─────────────────────────────────────────────

    private ActionRequiredSummaryResponse.CirculationItem toCirculationItem(CirculationDocumentEntity d) {
        return ActionRequiredSummaryResponse.CirculationItem.builder()
                .id(d.getId())
                .title(d.getTitle())
                .circulatedAt(d.getCreatedAt())
                .deadline(d.getDueDate())
                .build();
    }

    private static ActionRequiredSummaryResponse.ConfirmableItem toConfirmableItem(
            ConfirmableNotificationQueryService.UnconfirmedConfirmableItem c) {
        return ActionRequiredSummaryResponse.ConfirmableItem.builder()
                .id(c.id())
                .title(c.title())
                .priority(c.priorityName())
                .deadlineAt(c.deadlineAt())
                .createdAt(c.createdAt())
                .build();
    }

    private ActionRequiredSummaryResponse.SurveyItem toSurveyItem(SurveyEntity s) {
        return ActionRequiredSummaryResponse.SurveyItem.builder()
                .id(s.getId())
                .title(s.getTitle())
                .deadline(s.getExpiresAt())
                .build();
    }

    private ActionRequiredSummaryResponse.AttendanceItem toAttendanceItem(ScheduleEntity s) {
        return ActionRequiredSummaryResponse.AttendanceItem.builder()
                .scheduleId(s.getId())
                .eventTitle(s.getTitle())
                .startsAt(s.getStartAt())
                .build();
    }

    // ─────────────────────────────────────────────
    // 縮退ヘルパー（1 区分の例外を握り潰さずログ＋当該区分のみ 0 件）
    // ─────────────────────────────────────────────

    private <T> T join(CompletableFuture<T> future, String section, T fallback) {
        try {
            return future.get();
        } catch (ExecutionException ex) {
            // 認可例外（COMMON_002 等）はそのまま伝播させたいケースもあるが、
            // 本機能はエンドポイント入口で checkMembership 済みのため、
            // ここに来る例外は当該ドメインの一時障害とみなし、当該区分のみ縮退する。
            log.warn("ScopeActionRequiredFacade: '{}' 区分の集計に失敗。当該区分を 0 件に縮退します。", section,
                    ex.getCause() != null ? ex.getCause() : ex);
            return fallback;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("ScopeActionRequiredFacade: '{}' 区分の集計が中断されました。0 件に縮退します。", section, ex);
            return fallback;
        }
    }

    private static ActionRequiredSummaryResponse.CirculationSection emptyCirculation() {
        return ActionRequiredSummaryResponse.CirculationSection.builder()
                .unconfirmedCount(0).items(List.of()).build();
    }

    private static ActionRequiredSummaryResponse.SurveySection emptySurvey() {
        return ActionRequiredSummaryResponse.SurveySection.builder()
                .unansweredCount(0).items(List.of()).build();
    }

    private static ActionRequiredSummaryResponse.AttendanceSection emptyAttendance() {
        return ActionRequiredSummaryResponse.AttendanceSection.builder()
                .unansweredCount(0).items(List.of()).build();
    }

    private static ActionRequiredSummaryResponse.ConfirmableSection emptyConfirmable() {
        return ActionRequiredSummaryResponse.ConfirmableSection.builder()
                .unconfirmedCount(0).items(List.of()).build();
    }
}
