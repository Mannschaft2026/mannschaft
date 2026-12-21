package com.mannschaft.app.schedule.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.calendar.CalendarScopeAutoColor;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.schedule.dto.CalendarEntryResponse;
import com.mannschaft.app.schedule.dto.EventCategoryResponse;
import com.mannschaft.app.schedule.dto.ScheduleResponse;
import com.mannschaft.app.schedule.entity.ScheduleAttendanceEntity;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleAttendanceRepository;
import com.mannschaft.app.schedule.repository.ScheduleEventCategoryRepository;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import io.micrometer.core.annotation.Timed;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * スケジュールの取得系・カレンダー集約を担当するサービス。
 *
 * <p>ScheduleService から分割。リファクタリング第6弾（2026-05-17）で
 * 取得系・カレンダー集約ロジックを切り出して責務を分離した。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ScheduleQueryService {

    private static final String SCOPE_TYPE_PERSONAL = "PERSONAL";
    private static final int CALENDAR_SCOPE_CHUNK_SIZE = 1000;

    private final ScheduleRepository scheduleRepository;
    private final NameResolverService nameResolverService;
    private final MembershipService membershipService;
    private final ScheduleEventCategoryRepository categoryRepository;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final ScheduleAttendanceRepository attendanceRepository;
    private final ScheduleTargetService scheduleTargetService;

    /**
     * レイヤー設定（色）の読み取り窓口（F03.19 W1-b）。<b>独自に設定を読むクエリを書かない</b>。
     */
    private final CalendarLayerService calendarLayerService;

    /**
     * 横断カレンダーへの追加合流 SPI（F06.5 §6.2）。schedule 以外のドメイン（例 reflection）が
     * 自前の可視性フィルタを通したカレンダー印を {@code getMyCalendar} の return 直前に合流する。
     * Spring が全 {@link CalendarEnricher} Bean を収集する（実装が無ければ空リスト）。
     */
    private final List<CalendarEnricher> calendarEnrichers;

    /**
     * チームスコープのスケジュール一覧を取得する。
     *
     * <p>F00 認可基盤連携（2026-05-29）: 取得したスケジュールの ID 群を
     * {@link ContentVisibilityChecker#filterAccessible} に通し、閲覧者
     * {@code viewerUserId} が可視なものだけを返す。これにより
     * {@code minViewRole=ADMIN_ONLY} や {@code visibility=CUSTOM_TEMPLATE} の
     * チーム予定が一覧でも詳細 GET と同じ認可で絞り込まれる。</p>
     *
     * @param teamId       チームID
     * @param from         期間開始
     * @param to           期間終了
     * @param viewerUserId 閲覧者ユーザーID
     * @return 閲覧可能なスケジュール一覧
     */
    public List<ScheduleResponse> listTeamSchedules(
            Long teamId, LocalDateTime from, LocalDateTime to, Long viewerUserId) {
        List<ScheduleEntity> schedules = scheduleRepository
                .findCalendarByTeamId(teamId, from, to);
        Set<Long> visibleIds = contentVisibilityChecker.filterAccessible(
                ReferenceType.SCHEDULE, idsOf(schedules), viewerUserId);
        return toVisibleScheduleResponses(schedules, visibleIds, viewerUserId);
    }

    /**
     * 組織スコープのスケジュール一覧を取得する。
     *
     * <p>F00 認可基盤連携（2026-05-29）: {@link #listTeamSchedules} と同様に
     * 可視性フィルタを適用する。</p>
     *
     * @param orgId        組織ID
     * @param from         期間開始
     * @param to           期間終了
     * @param viewerUserId 閲覧者ユーザーID
     * @return 閲覧可能なスケジュール一覧
     */
    public List<ScheduleResponse> listOrgSchedules(
            Long orgId, LocalDateTime from, LocalDateTime to, Long viewerUserId) {
        List<ScheduleEntity> schedules = scheduleRepository
                .findCalendarByOrganizationId(orgId, from, to);
        Set<Long> visibleIds = contentVisibilityChecker.filterAccessible(
                ReferenceType.SCHEDULE, idsOf(schedules), viewerUserId);
        return toVisibleScheduleResponses(schedules, visibleIds, viewerUserId);
    }

    /** スケジュール群の ID 一覧を返す（可視性判定を 1 回の呼び出しにまとめるための材料）。 */
    private List<Long> idsOf(List<ScheduleEntity> schedules) {
        return schedules.stream().map(ScheduleEntity::getId).toList();
    }

    /**
     * チーム/組織スコープのスケジュール群を、判定済みの可視 ID 集合で絞り込み
     * レスポンス DTO に変換する。
     *
     * <p>可視性判定そのものは呼び出し元の public 入口
     * （{@link #listTeamSchedules} / {@link #listOrgSchedules}）が
     * {@link ContentVisibilityChecker#filterAccessible} を 1 回だけ呼んで行う
     * （N+1 を避けるとともに、認可判定を入口に置く）。fail-closed 原則
     * （Resolver 未登録時は空 Set）に従い、集合に無いスケジュールは一切返さない。</p>
     *
     * <p>あわせて {@code myAttendanceStatus}（閲覧者自身の出欠状態）も
     * {@link #fetchMyAttendanceStatusByScheduleId} で 1 クエリバッチ取得し合流する
     * （一覧APIが出欠回答済みでも常に null を返していた欠陥の是正。#2453 後続）。
     * 詳細GET（{@code TeamScheduleController#getSchedule} 等）と同じ意味論
     * （出欠レコード自体が存在しない = null、存在すれば実ステータス文字列）に揃える。</p>
     *
     * @param schedules    取得済みスケジュール（同一スコープ前提）
     * @param visibleIds   閲覧可能と判定されたスケジュール ID 集合
     * @param viewerUserId 閲覧者ユーザーID
     * @return 可視なスケジュールの DTO 一覧（元の並び順を維持）
     */
    private List<ScheduleResponse> toVisibleScheduleResponses(
            List<ScheduleEntity> schedules, Set<Long> visibleIds, Long viewerUserId) {
        if (schedules.isEmpty()) {
            return List.of();
        }
        Map<Long, String> myAttendanceStatusByScheduleId =
                fetchMyAttendanceStatusByScheduleId(idsOf(schedules), viewerUserId);
        List<ScheduleEntity> visibleSchedules = schedules.stream()
                .filter(s -> visibleIds.contains(s.getId()))
                .toList();
        // ANYONE 可視の予定でも名簿は返さない。同一一覧は単一スコープなので所属照会は一度だけ行う。
        boolean revealTargetMembers = !visibleSchedules.isEmpty()
                && scheduleTargetService.isActiveScopeMember(visibleSchedules.get(0), viewerUserId);
        Map<Long, com.mannschaft.app.schedule.dto.ScheduleTargetResponse> targetsByScheduleId =
                scheduleTargetService.responsesForSchedules(visibleSchedules, revealTargetMembers);
        return visibleSchedules.stream()
                .map(s -> toScheduleResponse(s, myAttendanceStatusByScheduleId.get(s.getId()),
                        targetsByScheduleId.get(s.getId())))
                .toList();
    }

    /**
     * スケジュールID群に対する閲覧者自身の出欠状態を 1 クエリでバッチ取得する。
     *
     * <p><b>認可（fail-closed）</b>: userId は常に呼び出し元の {@code viewerUserId} 固定。
     * 他ユーザーの出欠は一切読まない。scheduleIds は呼び出し元（{@link #toVisibleScheduleResponses}）で
     * 既にスコープ内かつ可視性フィルタ済みの ID のみが渡される前提。</p>
     *
     * <p><b>性能</b>: {@link ScheduleAttendanceRepository#findByScheduleIdInAndUserId} を
     * ループ外で 1 本だけ発行する（N+1 回避）。scheduleId をキーに status 文字列を保持する
     * Map を返し、出欠レコードが存在しない scheduleId は Map に存在しない
     * （= {@code get} が null を返す = 詳細GETの「未回答/募集対象外は null」と同じ意味論）。</p>
     *
     * @param scheduleIds 対象スケジュールID群
     * @param viewerUserId 閲覧者ユーザーID
     * @return scheduleId → 出欠ステータス文字列（レコード無しのIDは含まれない）
     */
    private Map<Long, String> fetchMyAttendanceStatusByScheduleId(
            List<Long> scheduleIds, Long viewerUserId) {
        if (scheduleIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<ScheduleAttendanceEntity> attendances =
                attendanceRepository.findByScheduleIdInAndUserId(scheduleIds, viewerUserId);
        return attendances.stream()
                .collect(Collectors.toMap(
                        ScheduleAttendanceEntity::getScheduleId,
                        a -> a.getStatus().name(),
                        (a, b) -> a));
    }

    /**
     * ユーザーの横断カレンダーを取得する。個人・チーム・組織スコープのスケジュールを統合して返す。
     *
     * @param userId ユーザーID
     * @param from   期間開始
     * @param to     期間終了
     * @return カレンダーエントリー一覧
     */
    // user_roles と memberships の統合は membership ドメインの公開窓口へ委譲する。
    @Timed(value = "mannschaft.repository.query", extraTags = {"operation", "ScheduleService.getMyCalendar"})
    public List<CalendarEntryResponse> getMyCalendar(Long userId, LocalDateTime from, LocalDateTime to) {
        List<CalendarEntryResponse> entries = new ArrayList<>();

        // F03.19 §4.7: レイヤー色設定は「当該ユーザー全件を 1 回」だけ読み、以降はメモリ上で引く。
        Map<String, String> layerColors = calendarLayerService.findUserLayerColors(userId);
        // DTO 変換はスケジュールを集め終えてから一括で行う（カテゴリ色を 1 本の IN 句で引くため）。
        List<PendingEntry> pending = new ArrayList<>();

        // 個人スケジュールは所有者本人（userId）でのみ取得するため可視性フィルタ対象外。
        List<ScheduleEntity> personalSchedules = scheduleRepository
                .findCalendarByUserId(userId, from, to);
        personalSchedules.forEach(s -> pending.add(new PendingEntry(s, SCOPE_TYPE_PERSONAL, userId, null)));

        // 所属チームのスケジュールを取得（スコープ別の集約に scopeId を保持する）。
        // CMP-027: user_roles ∪ memberships の在籍チーム ID。素メンバー/応援者（memberships 専属）の
        // 所属チームを取りこぼすと、その min_view 対象予定が一覧に一切現れない退行（AC-03）が起きる。
        Set<Long> teamIds = new LinkedHashSet<>(
                membershipService.getActiveTeamIdsIncludingRoleAssignments(userId));
        List<ScopedSchedule> teamScoped = collectCalendarScopes(teamIds, "TEAM",
                ids -> scheduleRepository.findCalendarByTeamIdIn(ids, from, to), ScheduleEntity::getTeamId);

        // 所属組織のスケジュールを取得（CMP-027: user_roles ∪ memberships の在籍組織 ID）。
        Set<Long> orgIds = new LinkedHashSet<>(
                membershipService.getActiveOrgIdsIncludingRoleAssignments(userId));
        List<ScopedSchedule> orgScoped = collectCalendarScopes(orgIds, "ORGANIZATION",
                ids -> scheduleRepository.findCalendarByOrganizationIdIn(ids, from, to),
                ScheduleEntity::getOrganizationId);
        // F00 認可基盤連携（2026-05-29）: team/org のチーム横断スケジュールは
        // visibility を必ず反映させるため、ID 群を
        // filterAccessible に通して可視なものだけを採用する（team で 1 回・org で 1 回、
        // ループ内 per-item 呼び出しは避ける）。個人予定は本人取得のため対象外。
        addVisibleEntries(teamScoped, userId, pending);
        addVisibleEntries(orgScoped, userId, pending);

        // §4.7: カテゴリ色は「重複排除した ID 群を 1 本の IN 句」でまとめて取得する。
        // ループ内で Repository を呼ぶ（per-item 取得）ことは禁止。ID が 0 件ならクエリを発行しない。
        Map<Long, String> categoryColors = fetchCategoryColors(pending);
        for (PendingEntry p : pending) {
            entries.add(toCalendarEntry(p, layerColors, categoryColors));
        }

        // F06.5 §6.2: 既存 schedule 合流（Long 経路）を一切改変せず、return 直前に独立 enrich パスで
        // 他ドメイン（reflection 等）のカレンダー印を合流する。各 enricher は自ドメインの UUID 経路
        // 可視性フィルタ（F00 filterAccessibleUuid）を通したエントリ（id=null＋referenceUuid 識別）を返す。
        // enricher 個別の失敗で本体カレンダー（schedule 行）が落ちないよう fail-safe で握る（漏洩でなく欠落側に倒す）。
        if (calendarEnrichers != null) {
            for (CalendarEnricher enricher : calendarEnrichers) {
                try {
                    // R14: enricher は色を設定しない（SPI に色の責務を持ち込まない）。
                    // 返ってきたエントリへの色付与は必ずサービス層（ここ）で行う。
                    for (CalendarEntryResponse enriched : enricher.enrich(userId, from, to)) {
                        entries.add(applyEnricherColor(enriched));
                    }
                } catch (RuntimeException e) {
                    log.warn("カレンダー enrich 失敗（schedule 本体は継続）: enricher={}, userId={}",
                            enricher.getClass().getName(), userId, e);
                }
            }
        }

        return entries;
    }

    /**
     * 所属IDを1000件単位で読み、既存の所属順・同一scope内の開始日時順へ戻す。
     * 同じ予定が個人・チーム・組織に現れる場合の多重度は変更しない。
     */
    private List<ScopedSchedule> collectCalendarScopes(Set<Long> scopeIds, String scopeType,
            Function<Collection<Long>, List<ScheduleEntity>> query,
            Function<ScheduleEntity, Long> scopeIdOf) {
        List<Long> orderedIds = new ArrayList<>(scopeIds);
        Map<Long, List<ScheduleEntity>> byScope = new HashMap<>();
        for (int offset = 0; offset < orderedIds.size(); offset += CALENDAR_SCOPE_CHUNK_SIZE) {
            List<Long> chunk = orderedIds.subList(offset,
                    Math.min(offset + CALENDAR_SCOPE_CHUNK_SIZE, orderedIds.size()));
            // 各scopeは1chunkだけに属する。queryの開始日時順はscopeごとに保たれる。
            for (ScheduleEntity schedule : query.apply(chunk)) {
                byScope.computeIfAbsent(scopeIdOf.apply(schedule), ignored -> new ArrayList<>()).add(schedule);
            }
        }
        List<ScopedSchedule> scoped = new ArrayList<>();
        for (Long scopeId : orderedIds) {
            for (ScheduleEntity schedule : byScope.getOrDefault(scopeId, List.of())) {
                scoped.add(new ScopedSchedule(schedule, scopeType, scopeId));
            }
        }
        return scoped;
    }

    /**
     * スコープ付きスケジュール群を {@link ContentVisibilityChecker#filterAccessible} で
     * 一括判定し、可視なものだけを {@code entries} に追加する。
     *
     * @param scoped  判定対象のスコープ付きスケジュール
     * @param userId  閲覧者ユーザーID
     * @param entries 追加先のエントリーリスト
     */
    private void addVisibleEntries(
            List<ScopedSchedule> scoped, Long userId, List<PendingEntry> entries) {
        if (scoped.isEmpty()) {
            return;
        }
        List<Long> ids = scoped.stream().map(sc -> sc.schedule().getId()).toList();
        Set<Long> visibleIds = contentVisibilityChecker
                .filterAccessible(ReferenceType.SCHEDULE, ids, userId);
        Set<Long> assignedIds = scheduleTargetService.assignedScheduleIds(
                scoped.stream().map(ScopedSchedule::schedule).toList(), userId);
        List<ScopedSchedule> visibleAssigned = scoped.stream()
                .filter(sc -> visibleIds.contains(sc.schedule().getId())
                        && assignedIds.contains(sc.schedule().getId()))
                .toList();
        Map<Long, com.mannschaft.app.schedule.dto.ScheduleTargetResponse> targetsByScheduleId =
                scheduleTargetService.responsesForSchedules(
                        visibleAssigned.stream().map(ScopedSchedule::schedule).toList(), true);
        visibleAssigned.stream()
                .forEach(sc -> entries.add(new PendingEntry(sc.schedule(), sc.scopeType(), sc.scopeId(),
                        targetsByScheduleId.get(sc.schedule().getId()))));
    }

    /**
     * DTO 変換前のエントリ（スケジュール＋表示スコープ＋対象者情報）。
     *
     * <p>色解決にはカテゴリ色のバッチ取得結果が要るため、変換を「集め終えた後」まで遅らせる
     * ための中間表現（§4.7）。</p>
     */
    private record PendingEntry(ScheduleEntity schedule, String scopeType, Long scopeId,
                                com.mannschaft.app.schedule.dto.ScheduleTargetResponse targets) {
    }

    /**
     * カテゴリ色を 1 本の IN 句でまとめて取得する（§4.7・N+1 の禁止）。
     *
     * @return {@code event_category_id} → 色。カテゴリ ID が 1 件も無ければ空 Map（クエリ発行なし）
     */
    private Map<Long, String> fetchCategoryColors(List<PendingEntry> pending) {
        Set<Long> categoryIds = pending.stream()
                .map(p -> p.schedule().getEventCategoryId())
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (categoryIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> colors = new java.util.HashMap<>();
        for (com.mannschaft.app.schedule.entity.ScheduleEventCategoryEntity c
                : categoryRepository.findAllById(categoryIds)) {
            colors.put(c.getId(), c.getColor());
        }
        return colors;
    }

    /**
     * enricher 由来エントリに色を後付けする（R14）。
     *
     * <p>reflection の固定色は「想起か記入か」という意味を担うため、レイヤー色を適用しない
     * （§3.4.1・AC-08d / AC-19）。色が空のまま返る経路を作らない（AC-18b）。</p>
     */
    private CalendarEntryResponse applyEnricherColor(CalendarEntryResponse entry) {
        if (entry == null || entry.getContent() == null) {
            return entry;
        }
        CalendarEntryResponse.CalendarContentDto content = entry.getContent();
        String kind = content.referenceKind() != null ? content.referenceKind() : content.eventType();
        String scopeType = entry.getScope() != null ? entry.getScope().scopeType() : null;
        Long scopeId = entry.getScope() != null ? entry.getScope().scopeId() : null;
        CalendarColorResolver.Resolved resolved =
                CalendarColorResolver.resolveEnricherColor(kind, scopeType, scopeId);
        return entry.toBuilder()
                .content(content.withColor(resolved.color(), resolved.source(), null,
                        CalendarScopeAutoColor.resolveForScope(scopeType, scopeId)))
                .build();
    }

    /**
     * 可視性フィルタ用に、スケジュールと表示スコープ（TEAM/ORGANIZATION）を束ねる内部レコード。
     */
    private record ScopedSchedule(ScheduleEntity schedule, String scopeType, Long scopeId) {
    }

    /**
     * エンティティをスケジュール一覧用レスポンスDTOに変換する。
     *
     * @param entity             変換対象のスケジュール
     * @param myAttendanceStatus 閲覧者自身の出欠ステータス文字列（レコード無し/未対象なら null）。
     *                           呼び出し元（{@link #toVisibleScheduleResponses}）が
     *                           {@link #fetchMyAttendanceStatusByScheduleId} で 1 クエリバッチ取得した
     *                           値を渡す（N+1 回避のため本メソッド内では出欠を取得しない）。
     */
    ScheduleResponse toScheduleResponse(ScheduleEntity entity, String myAttendanceStatus) {
        return toScheduleResponse(entity, myAttendanceStatus, null);
    }

    ScheduleResponse toScheduleResponse(ScheduleEntity entity, String myAttendanceStatus,
                                        com.mannschaft.app.schedule.dto.ScheduleTargetResponse targets) {
        EventCategoryResponse categoryResponse = resolveEventCategoryResponse(entity.getEventCategoryId());
        return ScheduleResponse.builder()
                .id(entity.getId())
                .allowProxyAttendance(entity.getAllowProxyAttendance())
                .isProxyAutoAccept(entity.getIsProxyAutoAccept())
                .content(new ScheduleResponse.ScheduleContentDto(
                        entity.getTitle(),
                        entity.getStatus().name(),
                        entity.getEventType().name(),
                        entity.getLocation(),
                        entity.getAttendanceRequired()))
                .time(new ScheduleResponse.ScheduleTimeDto(
                        entity.getStartAt(), entity.getEndAt(), entity.getAllDay()))
                .scope(new ScheduleResponse.ScheduleScopeDto(null, null))
                .academic(new ScheduleResponse.ScheduleAcademicDto(
                        categoryResponse,
                        entity.getAcademicYear() != null ? entity.getAcademicYear().intValue() : null,
                        entity.getSourceScheduleId()))
                .audit(new ScheduleResponse.ScheduleAuditDto(entity.getCreatedAt(), null))
                .myAttendanceStatus(myAttendanceStatus)
                .targetMode(targets == null ? null : targets.targetMode())
                .targetCount(targets == null ? null : targets.targetCount())
                .targets(targets == null ? null : targets.targets())
                .build();
    }

    /**
     * eventCategoryId から EventCategoryResponse を生成する。null または削除済みの場合は null を返す。
     *
     * <p>ScheduleEventCategoryService.getById() は存在しない場合に BusinessException をスローする。
     * 呼び出し元と同一トランザクションで例外が発生すると rollback-only フラグが立ち、
     * UnexpectedRollbackException を引き起こす。
     * Repository の findById() (Optional を返す) を直接使用することで、
     * トランザクションを汚染せずに安全に null を返せる。</p>
     */
    private EventCategoryResponse resolveEventCategoryResponse(Long eventCategoryId) {
        if (eventCategoryId == null) {
            return null;
        }
        return categoryRepository.findById(eventCategoryId)
                .map(cat -> {
                    String scope = cat.isTeamScope() ? "TEAM" : "ORGANIZATION";
                    return new EventCategoryResponse(
                            cat.getId(), cat.getName(), cat.getColor(), cat.getIcon(),
                            cat.getIsDayOffCategory(), cat.getSortOrder(), scope);
                })
                .orElse(null);
    }

    /**
     * エンティティをカレンダーエントリーレスポンスDTOに変換する。
     */
    private CalendarEntryResponse toCalendarEntry(
            PendingEntry pending, Map<String, String> layerColors, Map<Long, String> categoryColors) {
        ScheduleEntity entity = pending.schedule();
        String scopeType = pending.scopeType();
        Long scopeId = pending.scopeId();
        com.mannschaft.app.schedule.dto.ScheduleTargetResponse targetResponse = pending.targets();
        String scopeName = nameResolverService.resolveScopeName(scopeType, scopeId);
        String iconUrl = nameResolverService.resolveIconUrl(scopeType, scopeId);
        String scopeSlug = nameResolverService.resolveScopeSlug(scopeType, scopeId);
        // §3.4: レイヤー色 > 予定色 > カテゴリ色 > 自動色。categoryColor は採用可否と無関係に露出する。
        String categoryColor = entity.getEventCategoryId() == null
                ? null : categoryColors.get(entity.getEventCategoryId());
        CalendarColorResolver.Resolved resolved = CalendarColorResolver.resolve(
                scopeType, scopeId, layerColors, entity.getColor(), categoryColor);
        return CalendarEntryResponse.builder()
                .id(entity.getId())
                .scheduleId(entity.getId())
                .content(new CalendarEntryResponse.CalendarContentDto(
                        entity.getTitle(), entity.getEventType().name(), entity.getStatus().name(),
                        null, null, resolved.color(), resolved.source(), categoryColor,
                        CalendarScopeAutoColor.resolveForScope(scopeType, scopeId)))
                .time(new CalendarEntryResponse.CalendarTimeDto(
                        entity.getStartAt(), entity.getEndAt(), entity.getAllDay()))
                .scope(new CalendarEntryResponse.CalendarScopeDto(scopeType, scopeId, scopeName, iconUrl, scopeSlug))
                .myAttendanceStatus(null)
                .targetMode(targetResponse == null ? null : targetResponse.targetMode())
                .targetCount(targetResponse == null ? null : targetResponse.targetCount())
                .targets(targetResponse == null ? null : targetResponse.targets())
                .build();
    }
}
