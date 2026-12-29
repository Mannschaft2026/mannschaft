package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.auth.service.PendingInviteAdminQueryService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.PendingAggregate;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.config.AsyncConfig;
import com.mannschaft.app.dashboard.dto.AdminActionRequiredResponse;
import com.mannschaft.app.matching.service.MatchingAdminQueryService;
import com.mannschaft.app.payment.service.PaymentAdminQueryService;
import com.mannschaft.app.reservation.service.ReservationAdminQueryService;
import com.mannschaft.app.reservation.service.ReservationManageAccessGate;
import com.mannschaft.app.role.service.InviteIssuerPolicy;
import com.mannschaft.app.shift.service.ShiftManageAccessGate;
import com.mannschaft.app.shift.service.ShiftRequestAdminQueryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * F10.1.1 / P1: 管理者向け横断「承認待ち」集約のファサード（dashboard ドメイン）。
 *
 * <p>メンバー向け {@link ScopeActionRequiredFacade}（「私が回答/確認すべきこと」）とは
 * <b>別 Bean・別クラス・別認可</b>。こちらは「ADMIN/DEPUTY が承認/処理すべき承認タスク」を
 * ドメイン横断で集約する。集約対象ドメインは<b>スコープ別に動的</b>に決まる（設計書 03 §3.2）:</p>
 * <ul>
 *   <li>team: 予約（RESERVATION。予約を管理できる人だけ・CMP-261225-0240）/シフト（SHIFT_REQUEST）/マッチング（MATCHING）</li>
 *   <li>organization: 未収請求（PAYMENT）</li>
 *   <li>共通: 再招待依頼（INVITE_REISSUE）。招待権限者にだけ含める（CMP-261107-1833 PR3）</li>
 * </ul>
 *
 * <p><b>認可</b>: 入口で {@link AccessControlService#checkAdminOrAbove} を必ず通す（二重防御の 1 段目・
 * 設計書 04 §2）。認可違反（COMMON_002）は縮退させず伝播させる。</p>
 *
 * <p><b>縮退（degradation・設計書 03 §4.3）</b>: 各ドメインを {@link CompletableFuture} で並行集計し、
 * 一時障害（{@link DataAccessException} / {@link TimeoutException}）のみ当該ドメインを
 * {@code pending_count=0・items=[]・degraded=true} に縮退し WARN ログ。{@code total_pending} に
 * 縮退分は加算しない（0 件と集計失敗を区別）。認可例外・プログラミングエラー（NPE 等）は
 * <b>握りつぶさず再スロー</b>する（CLAUDE.md 障害対応原則・症状を隠さない）。</p>
 *
 * <p><b>原則 5 遵守</b>: 読み取り集約のため {@code @Transactional} をドメイン跨ぎに張らない。
 * SQL は発行せず、各 Query Service の戻り値（{@link PendingAggregate}）をメモリ合成するのみ。</p>
 *
 * <p><b>先行リリース（戦役 CMP-261201-2347 陣 A3-3）</b>: 予約・シフト・マッチング・支払は範囲外の機能。
 * 範囲外が閉じている間（{@link ExtendedScopeGate#isClosed()}）はそれらの Query Service を呼ばず、
 * 欄そのものを応答から外す（0 件の欄で埋めない）。範囲内の再招待依頼（INVITE_REISSUE）だけが残る。</p>
 *
 * <p>設計書: docs/features/F10.1.1_team_org_admin_console/03_admin_action_required_api.md §4</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminActionRequiredFacade {

    /**
     * 並列集計の実行先。F10.9 サポート閲覧（戦役Z-B）: 共有 ForkJoin プール（引数なしの supplyAsync）には代理閲覧の
     * 文脈と MDC が伝播しないため、文脈を伝播する {@code dashboard-aggregation-pool}（AsyncConfig）を使う。
     * 手組み（{@code @InjectMocks} 等）で注入されないときも、文脈を伝播する共有プールを既定にする。
     */
    private Executor aggregationExecutor = AsyncConfig.contextPropagating(ForkJoinPool.commonPool());

    @Autowired
    void setAggregationExecutor(@Qualifier("dashboard-aggregation-pool") Executor aggregationExecutor) {
        this.aggregationExecutor = aggregationExecutor;
    }

    private final AccessControlService accessControlService;
    private final ReservationAdminQueryService reservationAdminQueryService;
    private final ShiftRequestAdminQueryService shiftRequestAdminQueryService;
    private final ShiftManageAccessGate shiftManageAccessGate;
    /** 予約の欄を出すかの判定（ADMIN と MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN だけ。CMP-261225-0240）。 */
    private final ReservationManageAccessGate reservationManageAccessGate;
    private final MatchingAdminQueryService matchingAdminQueryService;
    private final PaymentAdminQueryService paymentAdminQueryService;
    private final PendingInviteAdminQueryService pendingInviteAdminQueryService;
    private final InviteIssuerPolicy inviteIssuerPolicy;
    private final ExtendedScopeGate extendedScopeGate;

    /**
     * 指定スコープの管理者向け横断「承認待ち」集約を取得する。
     *
     * @param userId      閲覧ユーザー ID（認可主体・パスの scopeId は信用せず本値で判定）
     * @param scopeType   スコープ種別（"TEAM" / "ORGANIZATION"）
     * @param scopeId     スコープ ID（slug 解決済みの内部 ID）
     * @param scopeSlug   スコープ slug（ルート文字列の組み立てに使用）
     * @param previewSize 各ドメインのプレビュー件数（0〜5・呼び出し側でバリデーション済み）
     * @return 横断承認待ち集約レスポンス
     */
    public AdminActionRequiredResponse getAdminActionRequired(
            Long userId, String scopeType, Long scopeId, String scopeSlug, int previewSize) {

        // ① 入口認可（二重防御の 1 段目）。違反は COMMON_002 で伝播（縮退しない）。
        accessControlService.checkAdminOrAbove(userId, scopeId, scopeType);

        // ② スコープ別に有効なドメインのタスクだけを構築（§3.2）。
        List<DomainTask> tasks = buildTasks(userId, scopeType, scopeId, scopeSlug, previewSize);

        // ③ 各タスクを並行実行し、縮退ヘルパーで合成。
        List<CompletableFuture<AdminActionRequiredResponse.DomainSection>> futures = tasks.stream()
                .map(task -> CompletableFuture.supplyAsync(() -> buildSection(task), aggregationExecutor))
                .toList();

        List<AdminActionRequiredResponse.DomainSection> sections = new ArrayList<>();
        long totalPending = 0L;
        for (int i = 0; i < tasks.size(); i++) {
            AdminActionRequiredResponse.DomainSection section = join(futures.get(i), tasks.get(i));
            sections.add(section);
            // 縮退ドメインは total に加算しない（0 件と集計失敗を区別）。
            if (!section.degraded()) {
                totalPending += section.pendingCount();
            }
        }

        return AdminActionRequiredResponse.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .totalPending(totalPending)
                .domains(sections)
                .build();
    }

    // ─────────────────────────────────────────────
    // スコープ別ドメインタスク構築（§3.2）
    // ─────────────────────────────────────────────

    private List<DomainTask> buildTasks(Long userId, String scopeType, Long scopeId, String scopeSlug,
                                        int previewSize) {
        List<DomainTask> tasks = new ArrayList<>();
        if (extendedScopeGate.isOpen()) {
            tasks.addAll(scopeTasks(userId, scopeType, scopeId, scopeSlug, previewSize));
        } else {
            // 範囲外（予約・シフト・マッチング・支払）が閉じている間は Query Service を呼ばず、欄も出さない（陣 A3-3）。
            // スコープ種別の妥当性検査（未対応は IllegalArgumentException）だけは開いているときと揃える。
            requireSupportedScope(scopeType);
        }
        // 再招待依頼（INVITE_REISSUE）は招待権限者（ADMIN、または INVITE_MEMBERS を持つ DEPUTY_ADMIN）にだけ含める
        // （CMP-261107-1833 PR3 設計 b・i）。権限の無い DEPUTY には欄も件数も出さない。
        if (inviteIssuerPolicy.canIssue(userId, scopeId, scopeType)) {
            String route = PendingInviteAdminQueryService.reissueRequestsRoute(scopeType, scopeSlug);
            tasks.add(new DomainTask("INVITE_REISSUE", route,
                    () -> pendingInviteAdminQueryService.reissueRequestsFor(scopeType, scopeId, scopeSlug, previewSize)));
        }
        return tasks;
    }

    private List<DomainTask> scopeTasks(Long userId, String scopeType, Long scopeId, String scopeSlug,
                                        int previewSize) {
        if ("TEAM".equals(scopeType)) {
            List<DomainTask> teamTasks = new ArrayList<>();
            // 予約の欄・件数は、予約を管理できる人（ADMIN と MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN）にだけ出す
            // （CMP-261225-0240。シフトの欄と同じく、できない人には欄も件数も出さず集計もしない）。
            // 本クラスはトランザクションを持たないので、門をここで評価してよい（D-3T）。
            if (reservationManageAccessGate.canManage(userId, scopeId)) {
                teamTasks.add(new DomainTask("RESERVATION",
                        "/teams/" + scopeSlug + "/admin/reservations?status=PENDING",
                        () -> reservationAdminQueryService.pendingForTeam(scopeId, scopeSlug, previewSize)));
            }
            // シフト希望の欄・件数は、シフトの閲覧を許された人（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN、
            // または閲覧切替 ON の DEPUTY_ADMIN）にだけ出す。許されない DEPUTY には欄も件数も出さない
            // （CMP-261125-2114。ダッシュボードそのものは入口認可どおり見られる）。
            if (shiftManageAccessGate.canView(userId, scopeId)) {
                teamTasks.add(new DomainTask("SHIFT_REQUEST",
                        "/teams/" + scopeSlug + "/shifts",
                        () -> shiftRequestAdminQueryService.pendingForTeam(scopeId, scopeSlug, previewSize)));
            }
            teamTasks.add(new DomainTask("MATCHING",
                    "/teams/" + scopeSlug + "/admin/matching?tab=received",
                    () -> matchingAdminQueryService.pendingReceivedForTeam(scopeId, scopeSlug, previewSize)));
            return teamTasks;
        }
        if ("ORGANIZATION".equals(scopeType)) {
            return List.of(
                    new DomainTask("PAYMENT",
                            "/organizations/" + scopeSlug + "/payment-requests?status=UNSETTLED",
                            () -> paymentAdminQueryService.unsettledForOrg(scopeId, scopeSlug, previewSize))
            );
        }
        throw new IllegalArgumentException("未対応のスコープ種別です: " + scopeType);
    }

    private static void requireSupportedScope(String scopeType) {
        if (!"TEAM".equals(scopeType) && !"ORGANIZATION".equals(scopeType)) {
            throw new IllegalArgumentException("未対応のスコープ種別です: " + scopeType);
        }
    }

    private AdminActionRequiredResponse.DomainSection buildSection(DomainTask task) {
        PendingAggregate agg = task.supplier().get();
        // detail_route は要素ごとの個別遷移先（Query Service が id・slug を解決して設定済み）。
        // list_route（status 付き一覧）とは別物（設計書 03 §3.1 / §3.3）。
        List<AdminActionRequiredResponse.PreviewItem> items = agg.items().stream()
                .map(item -> AdminActionRequiredResponse.PreviewItem.builder()
                        .id(item.id())
                        .title(item.title())
                        .requestedBy(item.requestedBy())
                        .requestedAt(item.requestedAt())
                        .detailRoute(item.detailRoute())
                        .build())
                .toList();
        return AdminActionRequiredResponse.DomainSection.builder()
                .domain(task.domain())
                .pendingCount(agg.pendingCount())
                .degraded(false)
                .listRoute(task.listRoute())
                .items(items)
                .build();
    }

    // ─────────────────────────────────────────────
    // 縮退ヘルパー（一時障害のみ縮退・認可/バグは再スロー）
    // ─────────────────────────────────────────────

    private AdminActionRequiredResponse.DomainSection join(
            CompletableFuture<AdminActionRequiredResponse.DomainSection> future, DomainTask task) {
        try {
            return future.get();
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            if (isTransient(cause)) {
                // 一時障害のみ当該ドメインを縮退（degraded=true）。WARN ログ。
                log.warn("AdminActionRequiredFacade: domain '{}' の集計に一時障害が発生。"
                        + "当該ドメインを degraded=true に縮退します。", task.domain(), cause);
                return degradedSection(task);
            }
            // 認可例外（COMMON_002）・プログラミングエラー（NPE 等）は握りつぶさず再スロー。
            throw rethrow(cause);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("AdminActionRequiredFacade: domain '{}' の集計が中断されました。"
                    + "当該ドメインを degraded=true に縮退します。", task.domain(), ex);
            return degradedSection(task);
        }
    }

    /** 一時障害（DB 接続断・SQL タイムアウト・並行集計タイムアウト）か判定する。 */
    private boolean isTransient(Throwable cause) {
        if (cause == null) {
            return false;
        }
        if (cause instanceof DataAccessException || cause instanceof TimeoutException) {
            return true;
        }
        // CompletableFuture が原因をラップした CompletionException は中身を見て判定する。
        if (cause instanceof CompletionException && cause.getCause() != cause) {
            return isTransient(cause.getCause());
        }
        return false;
    }

    private RuntimeException rethrow(Throwable cause) {
        if (cause instanceof RuntimeException re) {
            return re;
        }
        if (cause instanceof Error err) {
            throw err;
        }
        return new CompletionException(cause);
    }

    private AdminActionRequiredResponse.DomainSection degradedSection(DomainTask task) {
        return AdminActionRequiredResponse.DomainSection.builder()
                .domain(task.domain())
                .pendingCount(0L)
                .degraded(true)
                .listRoute(task.listRoute())
                .items(List.of())
                .build();
    }

    /** 1 ドメインの集約タスク（ドメイン名・一覧ルート・集計サプライヤ）。 */
    private record DomainTask(String domain, String listRoute, Supplier<PendingAggregate> supplier) {
    }
}
