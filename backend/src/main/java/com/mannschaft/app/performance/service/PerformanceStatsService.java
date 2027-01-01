package com.mannschaft.app.performance.service;

import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.performance.AggregationType;
import com.mannschaft.app.performance.dto.MemberPerformanceResponse;
import com.mannschaft.app.performance.dto.MyPerformanceResponse;
import com.mannschaft.app.performance.dto.SchedulePerformanceResponse;
import com.mannschaft.app.performance.dto.TeamStatsResponse;
import com.mannschaft.app.performance.entity.PerformanceMetricEntity;
import com.mannschaft.app.performance.entity.PerformanceRecordEntity;
import com.mannschaft.app.performance.repository.PerformanceRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * パフォーマンス統計サービス。チーム統計・メンバー統計・自分のパフォーマンスを担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PerformanceStatsService {

    private static final DateTimeFormatter YEAR_MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private final PerformanceRecordRepository recordRepository;
    private final PerformanceMetricService metricService;
    private final MembershipScopeQueryService membershipScopeQueryService;
    private final NameResolverService nameResolverService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** F00.5 メンバーシップ・ロール判定のスコープ種別（チーム）。 */
    private static final String SCOPE_TEAM = "TEAM";

    /**
     * チーム統計ダッシュボードを取得する。
     *
     * @param teamId      チームID
     * @param actorUserId 操作ユーザーID
     * @param metricId    指標IDフィルタ（null の場合は全件）
     * @param dateFrom    期間開始日
     * @param dateTo      期間終了日
     * @return チーム統計レスポンス
     */
    public TeamStatsResponse getTeamStats(Long teamId, Long actorUserId, Long metricId,
                                           LocalDate dateFrom, LocalDate dateTo) {
        // 閲覧系: 正式メンバー以上。他チームの統計・ランキング越境を防ぐ。
        scopeContentAccessGate.checkRegularMemberContentAccess(actorUserId, teamId, SCOPE_TEAM);

        List<PerformanceMetricEntity> metrics;
        if (metricId != null) {
            PerformanceMetricEntity m = metricService.getMetricEntity(teamId, metricId);
            metrics = List.of(m);
        } else {
            metrics = metricService.getActiveMetrics(teamId);
        }
        // F07.2「MEMBER の閲覧制限」: メンバー非公開の指標は管理者以外の応答に含めない（metricId 指定でも同じ）
        metrics = PerformanceMetricViewScope.resolve(scopeContentAccessGate, actorUserId, teamId).filter(metrics);

        LocalDate from = dateFrom != null ? dateFrom : LocalDate.now().minusMonths(3);
        LocalDate to = dateTo != null ? dateTo : LocalDate.now();

        List<TeamStatsResponse.MetricStats> metricStats = new ArrayList<>();
        for (PerformanceMetricEntity metric : metrics) {
            List<PerformanceRecordEntity> records = recordRepository.findByMetricIdsAndDateRange(
                    List.of(metric.getId()), from, to);

            BigDecimal teamTotal = records.stream()
                    .map(PerformanceRecordEntity::getValue)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            BigDecimal teamAvg = records.isEmpty() ? BigDecimal.ZERO
                    : teamTotal.divide(BigDecimal.valueOf(records.size()), 4, RoundingMode.HALF_UP);

            BigDecimal achievementRate = null;
            if (metric.getTargetValue() != null && metric.getTargetValue().compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal aggregatedValue = getAggregatedValue(metric.getAggregationType(), records);
                achievementRate = aggregatedValue.divide(metric.getTargetValue(), 4, RoundingMode.HALF_UP);
            }

            // ランキング: ユーザー別に集計
            Map<Long, BigDecimal> userTotals = records.stream()
                    .collect(Collectors.groupingBy(
                            PerformanceRecordEntity::getUserId,
                            Collectors.reducing(BigDecimal.ZERO, PerformanceRecordEntity::getValue, BigDecimal::add)
                    ));

            List<Map.Entry<Long, BigDecimal>> sorted = userTotals.entrySet().stream()
                    .sorted(Map.Entry.<Long, BigDecimal>comparingByValue().reversed())
                    .toList();

            List<TeamStatsResponse.RankingEntry> ranking = new ArrayList<>();
            int rank = 0;
            BigDecimal prevValue = null;
            for (int i = 0; i < sorted.size(); i++) {
                Map.Entry<Long, BigDecimal> entry = sorted.get(i);
                if (prevValue == null || prevValue.compareTo(entry.getValue()) != 0) {
                    rank = i + 1;
                }
                prevValue = entry.getValue();
                ranking.add(new TeamStatsResponse.RankingEntry(
                        rank, entry.getKey(), "User#" + entry.getKey(), entry.getValue()));
            }

            metricStats.add(new TeamStatsResponse.MetricStats(
                    metric.getId(), metric.getName(), metric.getUnit(),
                    metric.getAggregationType().name(),
                    teamTotal, teamAvg, getBestValue(metric.getAggregationType(), records), records.size(),
                    metric.getTargetValue(), achievementRate, ranking));
        }

        return new TeamStatsResponse(metricStats, new TeamStatsResponse.Period(from, to));
    }

    /**
     * 特定メンバーのパフォーマンスを取得する。
     *
     * @param teamId      チームID
     * @param userId      ユーザーID
     * @param actorUserId 操作ユーザーID
     * @param dateFrom    期間開始日
     * @param dateTo      期間終了日
     * @return メンバーパフォーマンスレスポンス
     */
    public MemberPerformanceResponse getMemberPerformance(Long teamId, Long userId, Long actorUserId,
                                                           LocalDate dateFrom, LocalDate dateTo) {
        // 閲覧系: 正式メンバー以上。特定メンバー（userIdパス）の成績・健康関連データの越境を防ぐ。
        scopeContentAccessGate.checkRegularMemberContentAccess(actorUserId, teamId, SCOPE_TEAM);

        // 他人の成績は管理者だけ。対象者を調べる前に拒む（対象者の在籍・存在で応答を変えない）
        if (!PerformanceMetricViewScope.resolve(scopeContentAccessGate, actorUserId, teamId)
                .canViewRecordsOf(userId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        // 本人と管理者は非公開の指標も含めて見られる
        List<PerformanceMetricEntity> metrics = metricService.getActiveMetrics(teamId);
        LocalDate from = dateFrom != null ? dateFrom : LocalDate.now().minusMonths(3);
        LocalDate to = dateTo != null ? dateTo : LocalDate.now();

        List<Long> metricIds = metrics.stream().map(PerformanceMetricEntity::getId).toList();
        List<PerformanceRecordEntity> allRecords = recordRepository.findByUserIdAndMetricIdsAndDateRange(
                userId, metricIds, from, to);

        Map<Long, List<PerformanceRecordEntity>> byMetric = allRecords.stream()
                .collect(Collectors.groupingBy(PerformanceRecordEntity::getMetricId));

        List<MemberPerformanceResponse.MetricDetail> details = new ArrayList<>();
        for (PerformanceMetricEntity metric : metrics) {
            List<PerformanceRecordEntity> records = byMetric.getOrDefault(metric.getId(), List.of());
            if (records.isEmpty()) continue;

            BigDecimal total = records.stream().map(PerformanceRecordEntity::getValue)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal avg = total.divide(BigDecimal.valueOf(records.size()), 4, RoundingMode.HALF_UP);
            BigDecimal max = records.stream().map(PerformanceRecordEntity::getValue).max(Comparator.naturalOrder()).orElse(null);
            BigDecimal min = records.stream().map(PerformanceRecordEntity::getValue).min(Comparator.naturalOrder()).orElse(null);

            BigDecimal achievementRate = null;
            if (metric.getTargetValue() != null && metric.getTargetValue().compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal aggregated = getAggregatedValue(metric.getAggregationType(), records);
                achievementRate = aggregated.divide(metric.getTargetValue(), 4, RoundingMode.HALF_UP);
            }

            // latest and previous
            List<PerformanceRecordEntity> sortedRecords = records.stream()
                    .sorted(Comparator.comparing(PerformanceRecordEntity::getRecordedDate).reversed())
                    .toList();
            BigDecimal latestValue = sortedRecords.isEmpty() ? null : sortedRecords.get(0).getValue();
            BigDecimal previousValue = sortedRecords.size() >= 2 ? sortedRecords.get(1).getValue() : null;
            BigDecimal changeRate = null;
            if (previousValue != null && latestValue != null && previousValue.compareTo(BigDecimal.ZERO) != 0) {
                changeRate = latestValue.subtract(previousValue).divide(previousValue, 4, RoundingMode.HALF_UP);
            }

            // personal best
            MemberPerformanceResponse.PersonalBest personalBest = findBestRecord(metric.getAggregationType(), records)
                    .map(best -> new MemberPerformanceResponse.PersonalBest(best.getValue(), best.getRecordedDate()))
                    .orElse(null);

            // trend: group by month
            Map<String, List<PerformanceRecordEntity>> byMonth = records.stream()
                    .collect(Collectors.groupingBy(r -> r.getRecordedDate().format(YEAR_MONTH_FMT),
                            LinkedHashMap::new, Collectors.toList()));
            List<MemberPerformanceResponse.MonthlyTrend> trend = byMonth.entrySet().stream()
                    .map(e -> new MemberPerformanceResponse.MonthlyTrend(
                            e.getKey(),
                            getAggregatedValue(metric.getAggregationType(), e.getValue())))
                    .toList();

            details.add(new MemberPerformanceResponse.MetricDetail(
                    metric.getId(), metric.getName(), metric.getUnit(), metric.getAggregationType().name(),
                    total, avg, max, min, records.size(), metric.getTargetValue(), achievementRate,
                    previousValue, latestValue, changeRate, personalBest, trend));
        }

        return new MemberPerformanceResponse(userId, "User#" + userId,
                new TeamStatsResponse.Period(from, to), details);
    }

    /**
     * 自分のパフォーマンスを全チーム横断で取得する。
     *
     * @param currentUserId 現在のユーザーID
     * @param teamId        チームIDフィルタ
     * @param dateFrom      期間開始日
     * @param dateTo        期間終了日
     * @return 自分のパフォーマンスレスポンスリスト
     */
    public List<MyPerformanceResponse> getMyPerformance(Long currentUserId, Long teamId,
                                                         LocalDate dateFrom, LocalDate dateTo) {
        // チームIDリストを決定（指定なしの場合はユーザーの全所属チーム）
        List<Long> teamIds;
        if (teamId != null) {
            // teamId 指定時のみ所属検証を適用する（CMP-260826-2127 派生: 非所属 teamId 指定で
            // 指標定義名・チーム名が読めていた欠陥の根治）。null（省略）は主経路であり、
            // 全所属チーム横断集計という既存挙動を壊さないためここでは検証しない。
            // 存在しない teamId も非メンバーと同じ 403 とし、存在オラクルを作らない。
            // 既存の許可（SYSTEM_ADMIN・管理者ロール・在籍）は変えず、管理者ロールだけで通る経路にも親チーム上限を課す
            // （在籍を失ってロールだけ残った人は、非公開チームでは通さない）。在籍での通過は門が上限を含めて判定する。
            if (!scopeContentAccessGate.isSystemAdmin(currentUserId)
                    && !scopeContentAccessGate.isScopeAdminOrAbove(currentUserId, teamId, SCOPE_TEAM)
                    && !scopeContentAccessGate.canAccessScopeContent(currentUserId, teamId, SCOPE_TEAM)) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            teamIds = List.of(teamId);
        } else {
            // CMP-027: user_roles ∪ memberships の在籍チーム ID（素メンバー/応援者を取りこぼさない）
            List<Long> candidates = membershipScopeQueryService.findActiveTeamIds(currentUserId);
            // 集計の前に、親チーム上限を越える非公開チーム（在籍サポーター・ロールだけ残ったチーム等）を一括で除く
            // （1 本の問い合わせで、チーム数に比例しない）。SYSTEM_ADMIN は従来どおり除かない。
            if (scopeContentAccessGate.isSystemAdmin(currentUserId)) {
                teamIds = candidates;
            } else {
                java.util.Set<Long> beyond = scopeContentAccessGate.findTeamIdsBeyondContentCap(currentUserId, candidates);
                teamIds = candidates.stream().filter(id -> !beyond.contains(id)).toList();
            }
        }

        // 対象チームが無ければ（上限で全て除かれた場合を含む）、名前解決・集計の前に空で返す
        if (teamIds.isEmpty()) {
            return List.of();
        }

        // チーム名を一括解決
        Map<Long, String> teamNameMap = nameResolverService.resolveTeamNames(
                teamIds.stream().collect(Collectors.toSet()));
        if (teamId == null) {
            // チームを削除しても在籍の行は残る。名前が引けるのは削除されていないチームだけなので、省略時はそれだけを対象にする
            teamIds = teamIds.stream().filter(teamNameMap::containsKey).toList();
        }

        List<MyPerformanceResponse> results = new ArrayList<>();
        for (Long tid : teamIds) {
            MyPerformanceResponse teamPerf = buildTeamPerformance(currentUserId, tid, dateFrom, dateTo, teamNameMap);
            if (teamPerf != null) {
                results.add(teamPerf);
            }
        }
        return results;
    }

    /**
     * 指定チームの自分のパフォーマンスを構築する。
     */
    private MyPerformanceResponse buildTeamPerformance(Long userId, Long tid,
                                                        LocalDate dateFrom, LocalDate dateTo,
                                                        Map<Long, String> teamNameMap) {
        List<PerformanceMetricEntity> metrics = metricService.getActiveMetrics(tid);
        List<Long> metricIds = metrics.stream().map(PerformanceMetricEntity::getId).toList();
        if (metricIds.isEmpty()) {
            return null;
        }

        List<PerformanceRecordEntity> records = recordRepository.findByUserIdAndMetricIdsAndDateRange(
                userId, metricIds, dateFrom, dateTo);

        Map<Long, List<PerformanceRecordEntity>> byMetric = records.stream()
                .collect(Collectors.groupingBy(PerformanceRecordEntity::getMetricId));

        List<MyPerformanceResponse.MetricSummary> summaries = new ArrayList<>();
        for (PerformanceMetricEntity metric : metrics) {
            List<PerformanceRecordEntity> metricRecords = byMetric.getOrDefault(metric.getId(), List.of());
            if (metricRecords.isEmpty()) continue;

            BigDecimal total = metricRecords.stream().map(PerformanceRecordEntity::getValue)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            BigDecimal aggregated = getAggregatedValue(metric.getAggregationType(), metricRecords);
            BigDecimal achievementRate = null;
            if (metric.getTargetValue() != null && metric.getTargetValue().compareTo(BigDecimal.ZERO) > 0) {
                achievementRate = aggregated.divide(metric.getTargetValue(), 4, RoundingMode.HALF_UP);
            }

            List<PerformanceRecordEntity> sorted = metricRecords.stream()
                    .sorted(Comparator.comparing(PerformanceRecordEntity::getRecordedDate).reversed())
                    .toList();
            BigDecimal latestValue = sorted.isEmpty() ? null : sorted.get(0).getValue();
            BigDecimal previousValue = sorted.size() >= 2 ? sorted.get(1).getValue() : null;
            BigDecimal changeRate = null;
            if (previousValue != null && latestValue != null && previousValue.compareTo(BigDecimal.ZERO) != 0) {
                changeRate = latestValue.subtract(previousValue).divide(previousValue, 4, RoundingMode.HALF_UP);
            }

            MyPerformanceResponse.LatestRecord latestRecord = sorted.isEmpty() ? null
                    : new MyPerformanceResponse.LatestRecord(sorted.get(0).getRecordedDate(),
                    sorted.get(0).getValue(), sorted.get(0).getNote());

            summaries.add(new MyPerformanceResponse.MetricSummary(
                    metric.getId(), metric.getName(), metric.getUnit(), metric.getAggregationType().name(),
                    total, aggregated, metricRecords.size(), metric.getTargetValue(), achievementRate,
                    previousValue, latestValue, changeRate, latestRecord));
        }

        if (summaries.isEmpty()) {
            return null;
        }

        String teamName = teamNameMap.getOrDefault(tid, "Team#" + tid);
        return new MyPerformanceResponse(tid, teamName, summaries);
    }

    /**
     * スケジュール紐付きパフォーマンス一覧を取得する。
     *
     * @param teamId      チームID
     * @param scheduleId  スケジュールID
     * @param actorUserId 操作ユーザーID
     * @return スケジュールパフォーマンスレスポンス
     */
    public SchedulePerformanceResponse getSchedulePerformance(Long teamId, Long scheduleId, Long actorUserId) {
        // 閲覧系: 正式メンバー以上。
        scopeContentAccessGate.checkRegularMemberContentAccess(actorUserId, teamId, SCOPE_TEAM);

        // 管理者以外には、公開の指標の自分の記録だけを返す（指標は下の metricMap、人は canViewRecordsOf で記録ごと落とす）
        PerformanceMetricViewScope viewScope = PerformanceMetricViewScope
                .resolve(scopeContentAccessGate, actorUserId, teamId);
        List<PerformanceMetricEntity> metrics = viewScope.filter(metricService.getActiveMetrics(teamId));
        Map<Long, PerformanceMetricEntity> metricMap = metrics.stream()
                .collect(Collectors.toMap(PerformanceMetricEntity::getId, m -> m));

        // BOLA厳禁: scheduleId 自体は teamId で絞られていないクエリのため、対象チームの指標に
        // 紐づかない記録（他チームの scheduleId が偶然一致するケース等）を除外して越境を防ぐ。
        List<PerformanceRecordEntity> records = recordRepository.findByScheduleIdOrderByUserIdAscMetricIdAsc(scheduleId)
                .stream()
                .filter(r -> metricMap.containsKey(r.getMetricId()))
                .filter(r -> viewScope.canViewRecordsOf(r.getUserId()))
                .toList();

        Map<Long, List<PerformanceRecordEntity>> byUser = records.stream()
                .collect(Collectors.groupingBy(PerformanceRecordEntity::getUserId, LinkedHashMap::new, Collectors.toList()));

        LocalDate recordedDate = records.isEmpty() ? null : records.get(0).getRecordedDate();

        List<SchedulePerformanceResponse.MemberRecords> members = byUser.entrySet().stream()
                .map(entry -> {
                    List<SchedulePerformanceResponse.RecordEntry> recordEntries = entry.getValue().stream()
                            .map(r -> {
                                PerformanceMetricEntity m = metricMap.get(r.getMetricId());
                                return new SchedulePerformanceResponse.RecordEntry(
                                        r.getMetricId(),
                                        m != null ? m.getName() : "Unknown",
                                        r.getValue(),
                                        m != null ? m.getUnit() : null);
                            })
                            .toList();
                    return new SchedulePerformanceResponse.MemberRecords(
                            entry.getKey(), "User#" + entry.getKey(), recordEntries);
                })
                .toList();

        return new SchedulePerformanceResponse(scheduleId, "Schedule#" + scheduleId, recordedDate, members);
    }

    /**
     * 活動記録紐付きパフォーマンス一覧を取得する。
     *
     * @param teamId      チームID
     * @param activityId  活動記録ID
     * @param actorUserId 操作ユーザーID
     * @return スケジュールパフォーマンスレスポンス（同じフォーマットを再利用）
     */
    public SchedulePerformanceResponse getActivityPerformance(Long teamId, Long activityId, Long actorUserId) {
        // 閲覧系: 正式メンバー以上。
        scopeContentAccessGate.checkRegularMemberContentAccess(actorUserId, teamId, SCOPE_TEAM);

        // 管理者以外には、公開の指標の自分の記録だけを返す（指標は下の metricMap、人は canViewRecordsOf で記録ごと落とす）
        PerformanceMetricViewScope viewScope = PerformanceMetricViewScope
                .resolve(scopeContentAccessGate, actorUserId, teamId);
        List<PerformanceMetricEntity> metrics = viewScope.filter(metricService.getActiveMetrics(teamId));
        Map<Long, PerformanceMetricEntity> metricMap = metrics.stream()
                .collect(Collectors.toMap(PerformanceMetricEntity::getId, m -> m));

        // BOLA厳禁: activityId 自体は teamId で絞られていないクエリのため、対象チームの指標に
        // 紐づかない記録（他チームの activityId が偶然一致するケース等）を除外して越境を防ぐ。
        List<PerformanceRecordEntity> records = recordRepository.findByActivityResultIdOrderByUserIdAscMetricIdAsc(activityId)
                .stream()
                .filter(r -> metricMap.containsKey(r.getMetricId()))
                .filter(r -> viewScope.canViewRecordsOf(r.getUserId()))
                .toList();

        Map<Long, List<PerformanceRecordEntity>> byUser = records.stream()
                .collect(Collectors.groupingBy(PerformanceRecordEntity::getUserId, LinkedHashMap::new, Collectors.toList()));

        LocalDate recordedDate = records.isEmpty() ? null : records.get(0).getRecordedDate();

        List<SchedulePerformanceResponse.MemberRecords> members = byUser.entrySet().stream()
                .map(entry -> {
                    List<SchedulePerformanceResponse.RecordEntry> recordEntries = entry.getValue().stream()
                            .map(r -> {
                                PerformanceMetricEntity m = metricMap.get(r.getMetricId());
                                return new SchedulePerformanceResponse.RecordEntry(
                                        r.getMetricId(),
                                        m != null ? m.getName() : "Unknown",
                                        r.getValue(),
                                        m != null ? m.getUnit() : null);
                            })
                            .toList();
                    return new SchedulePerformanceResponse.MemberRecords(
                            entry.getKey(), "User#" + entry.getKey(), recordEntries);
                })
                .toList();

        return new SchedulePerformanceResponse(null, "Activity#" + activityId, recordedDate, members);
    }

    /**
     * 最高の記録（MIN 指標は最小、LATEST 指標は「最高」の概念が無いので空、それ以外は最大）。
     * 個人の personalBest とチームの teamBest で共有する。
     */
    private static Optional<PerformanceRecordEntity> findBestRecord(AggregationType type,
                                                                    List<PerformanceRecordEntity> records) {
        Comparator<PerformanceRecordEntity> byValue = Comparator.comparing(PerformanceRecordEntity::getValue);
        return switch (type) {
            case LATEST -> Optional.empty();
            case MIN -> records.stream().min(byValue);
            default -> records.stream().max(byValue);
        };
    }

    private static BigDecimal getBestValue(AggregationType type, List<PerformanceRecordEntity> records) {
        return findBestRecord(type, records).map(PerformanceRecordEntity::getValue).orElse(null);
    }

    /**
     * aggregation_type に基づいて集計値を算出する。
     */
    private BigDecimal getAggregatedValue(AggregationType type, List<PerformanceRecordEntity> records) {
        if (records.isEmpty()) return BigDecimal.ZERO;

        return switch (type) {
            case SUM -> records.stream().map(PerformanceRecordEntity::getValue)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            case AVG -> {
                BigDecimal sum = records.stream().map(PerformanceRecordEntity::getValue)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                yield sum.divide(BigDecimal.valueOf(records.size()), 4, RoundingMode.HALF_UP);
            }
            case MAX -> records.stream().map(PerformanceRecordEntity::getValue)
                    .max(Comparator.naturalOrder()).orElse(BigDecimal.ZERO);
            case MIN -> records.stream().map(PerformanceRecordEntity::getValue)
                    .min(Comparator.naturalOrder()).orElse(BigDecimal.ZERO);
            case LATEST -> records.stream()
                    .max(Comparator.comparing(PerformanceRecordEntity::getRecordedDate))
                    .map(PerformanceRecordEntity::getValue)
                    .orElse(BigDecimal.ZERO);
        };
    }
}
