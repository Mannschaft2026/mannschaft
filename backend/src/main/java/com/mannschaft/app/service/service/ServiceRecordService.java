package com.mannschaft.app.service.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.storage.FileTypeValidator;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.service.BulkCreateMode;
import com.mannschaft.app.service.ReactionType;
import com.mannschaft.app.service.ServiceRecordErrorCode;
import com.mannschaft.app.service.ServiceRecordMapper;
import com.mannschaft.app.service.ServiceRecordStatus;
import com.mannschaft.app.service.dto.AttachmentResponse;
import com.mannschaft.app.service.dto.BulkCreateResponse;
import com.mannschaft.app.service.dto.BulkCreateServiceRecordRequest;
import com.mannschaft.app.service.dto.ConfirmResponse;
import com.mannschaft.app.service.dto.CreateServiceRecordRequest;
import com.mannschaft.app.service.dto.CustomFieldValueRequest;
import com.mannschaft.app.service.dto.CustomFieldValueResponse;
import com.mannschaft.app.service.dto.DuplicateServiceRecordRequest;
import com.mannschaft.app.service.dto.ReactionRequest;
import com.mannschaft.app.service.dto.ReactionResponse;
import com.mannschaft.app.service.dto.RegisterAttachmentRequest;
import com.mannschaft.app.service.dto.ServiceHistorySummaryResponse;
import com.mannschaft.app.service.dto.ServiceRecordResponse;
import com.mannschaft.app.service.dto.UpdateServiceRecordRequest;
import com.mannschaft.app.service.dto.UploadUrlRequest;
import com.mannschaft.app.service.dto.UploadUrlResponse;
import com.mannschaft.app.service.entity.ServiceRecordAttachmentEntity;
import com.mannschaft.app.service.entity.ServiceRecordEntity;
import com.mannschaft.app.service.entity.ServiceRecordFieldEntity;
import com.mannschaft.app.service.entity.ServiceRecordReactionEntity;
import com.mannschaft.app.service.entity.ServiceRecordSettingsEntity;
import com.mannschaft.app.service.entity.ServiceRecordValueEntity;
import com.mannschaft.app.service.repository.ServiceRecordAttachmentRepository;
import com.mannschaft.app.service.repository.ServiceRecordFieldRepository;
import com.mannschaft.app.service.repository.ServiceRecordReactionRepository;
import com.mannschaft.app.service.repository.ServiceRecordRepository;
import com.mannschaft.app.service.repository.ServiceRecordSettingsRepository;
import com.mannschaft.app.service.repository.ServiceRecordValueRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * サービス記録サービス。記録のCRUD・一括作成・複製・確定・検索を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ServiceRecordService {

    private final ServiceRecordRepository recordRepository;
    private final ServiceRecordFieldRepository fieldRepository;
    private final ServiceRecordValueRepository valueRepository;
    private final ServiceRecordAttachmentRepository attachmentRepository;
    private final ServiceRecordSettingsRepository settingsRepository;
    private final ServiceRecordReactionRepository reactionRepository;
    private final ServiceRecordMapper mapper;
    private final ObjectMapper objectMapper;
    private final NameResolverService nameResolverService;
    private final StorageService storageService;
    private final StorageAclService storageAclService;
    private final StorageAccessService storageAccessService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final DomainEventPublisher eventPublisher;

    /** F00.5 メンバーシップ・ロール判定のスコープ種別（チーム）。 */
    private static final String SCOPE_TEAM = "TEAM";

    private static final long MAX_FILE_SIZE = 10 * 1024 * 1024; // 10MB
    /**
     * 許可 MIME タイプ（サービス記録添付: 画像 + PDF）。
     * {@link FileTypeValidator} の定数を合成して使用する。
     */
    private static final java.util.Set<String> ALLOWED_CONTENT_TYPES;

    static {
        var merged = new java.util.HashSet<String>(FileTypeValidator.ALLOWED_IMAGE_TYPES);
        merged.add("application/pdf");
        ALLOWED_CONTENT_TYPES = java.util.Collections.unmodifiableSet(merged);
    }
    private static final int MAX_ATTACHMENTS = 5;
    private static final int MAX_BULK_RECORDS = 20;
    private static final Duration DOWNLOAD_TTL = Duration.ofMinutes(5);
    /** 応答に載せるカスタム項目の並び。 */
    private static final Comparator<ServiceRecordFieldEntity> FIELD_ORDER =
            Comparator.comparing(ServiceRecordFieldEntity::getSortOrder).thenComparing(ServiceRecordFieldEntity::getId);

    // ==================== サービス記録 CRUD ====================

    /**
     * チーム内のサービス履歴一覧を取得する。
     */
    public Page<ServiceRecordResponse> listRecords(Long teamId, Long actorUserId, Long memberUserId, Long staffUserId,
                                                    LocalDate serviceDateFrom, LocalDate serviceDateTo,
                                                    String titleLike, String status,
                                                    Map<Long, String> customFieldFilters,
                                                    Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, SCOPE_TEAM);

        // F07.1 §5「メンバー閲覧制限」: 管理者以外は見える記録だけに絞る（件数も絞り込み後になるよう検索条件に入れる）
        Specification<ServiceRecordEntity> spec = viewScope(actorUserId, teamId).toSpecification()
                .and((root, query, cb) -> cb.equal(root.get("teamId"), teamId));

        if (memberUserId != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("memberUserId"), memberUserId));
        }
        if (staffUserId != null) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("staffUserId"), staffUserId));
        }
        if (serviceDateFrom != null) {
            spec = spec.and((root, query, cb) -> cb.greaterThanOrEqualTo(root.get("serviceDate"), serviceDateFrom));
        }
        if (serviceDateTo != null) {
            spec = spec.and((root, query, cb) -> cb.lessThanOrEqualTo(root.get("serviceDate"), serviceDateTo));
        }
        if (titleLike != null && !titleLike.isBlank()) {
            spec = spec.and((root, query, cb) -> cb.like(root.get("title"), "%" + titleLike + "%"));
        }
        if (status != null && !status.isBlank()) {
            spec = spec.and((root, query, cb) -> cb.equal(root.get("status"), ServiceRecordStatus.valueOf(status)));
        }

        return toRecordResponses(recordRepository.findAll(spec, pageable));
    }

    /**
     * サービス履歴詳細を取得する。
     */
    public ServiceRecordResponse getRecord(Long teamId, Long id, Long actorUserId) {
        // 認可（読み取りの共通の門）を存在確認より先に行い、非所属者には対象の有無によらず同一応答にする
        // （取得は findRecordOrThrow で path の teamId に束縛されるため、認可対象と取得対象のスコープは一致する）。
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, SCOPE_TEAM);
        ServiceRecordEntity entity = findRecordOrThrow(teamId, id);
        // F07.1 §5「メンバー閲覧制限」: 見えない記録は存在しない記録と同じ 404 にし、有無を漏らさない
        if (!viewScope(actorUserId, teamId).canView(entity)) {
            throw new BusinessException(ServiceRecordErrorCode.RECORD_NOT_FOUND);
        }
        return toRecordResponse(entity, null);
    }

    /**
     * サービス記録を作成する。
     */
    @Transactional
    public ServiceRecordResponse createRecord(Long teamId, Long currentUserId,
                                               CreateServiceRecordRequest request) {
        // createは作成先スコープ（request/pathのteamId）でcheckAdminOrAbove。
        requireAdminWithinCap(currentUserId, teamId, SCOPE_TEAM);
        // CMP-261216-1048: 担当者は null でなければ検証する（不成立は 422 SERVICE_RECORD_023。権限の 403 の後）
        requireStaffInTeam(request.getStaffUserId(), teamId);
        requireTargetMemberIn(eligibleTargetMembers(teamId, List.of(request)), request.getMemberUserId());
        return createRecordAuthorized(teamId, request);
    }

    /**
     * 認可済みの入口（単件作成・一括作成）から呼ぶ作成処理。認可は入口で 1 回だけ行い、ここでは行わない
     * （一括作成のループから件数分の認可・上限判定を走らせない）。
     */
    private ServiceRecordResponse createRecordAuthorized(Long teamId, CreateServiceRecordRequest request) {
        ServiceRecordStatus recordStatus = request.getStatus() != null
                ? EnumInputParser.parse(ServiceRecordStatus.class, request.getStatus(), "status")
                : ServiceRecordStatus.DRAFT;

        ServiceRecordEntity entity = ServiceRecordEntity.builder()
                .teamId(teamId)
                .memberUserId(request.getMemberUserId())
                .staffUserId(request.getStaffUserId())
                .serviceDate(request.getServiceDate())
                .title(request.getTitle())
                .note(request.getNote())
                .durationMinutes(request.getDurationMinutes())
                .status(recordStatus)
                .build();

        ServiceRecordEntity saved = recordRepository.save(entity);

        if (request.getCustomFields() != null) {
            saveCustomFieldValues(saved.getId(), teamId, request.getCustomFields(), recordStatus);
        }

        log.info("サービス記録作成: teamId={}, recordId={}, status={}", teamId, saved.getId(), recordStatus);
        return toRecordResponse(saved, null);
    }

    /**
     * サービス記録を更新する。
     */
    @Transactional
    public ServiceRecordResponse updateRecord(Long teamId, Long id, Long actorUserId,
                                               UpdateServiceRecordRequest request) {
        ServiceRecordEntity entity = findRecordOrThrow(teamId, id);
        // BOLA厳禁: entity 由来 teamId で認可する。
        requireAdminWithinCap(actorUserId, entity.getTeamId(), SCOPE_TEAM);
        // CMP-261216-1048: 送られた担当者は、変えていなくても null でなければ毎回検証する
        //（カルテと同じ裁定。不成立は 422 SERVICE_RECORD_023 で行は変えない。記録の 404・権限の 403 の後）
        requireStaffInTeam(request.getStaffUserId(), entity.getTeamId());
        // 対象者は変えたときだけ検証する（脱退した人の古い記録も、対象者を変えなければ直せる）
        if (!Objects.equals(entity.getMemberUserId(), request.getMemberUserId())) {
            requireTargetMemberIn(scopeContentAccessGate.filterActiveMemberKindMembers(
                    entity.getTeamId(), List.of(request.getMemberUserId())), request.getMemberUserId());
        }

        entity.update(
                request.getMemberUserId(),
                request.getStaffUserId(),
                request.getServiceDate(),
                request.getTitle(),
                request.getNote(),
                request.getDurationMinutes());

        ServiceRecordEntity saved = recordRepository.save(entity);

        if (request.getCustomFields() != null) {
            valueRepository.deleteByServiceRecordId(id);
            saveCustomFieldValues(id, teamId, request.getCustomFields(), entity.getStatus());
        }

        log.info("サービス記録更新: recordId={}", id);
        return toRecordResponse(saved, null);
    }

    /**
     * 下書き記録を確定する。
     */
    @Transactional
    public ConfirmResponse confirmRecord(Long teamId, Long id, Long actorUserId) {
        ServiceRecordEntity entity = findRecordOrThrow(teamId, id);
        // BOLA厳禁: entity 由来 teamId で認可する。
        requireAdminWithinCap(actorUserId, entity.getTeamId(), SCOPE_TEAM);

        if (entity.getStatus() == ServiceRecordStatus.CONFIRMED) {
            throw new BusinessException(ServiceRecordErrorCode.ALREADY_CONFIRMED);
        }

        // 必須フィールドチェック
        validateRequiredFields(id, teamId);

        entity.confirm();
        recordRepository.save(entity);

        log.info("サービス記録確定: recordId={}", id);
        return ConfirmResponse.builder()
                .id(id)
                .status("CONFIRMED")
                .confirmedAt(LocalDateTime.now())
                .build();
    }

    /**
     * サービス記録を論理削除する。
     */
    @Transactional
    public void deleteRecord(Long teamId, Long id, Long actorUserId) {
        ServiceRecordEntity entity = findRecordOrThrow(teamId, id);
        // BOLA厳禁: entity 由来 teamId で認可する。
        requireAdminWithinCap(actorUserId, entity.getTeamId(), SCOPE_TEAM);
        attachmentRepository.findByServiceRecordIdOrderBySortOrder(id).forEach(this::releaseAttachment);
        entity.softDelete();
        recordRepository.save(entity);
        log.info("サービス記録削除: recordId={}", id);
    }

    /**
     * 既存記録を複製する。
     */
    @Transactional
    public ServiceRecordResponse duplicateRecord(Long teamId, Long id, Long currentUserId,
                                                  DuplicateServiceRecordRequest request) {
        ServiceRecordEntity original = findRecordOrThrow(teamId, id);
        // BOLA厳禁: entity 由来 teamId で認可する（複製は新規作成に相当するため checkAdminOrAbove）。
        requireAdminWithinCap(currentUserId, original.getTeamId(), SCOPE_TEAM);

        LocalDate serviceDate = request != null && request.getServiceDate() != null
                ? request.getServiceDate() : LocalDate.now();
        Long staffUserId = request != null && request.getStaffUserId() != null
                ? request.getStaffUserId() : currentUserId;
        // CMP-261216-1048: 省略時に入る操作者も含めて検証する（操作者が担当者になれない人なら 422 SERVICE_RECORD_023。
        // 担当者を黙って外したり別人に差し替えたりしない。設計書 F07.1「担当者（staff_user_id）の条件」）
        requireStaffInTeam(staffUserId, teamId);

        ServiceRecordEntity duplicate = ServiceRecordEntity.builder()
                .teamId(teamId)
                .memberUserId(original.getMemberUserId())
                .staffUserId(staffUserId)
                .serviceDate(serviceDate)
                .title(original.getTitle())
                .note(original.getNote())
                .durationMinutes(original.getDurationMinutes())
                .status(ServiceRecordStatus.DRAFT)
                .build();

        ServiceRecordEntity saved = recordRepository.save(duplicate);

        // カスタムフィールド値をコピー
        List<ServiceRecordValueEntity> originalValues = valueRepository.findByServiceRecordId(id);
        for (ServiceRecordValueEntity ov : originalValues) {
            ServiceRecordValueEntity copy = ServiceRecordValueEntity.builder()
                    .serviceRecordId(saved.getId())
                    .fieldId(ov.getFieldId())
                    .value(ov.getValue())
                    .build();
            valueRepository.save(copy);
        }

        log.info("サービス記録複製: originalId={}, newId={}", id, saved.getId());
        return toRecordResponse(saved, id);
    }

    /**
     * 一括作成する。
     */
    @Transactional
    public BulkCreateResponse bulkCreate(Long teamId, Long currentUserId,
                                          BulkCreateServiceRecordRequest request) {
        // bulkCreateBestEffort は例外を個別レコードのFAILED扱いに丸めてしまうため、
        // 認可はここで先に検証し top-level 403 として即座に拒否する。
        requireAdminWithinCap(currentUserId, teamId, SCOPE_TEAM);

        if (request.getRecords().size() > MAX_BULK_RECORDS) {
            throw new BusinessException(ServiceRecordErrorCode.BULK_LIMIT_EXCEEDED);
        }

        BulkCreateMode mode = EnumInputParser.parse(BulkCreateMode.class, request.getMode(), "mode");

        // CMP-261216-1048: 担当者の検証は入口で 1 回の一括判定にまとめる（ループで 1 件ずつ DB を引かない）。
        // records の要素は @NotNull でないため null が混ざりうる。集計では null 要素を除き、その行の失敗は従来どおり
        // 行ごとの処理に任せる（BEST_EFFORT はその行だけ FAILED、ALL_OR_NOTHING は全体が失敗して 1 行も残らない）。
        Set<Long> eligibleStaff = scopeContentAccessGate.filterActiveTeamStaff(teamId,
                request.getRecords().stream().filter(Objects::nonNull)
                        .map(CreateServiceRecordRequest::getStaffUserId).toList());
        // 対象者も同じく入口で 1 回の一括判定にまとめる
        Set<Long> eligibleMembers = eligibleTargetMembers(teamId, request.getRecords());

        if (mode == BulkCreateMode.ALL_OR_NOTHING) {
            // 1 件でも担当者・対象者になれない人がいれば、1 行も保存せずに 422
            request.getRecords().stream().filter(Objects::nonNull)
                    .forEach(req -> requireStaffIn(eligibleStaff, req.getStaffUserId()));
            request.getRecords().stream().filter(Objects::nonNull)
                    .forEach(req -> requireTargetMemberIn(eligibleMembers, req.getMemberUserId()));
            return bulkCreateAllOrNothing(teamId, currentUserId, request.getRecords());
        } else {
            return bulkCreateBestEffort(teamId, currentUserId, request.getRecords(), eligibleStaff, eligibleMembers);
        }
    }

    /**
     * 特定メンバーの履歴一覧を取得する。
     */
    public Page<ServiceRecordResponse> getMemberHistory(Long teamId, Long userId, Long actorUserId,
                                                         Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, SCOPE_TEAM);
        Specification<ServiceRecordEntity> spec = viewScope(actorUserId, teamId).toSpecification()
                .and((root, query, cb) -> cb.equal(root.get("teamId"), teamId))
                .and((root, query, cb) -> cb.equal(root.get("memberUserId"), userId));
        return toRecordResponses(recordRepository.findAll(spec, pageable));
    }

    /**
     * 特定メンバーの履歴サマリーを取得する。
     */
    public ServiceHistorySummaryResponse getMemberSummary(Long teamId, Long userId, Long actorUserId, int months) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, SCOPE_TEAM);
        LocalDate fromDate = LocalDate.now().minusMonths(months);
        // 見えない対象者は空の集計にする（findForSummary は確定済みだけを返すので、本人なら絞り込みは要らない）
        List<ServiceRecordEntity> records = viewScope(actorUserId, teamId).canViewMember(userId)
                ? recordRepository.findForSummary(teamId, userId, fromDate)
                : List.of();

        long totalCount = records.size();
        long totalDuration = records.stream()
                .filter(r -> r.getDurationMinutes() != null)
                .mapToLong(ServiceRecordEntity::getDurationMinutes)
                .sum();
        long avgDuration = totalCount > 0 ? totalDuration / totalCount : 0;

        LocalDate lastServiceDate = records.stream()
                .map(ServiceRecordEntity::getServiceDate)
                .max(LocalDate::compareTo)
                .orElse(null);

        long daysSince = lastServiceDate != null
                ? ChronoUnit.DAYS.between(lastServiceDate, LocalDate.now()) : 0;

        // 月別集計
        Map<YearMonth, long[]> monthlyMap = new LinkedHashMap<>();
        for (int i = 0; i < months; i++) {
            YearMonth ym = YearMonth.now().minusMonths(i);
            monthlyMap.put(ym, new long[]{0, 0});
        }
        for (ServiceRecordEntity r : records) {
            YearMonth ym = YearMonth.from(r.getServiceDate());
            long[] counts = monthlyMap.get(ym);
            if (counts != null) {
                counts[0]++;
                counts[1] += r.getDurationMinutes() != null ? r.getDurationMinutes() : 0;
            }
        }
        List<ServiceHistorySummaryResponse.MonthlyCount> monthlyCounts = monthlyMap.entrySet().stream()
                .map(e -> ServiceHistorySummaryResponse.MonthlyCount.builder()
                        .month(e.getKey().format(DateTimeFormatter.ofPattern("yyyy-MM")))
                        .count(e.getValue()[0])
                        .durationMinutes(e.getValue()[1])
                        .build())
                .collect(Collectors.toList());

        // 担当スタッフ Top
        Map<Long, Long> staffCounts = records.stream()
                .filter(r -> r.getStaffUserId() != null)
                .collect(Collectors.groupingBy(ServiceRecordEntity::getStaffUserId, Collectors.counting()));
        Map<Long, String> staffNames = nameResolverService.resolveUserDisplayNames(staffCounts.keySet());
        List<ServiceHistorySummaryResponse.TopStaff> topStaff = staffCounts.entrySet().stream()
                .sorted(Map.Entry.<Long, Long>comparingByValue().reversed())
                .limit(5)
                .map(e -> ServiceHistorySummaryResponse.TopStaff.builder()
                        .staffUserId(e.getKey())
                        .staffName(staffNames.getOrDefault(e.getKey(), ""))
                        .count(e.getValue())
                        .build())
                .collect(Collectors.toList());

        return ServiceHistorySummaryResponse.builder()
                .memberUserId(userId)
                .totalCount(totalCount)
                .totalDurationMinutes(totalDuration)
                .averageDurationMinutes(avgDuration)
                .lastServiceDate(lastServiceDate)
                .daysSinceLastService(daysSince)
                .monthlyCounts(monthlyCounts)
                .topStaff(topStaff)
                .build();
    }

    /**
     * 指定したチームのうち、ダッシュボード共有が有効なチームの、自分の確定済みのサービス履歴を取得する
     * （設定行が無いチームは無効として扱う）。対象のチームの決定とチーム名の解決は {@link MyServiceRecordQueryService} が行う。
     */
    public Page<ServiceRecordResponse> getMyRecords(Long userId, List<Long> teamIds, Pageable pageable) {
        List<ServiceRecordSettingsEntity> enabledSettings = teamIds.isEmpty()
                ? List.of()
                : settingsRepository.findByTeamIdInAndIsDashboardEnabledTrue(teamIds);

        if (enabledSettings.isEmpty()) {
            return Page.empty(pageable);
        }

        List<Long> enabledTeamIds = enabledSettings.stream()
                .map(ServiceRecordSettingsEntity::getTeamId)
                .collect(Collectors.toList());

        Page<ServiceRecordEntity> page = recordRepository.findMyRecords(userId, enabledTeamIds, pageable);

        // リアクション情報を取得
        List<Long> recordIds = page.getContent().stream()
                .map(ServiceRecordEntity::getId)
                .collect(Collectors.toList());
        List<ServiceRecordReactionEntity> reactions = recordIds.isEmpty()
                ? Collections.emptyList()
                : reactionRepository.findByServiceRecordIdIn(recordIds);

        Map<Long, ServiceRecordReactionEntity> myReactions = reactions.stream()
                .filter(r -> r.getUserId().equals(userId))
                .collect(Collectors.toMap(ServiceRecordReactionEntity::getServiceRecordId, r -> r));

        Map<Long, Map<String, Integer>> reactionSummaries = new HashMap<>();
        for (ServiceRecordReactionEntity r : reactions) {
            reactionSummaries.computeIfAbsent(r.getServiceRecordId(), k -> {
                Map<String, Integer> summary = new HashMap<>();
                summary.put("LIKE", 0);
                summary.put("THANKS", 0);
                summary.put("GREAT", 0);
                return summary;
            }).merge(r.getReactionType().name(), 1, Integer::sum);
        }

        // settings をチームIDでマップ化
        Map<Long, ServiceRecordSettingsEntity> settingsMap = enabledSettings.stream()
                .collect(Collectors.toMap(ServiceRecordSettingsEntity::getTeamId, s -> s));

        return toRecordResponses(page).map(response -> {
            ServiceRecordReactionEntity myReaction = myReactions.get(response.getId());
            Map<String, Integer> summary = reactionSummaries.getOrDefault(response.getId(),
                    Map.of("LIKE", 0, "THANKS", 0, "GREAT", 0));
            ServiceRecordSettingsEntity settings = settingsMap.get(response.getTeamId());
            boolean reactionEnabled = settings != null && Boolean.TRUE.equals(settings.getIsReactionEnabled());
            return response.toBuilder()
                    .myReaction(myReaction != null ? myReaction.getReactionType().name() : null)
                    .reactionSummary(summary)
                    .isReactionEnabled(reactionEnabled)
                    .build();
        });
    }

    // ==================== リアクション ====================

    /**
     * リアクションを追加（トグル更新）する。
     */
    @Transactional
    public ReactionResponse addReaction(Long teamId, Long recordId, Long userId, ReactionRequest request) {
        ServiceRecordEntity record = findRecordOrThrow(teamId, recordId);
        // BOLA厳禁: entity 由来 teamId で認可する（本人確認は下の NOT_OWN_RECORD チェックが別途行う）。
        // 本人の記録へのリアクション（応答もリアクション 1 件のみ）。中身を返さない書き込み用の在籍確認。
        scopeContentAccessGate.checkMembershipForWrite(userId, record.getTeamId(), SCOPE_TEAM);

        // ダッシュボード共有・リアクション有効チェック
        ServiceRecordSettingsEntity settings = settingsRepository.findByTeamId(teamId)
                .orElseThrow(() -> new BusinessException(ServiceRecordErrorCode.SETTINGS_NOT_FOUND));
        if (!Boolean.TRUE.equals(settings.getIsDashboardEnabled())) {
            throw new BusinessException(ServiceRecordErrorCode.DASHBOARD_NOT_ENABLED);
        }
        if (!Boolean.TRUE.equals(settings.getIsReactionEnabled())) {
            throw new BusinessException(ServiceRecordErrorCode.REACTION_NOT_ENABLED);
        }

        // 自分の記録のみ
        if (!record.getMemberUserId().equals(userId)) {
            throw new BusinessException(ServiceRecordErrorCode.NOT_OWN_RECORD);
        }

        ReactionType reactionType = EnumInputParser.parse(ReactionType.class, request.getReactionType(), "reactionType");

        Optional<ServiceRecordReactionEntity> existing =
                reactionRepository.findByServiceRecordIdAndUserId(recordId, userId);

        ServiceRecordReactionEntity reaction;
        if (existing.isPresent()) {
            reaction = existing.get();
            reaction.updateReactionType(reactionType);
            reactionRepository.save(reaction);
        } else {
            reaction = ServiceRecordReactionEntity.builder()
                    .serviceRecordId(recordId)
                    .userId(userId)
                    .reactionType(reactionType)
                    .build();
            reaction = reactionRepository.save(reaction);
        }

        log.info("リアクション追加: recordId={}, userId={}, type={}", recordId, userId, reactionType);
        return ReactionResponse.builder()
                .serviceRecordId(recordId)
                .reactionType(reaction.getReactionType().name())
                .createdAt(reaction.getCreatedAt())
                .build();
    }

    /**
     * リアクションを削除する。
     */
    @Transactional
    public void deleteReaction(Long teamId, Long recordId, Long userId) {
        ServiceRecordEntity record = findRecordOrThrow(teamId, recordId);
        // BOLA厳禁: entity 由来 teamId で認可する（削除自体は userId 紐付けで自ユーザー分のみ）。
        scopeContentAccessGate.checkMembershipForWrite(userId, record.getTeamId(), SCOPE_TEAM);
        reactionRepository.deleteByServiceRecordIdAndUserId(recordId, userId);
        log.info("リアクション削除: recordId={}, userId={}", recordId, userId);
    }

    // ==================== 添付ファイル ====================

    /**
     * アップロード用 Pre-signed URL を発行する。
     */
    @Transactional
    public UploadUrlResponse generateUploadUrl(Long teamId, Long recordId, Long actorUserId,
                                                UploadUrlRequest request) {
        ServiceRecordEntity record = findRecordOrThrow(teamId, recordId);
        // BOLA厳禁: entity 由来 teamId で認可する。
        requireAdminWithinCap(actorUserId, record.getTeamId(), SCOPE_TEAM);

        // ブロックリスト優先（危険な MIME タイプを明示排除）
        if (FileTypeValidator.isBlocked(request.getContentType())) {
            throw new BusinessException(ServiceRecordErrorCode.INVALID_CONTENT_TYPE);
        }
        if (!FileTypeValidator.isAllowed(request.getContentType(), ALLOWED_CONTENT_TYPES)) {
            throw new BusinessException(ServiceRecordErrorCode.INVALID_CONTENT_TYPE);
        }
        if (request.getFileSize() > MAX_FILE_SIZE) {
            throw new BusinessException(ServiceRecordErrorCode.FILE_SIZE_EXCEEDED);
        }

        long currentCount = attachmentRepository.countByServiceRecordId(recordId);
        if (currentCount >= MAX_ATTACHMENTS) {
            throw new BusinessException(ServiceRecordErrorCode.ATTACHMENT_LIMIT_EXCEEDED);
        }

        String fileKey = String.format("service-records/%d/%d/%s", teamId, recordId, UUID.randomUUID());

        String uploadUrl = storageService.generateUploadUrl(
                fileKey, request.getContentType(), Duration.ofSeconds(600)).uploadUrl();
        storageAclService.registerPending(fileKey, actorUserId, StorageAclScope.team(record.getTeamId()),
                request.getContentType(), Duration.ofSeconds(600),
                new StorageAclContentReference("SERVICE_RECORD", recordId.toString()));

        return UploadUrlResponse.builder()
                .uploadUrl(uploadUrl)
                .fileKey(fileKey)
                .expiresIn(600)
                .build();
    }

    /**
     * 添付ファイルメタデータを登録する。
     */
    @Transactional
    public AttachmentResponse registerAttachment(Long teamId, Long recordId, Long actorUserId,
                                                  RegisterAttachmentRequest request) {
        ServiceRecordEntity record = findRecordOrThrow(teamId, recordId);
        // BOLA厳禁: entity 由来 teamId で認可する。
        requireAdminWithinCap(actorUserId, record.getTeamId(), SCOPE_TEAM);

        long currentCount = attachmentRepository.countByServiceRecordId(recordId);
        if (currentCount >= MAX_ATTACHMENTS) {
            throw new BusinessException(ServiceRecordErrorCode.ATTACHMENT_LIMIT_EXCEEDED);
        }

        ServiceRecordAttachmentEntity entity = ServiceRecordAttachmentEntity.builder()
                .serviceRecordId(recordId)
                .fileKey(request.getFileKey())
                .fileName(request.getFileName())
                .contentType(request.getContentType())
                .fileSize(request.getFileSize())
                .sortOrder(request.getSortOrder() != null ? request.getSortOrder() : 0)
                .build();

        ServiceRecordAttachmentEntity saved = attachmentRepository.save(entity);
        storageAclService.claimPending(request.getFileKey(), actorUserId, StorageAclScope.team(record.getTeamId()),
                new StorageAclContentReference("SERVICE_RECORD", recordId.toString()),
                new StorageAclAttachmentBinding("SERVICE_RECORD_ATTACHMENT", saved.getId().toString()));
        log.info("添付ファイル登録: recordId={}, attachmentId={}", recordId, saved.getId());
        return mapper.toAttachmentResponse(saved);
    }

    /**
     * 添付ファイルを削除する。
     */
    @Transactional
    public void deleteAttachment(Long teamId, Long recordId, Long attachmentId, Long actorUserId) {
        ServiceRecordEntity record = findRecordOrThrow(teamId, recordId);
        // BOLA厳禁: entity 由来 teamId で認可する。
        requireAdminWithinCap(actorUserId, record.getTeamId(), SCOPE_TEAM);
        ServiceRecordAttachmentEntity attachment = attachmentRepository
                .findByIdAndServiceRecordId(attachmentId, recordId)
                .orElseThrow(() -> new BusinessException(ServiceRecordErrorCode.ATTACHMENT_NOT_FOUND));
        releaseAttachment(attachment);
        attachmentRepository.delete(attachment);
        eventPublisher.publish(new S3ObjectDeleteEvent(attachment.getFileKey()));
        log.info("添付ファイル削除: recordId={}, attachmentId={}", recordId, attachmentId);
    }

    // ==================== プライベートメソッド ====================

    private ServiceRecordEntity findRecordOrThrow(Long teamId, Long id) {
        return recordRepository.findByIdAndTeamId(id, teamId)
                .orElseThrow(() -> new BusinessException(ServiceRecordErrorCode.RECORD_NOT_FOUND));
    }

    private ServiceRecordViewScope viewScope(Long actorUserId, Long teamId) {
        return ServiceRecordViewScope.resolve(scopeContentAccessGate, settingsRepository, actorUserId, teamId);
    }

    private void releaseAttachment(ServiceRecordAttachmentEntity attachment) {
        storageAclService.releaseClaimed(attachment.getFileKey(),
                new StorageAclAttachmentBinding("SERVICE_RECORD_ATTACHMENT", attachment.getId().toString()));
    }

    private void saveCustomFieldValues(Long recordId, Long teamId,
                                        List<CustomFieldValueRequest> customFields,
                                        ServiceRecordStatus status) {
        Map<Long, ServiceRecordFieldEntity> fieldMap = fieldRepository.findByTeamIdAndIsActiveTrue(teamId)
                .stream()
                .collect(Collectors.toMap(ServiceRecordFieldEntity::getId, f -> f));

        for (CustomFieldValueRequest cf : customFields) {
            ServiceRecordFieldEntity field = fieldMap.get(cf.getFieldId());
            if (field == null) {
                throw new BusinessException(ServiceRecordErrorCode.FIELD_NOT_FOUND);
            }

            // 値が非空の場合、フィールド型に応じたバリデーションを実行
            if (cf.getValue() != null && !cf.getValue().isBlank()) {
                validateFieldValue(field, cf.getValue());
            }

            ServiceRecordValueEntity value = ServiceRecordValueEntity.builder()
                    .serviceRecordId(recordId)
                    .fieldId(cf.getFieldId())
                    .value(cf.getValue())
                    .build();
            valueRepository.save(value);
        }

        // CONFIRMED の場合のみ必須チェック
        if (status == ServiceRecordStatus.CONFIRMED) {
            validateRequiredFields(recordId, teamId);
        }
    }

    /**
     * フィールド型に応じた値バリデーションを実行する。
     */
    private void validateFieldValue(ServiceRecordFieldEntity field, String value) {
        switch (field.getFieldType()) {
            case NUMBER -> {
                try {
                    new BigDecimal(value);
                } catch (NumberFormatException e) {
                    throw new BusinessException(ServiceRecordErrorCode.FIELD_VALUE_INVALID);
                }
            }
            case DATE -> {
                try {
                    LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE);
                } catch (DateTimeParseException e) {
                    throw new BusinessException(ServiceRecordErrorCode.FIELD_VALUE_INVALID);
                }
            }
            case SELECT -> {
                List<String> options = parseOptions(field.getOptions());
                if (!options.contains(value)) {
                    throw new BusinessException(ServiceRecordErrorCode.FIELD_VALUE_INVALID);
                }
            }
            case MULTISELECT -> {
                List<String> options = parseOptions(field.getOptions());
                List<String> selectedValues;
                try {
                    selectedValues = objectMapper.readValue(value, new TypeReference<>() {});
                } catch (JsonProcessingException e) {
                    throw new BusinessException(ServiceRecordErrorCode.FIELD_VALUE_INVALID);
                }
                for (String sv : selectedValues) {
                    if (!options.contains(sv)) {
                        throw new BusinessException(ServiceRecordErrorCode.FIELD_VALUE_INVALID);
                    }
                }
            }
            case CHECKBOX -> {
                if (!"true".equals(value) && !"false".equals(value)) {
                    throw new BusinessException(ServiceRecordErrorCode.FIELD_VALUE_INVALID);
                }
            }
            default -> {
                // TEXT: バリデーション不要
            }
        }
    }

    /**
     * フィールドの options JSON を文字列リストにパースする。
     */
    private List<String> parseOptions(String optionsJson) {
        if (optionsJson == null || optionsJson.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(optionsJson, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            log.warn("options JSONパース失敗: {}", optionsJson, e);
            return Collections.emptyList();
        }
    }

    private void validateRequiredFields(Long recordId, Long teamId) {
        List<ServiceRecordFieldEntity> requiredFields = fieldRepository.findByTeamIdAndIsActiveTrue(teamId)
                .stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsRequired()))
                .collect(Collectors.toList());

        List<ServiceRecordValueEntity> values = valueRepository.findByServiceRecordId(recordId);
        Map<Long, String> valueMap = values.stream()
                .collect(Collectors.toMap(ServiceRecordValueEntity::getFieldId, v -> v.getValue() != null ? v.getValue() : ""));

        for (ServiceRecordFieldEntity field : requiredFields) {
            String val = valueMap.get(field.getId());
            if (val == null || val.isBlank()) {
                throw new BusinessException(ServiceRecordErrorCode.REQUIRED_FIELD_MISSING);
            }
        }
    }

    private ServiceRecordResponse toRecordResponse(ServiceRecordEntity entity, Long duplicatedFrom) {
        return toRecordResponses(List.of(entity)).get(0).toBuilder().duplicatedFrom(duplicatedFrom).build();
    }

    private Page<ServiceRecordResponse> toRecordResponses(Page<ServiceRecordEntity> page) {
        Map<Long, ServiceRecordResponse> responses = toRecordResponses(page.getContent()).stream()
                .collect(Collectors.toMap(ServiceRecordResponse::getId, response -> response));
        return page.map(entity -> responses.get(entity.getId()));
    }

    /**
     * 記録を応答へ変換する。値・項目定義・添付・添付の URL は全件分をまとめて引く（記録ごとに照会しない）。
     */
    private List<ServiceRecordResponse> toRecordResponses(List<ServiceRecordEntity> records) {
        if (records.isEmpty()) {
            return List.of();
        }
        List<Long> recordIds = records.stream().map(ServiceRecordEntity::getId).toList();
        Map<Long, List<ServiceRecordValueEntity>> values =
                valueRepository.findByServiceRecordIdInOrderByIdAsc(recordIds).stream()
                        .collect(Collectors.groupingBy(ServiceRecordValueEntity::getServiceRecordId));
        Map<Long, Map<Long, ServiceRecordFieldEntity>> fields = fieldRepository
                .findByTeamIdIn(records.stream().map(ServiceRecordEntity::getTeamId).distinct().toList()).stream()
                .collect(Collectors.groupingBy(ServiceRecordFieldEntity::getTeamId,
                        Collectors.toMap(ServiceRecordFieldEntity::getId, field -> field)));
        Map<Long, List<AttachmentResponse>> attachments = toAttachmentResponses(records, recordIds);

        return records.stream().map(entity -> {
            Map<Long, ServiceRecordFieldEntity> teamFields = fields.getOrDefault(entity.getTeamId(), Map.of());
            return ServiceRecordResponse.builder()
                    .id(entity.getId())
                    .teamId(entity.getTeamId())
                    .memberUserId(entity.getMemberUserId())
                    .staffUserId(entity.getStaffUserId())
                    .serviceDate(entity.getServiceDate())
                    .title(entity.getTitle())
                    .note(entity.getNote())
                    .durationMinutes(entity.getDurationMinutes())
                    .status(entity.getStatus().name())
                    .customFields(values.getOrDefault(entity.getId(), List.of()).stream()
                            .filter(value -> teamFields.containsKey(value.getFieldId()))
                            .sorted(Comparator.comparing(value -> teamFields.get(value.getFieldId()), FIELD_ORDER))
                            .map(value -> mapper.toCustomFieldValueResponse(value, teamFields.get(value.getFieldId())))
                            .toList())
                    .attachments(attachments.getOrDefault(entity.getId(), List.of()))
                    .createdAt(entity.getCreatedAt())
                    .build();
        }).toList();
    }

    /** 記録 ID → 添付（並び順）。URL を発行できない添付は含めない。 */
    private Map<Long, List<AttachmentResponse>> toAttachmentResponses(
            List<ServiceRecordEntity> records, List<Long> recordIds) {
        List<ServiceRecordAttachmentEntity> attachments =
                attachmentRepository.findByServiceRecordIdInOrderBySortOrderAscIdAsc(recordIds);
        Map<Long, Long> teamIds = records.stream()
                .collect(Collectors.toMap(ServiceRecordEntity::getId, ServiceRecordEntity::getTeamId));
        // 照会は 1 回にまとめるが、スコープと親の照合は添付ごとに、その添付が属する記録で行う
        Map<String, String> downloadUrls = storageAccessService.generateDownloadUrlsForList(
                attachments.stream()
                        .map(attachment -> new StorageAclDownloadRequest(
                                attachment.getFileKey(),
                                StorageAclScope.team(teamIds.get(attachment.getServiceRecordId())),
                                new StorageAclContentReference(
                                        "SERVICE_RECORD", attachment.getServiceRecordId().toString()),
                                new StorageAclAttachmentBinding(
                                        "SERVICE_RECORD_ATTACHMENT", attachment.getId().toString())))
                        .toList(),
                DOWNLOAD_TTL);
        return attachments.stream()
                .filter(attachment -> downloadUrls.containsKey(attachment.getFileKey()))
                .collect(Collectors.groupingBy(ServiceRecordAttachmentEntity::getServiceRecordId,
                        Collectors.mapping(attachment -> AttachmentResponse.builder()
                                .id(attachment.getId())
                                .fileName(attachment.getFileName())
                                .contentType(attachment.getContentType())
                                .fileSize(attachment.getFileSize())
                                .sortOrder(attachment.getSortOrder())
                                .downloadUrl(downloadUrls.get(attachment.getFileKey()))
                                .createdAt(attachment.getCreatedAt())
                                .build(), Collectors.toList())));
    }

    private BulkCreateResponse bulkCreateAllOrNothing(Long teamId, Long currentUserId,
                                                       List<CreateServiceRecordRequest> records) {
        List<BulkCreateResponse.BulkRecordEntry> entries = new ArrayList<>();
        for (CreateServiceRecordRequest req : records) {
            ServiceRecordResponse response = createRecordAuthorized(teamId, req);
            entries.add(BulkCreateResponse.BulkRecordEntry.builder()
                    .id(response.getId())
                    .title(response.getTitle())
                    .status(response.getStatus())
                    .build());
        }
        return BulkCreateResponse.builder()
                .createdCount(entries.size())
                .records(entries)
                .build();
    }

    private BulkCreateResponse bulkCreateBestEffort(Long teamId, Long currentUserId,
                                                     List<CreateServiceRecordRequest> records,
                                                     Set<Long> eligibleStaff, Set<Long> eligibleMembers) {
        List<BulkCreateResponse.BulkResultEntry> results = new ArrayList<>();
        int created = 0;
        int failed = 0;

        for (int i = 0; i < records.size(); i++) {
            try {
                // 担当者・対象者になれない人の行は FAILED（他の行は作る。CMP-261216-1048）。null 要素は従来どおり作成側で失敗させる
                if (records.get(i) != null) {
                    requireStaffIn(eligibleStaff, records.get(i).getStaffUserId());
                    requireTargetMemberIn(eligibleMembers, records.get(i).getMemberUserId());
                }
                ServiceRecordResponse response = createRecordAuthorized(teamId, records.get(i));
                results.add(BulkCreateResponse.BulkResultEntry.builder()
                        .index(i)
                        .status("SUCCESS")
                        .id(response.getId())
                        .title(response.getTitle())
                        .build());
                created++;
            } catch (Exception e) {
                results.add(BulkCreateResponse.BulkResultEntry.builder()
                        .index(i)
                        .status("FAILED")
                        .error(e.getMessage())
                        .build());
                failed++;
            }
        }

        return BulkCreateResponse.builder()
                .createdCount(created)
                .failedCount(failed)
                .results(results)
                .build();
    }

    /**
     * 施術記録の担当者がチームに MEMBER 種別で在籍する有効な ADMIN / DEPUTY_ADMIN であることを要求する（CMP-261216-1048）。
     * 満たさなければ 422（SERVICE_RECORD_023）。存在しない利用者・他チーム・脱退・SUPPORTER・MEMBER・ACTIVE でない利用者も
     * 同じ 422 にし、利用者の有無や理由を漏らさない。null は「担当者なし」として照会せずに通す。
     *
     * <p>判定はカルテの担当者と同じ {@link ScopeContentAccessGate#isActiveTeamStaff}（マスター裁定 2026-12-16。判定を二重に書かない）。
     * 判定から保存までの間に担当者の在籍・ロールが変わる競合（TOCTOU）は扱わない（設計書 F07.1「担当者（staff_user_id）の条件」）。</p>
     */
    private void requireStaffInTeam(Long staffUserId, Long teamId) {
        if (staffUserId == null) {
            return;
        }
        if (!scopeContentAccessGate.isActiveTeamStaff(staffUserId, teamId)) {
            throw new BusinessException(ServiceRecordErrorCode.STAFF_NOT_IN_TEAM);
        }
    }

    /**
     * 一括判定の結果（{@link ScopeContentAccessGate#filterActiveTeamStaff}）で担当者を検証する（一括作成用。照会しない）。
     */
    private static void requireStaffIn(Set<Long> eligibleStaff, Long staffUserId) {
        if (staffUserId != null && !eligibleStaff.contains(staffUserId)) {
            throw new BusinessException(ServiceRecordErrorCode.STAFF_NOT_IN_TEAM);
        }
    }

    /** 指定された対象者のうち、対象者になれる人（チームに MEMBER 種別で在籍する有効な利用者）を 1 回の照会で求める。 */
    private Set<Long> eligibleTargetMembers(Long teamId, List<CreateServiceRecordRequest> requests) {
        return scopeContentAccessGate.filterActiveMemberKindMembers(teamId, requests.stream()
                .filter(Objects::nonNull).map(CreateServiceRecordRequest::getMemberUserId)
                .filter(Objects::nonNull).distinct().toList());
    }

    /** 対象者になれない人なら 422（SERVICE_RECORD_024）。存在しない・他チーム・脱退・SUPPORTER を区別しない。 */
    private static void requireTargetMemberIn(Set<Long> eligibleMembers, Long memberUserId) {
        if (memberUserId == null || !eligibleMembers.contains(memberUserId)) {
            throw new BusinessException(ServiceRecordErrorCode.TARGET_MEMBER_NOT_ELIGIBLE);
        }
    }

    /**
     * 管理者権限（ロール）の確認に、親チーム上限（F00 §20.5.1）を AND する。
     * 在籍を失ってロールだけ残った人は、非公開チームでは通さない（応答に中身を返す書き込みの漏えい防止）。
     * 拒否は管理者権限なしと同一の 403 COMMON_002。公開側のチーム・TEAM 以外では従来どおり。
     */
    private void requireAdminWithinCap(Long userId, Long scopeId, String scopeType) {
        // 管理者判定は共通の門（既存の認可境界）経由。@Transactional の入口から role の Repository へ直接届かせない（D-3T）。
        // 判定は AccessControlService#checkAdminOrAbove と同一（違反時は 403 COMMON_002）。
        // 非公開チームの上限（在籍の無いロールだけの管理者の拒否）は門の isScopeAdminOrAbove が AND する（CMP-261124-0159 PR-SA）。
        if (!scopeContentAccessGate.isScopeAdminOrAbove(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
