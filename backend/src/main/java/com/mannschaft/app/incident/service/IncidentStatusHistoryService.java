package com.mannschaft.app.incident.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.incident.entity.IncidentStatusHistoryEntity;
import com.mannschaft.app.incident.repository.IncidentStatusHistoryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * インシデントのステータス変更履歴の参照を提供するサービス。
 *
 * <p>{@code @Transactional} は付けない。認可と表示名の解決は他ドメイン（role / membership / auth）の照会で、
 * ドメインをまたぐトランザクションを開かないため（番人 D-3T）。各照会はそれぞれの読み取りトランザクションで完結し、
 * 遅延ロードする関連も無い。</p>
 */
@Service
@RequiredArgsConstructor
public class IncidentStatusHistoryService {

    private static final String UNKNOWN_USER_DISPLAY_NAME = "不明なユーザー";

    private final IncidentService incidentService;
    private final IncidentStatusHistoryRepository statusHistoryRepository;
    private final IncidentAccessGuard incidentAccessGuard;
    private final NameResolverService nameResolverService;

    /**
     * ステータス変更履歴を古い順（同時刻は ID 順）で返す。
     *
     * <p>閲覧できる人は詳細と同じ。不在・閲覧対象外は存在を秘匿して INCIDENT_002（404）を返す。</p>
     */
    public List<IncidentStatusHistoryResponse> listStatusHistories(Long incidentId, Long userId) {
        incidentAccessGuard.requireVisibleOrConceal(incidentService.findIncidentOrThrow(incidentId), userId);
        List<IncidentStatusHistoryEntity> histories =
                statusHistoryRepository.findByIncidentIdOrderByCreatedAtAscIdAsc(incidentId);

        Set<Long> changerIds = histories.stream()
                .map(IncidentStatusHistoryEntity::getChangedBy)
                .collect(Collectors.toSet());
        Map<Long, String> displayNames = nameResolverService.resolveUserFullNames(changerIds);

        return histories.stream()
                .map(history -> IncidentStatusHistoryResponse.from(
                        history,
                        displayNames.getOrDefault(history.getChangedBy(), UNKNOWN_USER_DISPLAY_NAME)))
                .toList();
    }

    /** ステータス変更履歴の API レスポンス。 */
    public record IncidentStatusHistoryResponse(
            Long id,
            String fromStatus,
            String toStatus,
            String comment,
            IncidentStatusHistoryUserResponse user,
            OffsetDateTime createdAt) {

        static IncidentStatusHistoryResponse from(IncidentStatusHistoryEntity entity, String userDisplayName) {
            return new IncidentStatusHistoryResponse(
                    entity.getId(),
                    entity.getFromStatus(),
                    entity.getToStatus(),
                    entity.getComment(),
                    new IncidentStatusHistoryUserResponse(entity.getChangedBy(), userDisplayName),
                    entity.getCreatedAt()
                            .atZone(UserZoneLocalDateTimeParser.SERVER_ZONE)
                            .toOffsetDateTime());
        }
    }

    /** 変更者の表示情報。 */
    public record IncidentStatusHistoryUserResponse(Long id, String displayName) {}
}
