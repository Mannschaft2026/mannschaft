package com.mannschaft.app.safetycheck.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.safetycheck.SafetyCheckErrorCode;
import com.mannschaft.app.safetycheck.SafetyCheckMapper;
import com.mannschaft.app.safetycheck.SafetyCheckScopeType;
import com.mannschaft.app.safetycheck.SafetyCheckStatus;
import com.mannschaft.app.safetycheck.dto.CreateSafetyCheckRequest;
import com.mannschaft.app.safetycheck.dto.MySafetyResponse;
import com.mannschaft.app.safetycheck.dto.SafetyCheckResponse;
import com.mannschaft.app.safetycheck.dto.SafetyCheckResultItemResponse;
import com.mannschaft.app.safetycheck.dto.SafetyCheckResultsResponse;
import com.mannschaft.app.safetycheck.dto.UnrespondedUserResponse;
import com.mannschaft.app.safetycheck.entity.SafetyCheckEntity;
import com.mannschaft.app.safetycheck.entity.SafetyCheckTemplateEntity;
import com.mannschaft.app.safetycheck.entity.SafetyResponseEntity;
import com.mannschaft.app.safetycheck.repository.SafetyCheckRepository;
import com.mannschaft.app.safetycheck.repository.SafetyCheckTemplateRepository;
import com.mannschaft.app.safetycheck.repository.SafetyResponseRepository;
import com.mannschaft.app.safetycheck.SafetyResponseStatus;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationEvent;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationKind;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 安否確認サービス。安否確認の発信・クローズ・結果集計・リマインドを担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SafetyCheckService {

    private final SafetyCheckRepository safetyCheckRepository;
    private final SafetyResponseRepository safetyResponseRepository;
    private final SafetyCheckTemplateRepository templateRepository;
    private final SafetyCheckMapper mapper;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final SafetyCheckAudienceResolver audienceResolver;
    private final SafetyCheckProfileAssembler profileAssembler;
    /**
     * Issue #2834 / CMP-056: 付随通知は業務トランザクションの外（AFTER_COMMIT）で発火させるため、
     * 業務メソッドはイベントを publish するだけに留める（backend/.claudecode.md 原則5）。
     */
    private final ApplicationEventPublisher eventPublisher;

    /**
     * 安否確認を発信する。
     *
     * @param req    作成リクエスト
     * @param userId 発信者ID
     * @return 作成された安否確認
     */
    @Transactional
    // Roleドメイン（権限・対象者の解決）を読み取りだけまたぐ。対象者数は発動時点のスナップショットとして同じTXで確定させる。
    // 通知は AFTER_COMMIT のイベントで分離している。
    public SafetyCheckResponse createSafetyCheck(CreateSafetyCheckRequest req, Long userId) {
        SafetyCheckScopeType scopeType = parseScopeType(req.getScopeType());

        // GROUP は所属も管理者も解決できない。通すと同じ番号の組織の ADMIN が発信できてしまう
        if (scopeType == SafetyCheckScopeType.GROUP) {
            throw new BusinessException(SafetyCheckErrorCode.ACCESS_DENIED);
        }

        // 束3 AC-1-4: 安否確認の発信はスコープの ADMIN/DEPUTY_ADMIN のみ許可（生命安全の偽発信防止）
        accessControlService.checkAdminOrAbove(userId, req.getScopeId(), scopeType.name());

        SafetyCheckEntity.SafetyCheckEntityBuilder builder = SafetyCheckEntity.builder()
                .scopeType(scopeType)
                .scopeId(req.getScopeId())
                .title(req.getTitle())
                .message(req.getMessage())
                .isDrill(req.getIsDrill() != null ? req.getIsDrill() : false)
                .reminderIntervalMinutes(req.getReminderIntervalMinutes())
                .sourceType(req.getSourceType())
                .createdBy(userId);

        // テンプレートからデフォルト値を適用
        if (req.getTemplateId() != null) {
            SafetyCheckTemplateEntity template = templateRepository.findById(req.getTemplateId())
                    // 他スコープのテンプレートは、不在と同じ 404 にして存在を秘匿する
                    .filter(found -> found.isUsableIn(scopeType, req.getScopeId()))
                    .orElseThrow(() -> new BusinessException(SafetyCheckErrorCode.TEMPLATE_NOT_FOUND));
            if (req.getTitle() == null || req.getTitle().isBlank()) {
                builder.title(template.getTitle());
            }
            if (req.getMessage() == null || req.getMessage().isBlank()) {
                builder.message(template.getMessage());
            }
            if (req.getReminderIntervalMinutes() == null) {
                builder.reminderIntervalMinutes(template.getReminderIntervalMinutes());
            }
        }

        SafetyCheckEntity entity = safetyCheckRepository.save(builder.build());

        // 対象者数（回答率の分母）を発動時点で確定する
        List<Long> targetUserIds = audienceResolver.resolveTargetUserIds(scopeType, req.getScopeId());
        entity.updateTotalTargetCount(targetUserIds.size());
        safetyCheckRepository.save(entity);

        publishNotification(SafetyCheckNotificationKind.ACTIVATED, entity, userId, targetUserIds);

        log.info("安否確認発信: id={}, scope={}:{}, createdBy={}", entity.getId(), scopeType, req.getScopeId(), userId);
        return mapper.toSafetyCheckResponse(entity).withViewerState(0L, null);
    }

    /**
     * 安否確認一覧を取得する。
     *
     * <p><b>認可</b>: 安否確認の本文は災害時の機微情報を含むため、宣言スコープのメンバーのみ閲覧可
     * （回答は非 ADMIN メンバーも行うため {@code checkMembership}。回答状況・未回答者一覧といった
     * 個人の安否そのものは従来どおり {@link #getResults} / {@link #getUnrespondedUsers} 側で
     * {@code checkAdminOrAbove} に限定される）。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param status    ステータス（null の場合は全件）
     * @param page      ページ番号
     * @param size      ページサイズ
     * @param userId    操作者ID
     * @return 安否確認一覧
     */
    public Page<SafetyCheckResponse> listSafetyChecks(String scopeType, Long scopeId,
                                                       String status, int page, int size, Long userId) {
        SafetyCheckScopeType scope = parseScopeType(scopeType);
        requireScopeMember(userId, scope, scopeId);
        PageRequest pageRequest = PageRequest.of(page, size);

        Page<SafetyCheckEntity> entities;
        if (status != null && !status.isBlank()) {
            SafetyCheckStatus checkStatus = SafetyCheckStatus.valueOf(status);
            entities = safetyCheckRepository.findByScopeTypeAndScopeIdAndStatusOrderByCreatedAtDesc(
                    scope, scopeId, checkStatus, pageRequest);
        } else {
            entities = safetyCheckRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                    scope, scopeId, pageRequest);
        }

        return withViewerState(entities, scope, scopeId, userId);
    }

    /**
     * 安否確認詳細を取得する。
     *
     * <p><b>認可（BOLA 封鎖）</b>: URL にスコープを持たない bare id EP のため、
     * まず entity を fetch し <b>entity 由来のスコープ</b>（{@code scopeType}/{@code scopeId}）で
     * メンバーシップを判定する。権限が無い場合は 403 ではなく
     * {@code SAFETY_CHECK_NOT_FOUND}（404）で存在を秘匿する。</p>
     *
     * @param safetyCheckId 安否確認ID
     * @param userId        操作者ID
     * @return 安否確認詳細
     */
    public SafetyCheckResponse getSafetyCheck(Long safetyCheckId, Long userId) {
        SafetyCheckEntity entity = findSafetyCheckOrThrow(safetyCheckId);
        // entity 由来スコープのメンバーでなければ存在秘匿（404）。番人テストの 2 ホップ制約のため
        // accessControlService は本メソッドから直接呼ぶこと。
        if (entity.getScopeType() == SafetyCheckScopeType.GROUP
                || userId == null
                || !accessControlService.isMember(userId, entity.getScopeId(), entity.getScopeType().name())) {
            throw new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND);
        }
        return withViewerState(List.of(entity), entity.getScopeType(), entity.getScopeId(), userId).get(0);
    }

    /**
     * 安否確認をクローズする。
     *
     * @param safetyCheckId 安否確認ID
     * @param userId        操作者ID
     * @return クローズ後の安否確認
     */
    @Transactional
    public SafetyCheckResponse closeSafetyCheck(Long safetyCheckId, Long userId) {
        SafetyCheckEntity entity = findSafetyCheckForUpdateOrThrow(safetyCheckId);
        // 束3 AC-1-4: クローズはスコープの ADMIN/DEPUTY_ADMIN のみ許可
        accessControlService.checkAdminOrAbove(userId, entity.getScopeId(), entity.getScopeType().name());
        validateActive(entity);

        entity.close(userId);
        entity = safetyCheckRepository.save(entity);

        log.info("安否確認クローズ: id={}, closedBy={}", safetyCheckId, userId);
        return withViewerState(List.of(entity), entity.getScopeType(), entity.getScopeId(), userId).get(0);
    }

    /**
     * 安否確認の結果集計を取得する。
     *
     * @param safetyCheckId 安否確認ID
     * @param userId        操作者ID（スコープ ADMIN/DEPUTY_ADMIN のみ閲覧可）
     * @return 結果集計。回答者の表示名・アバターは空のまま返し、
     *         Controller が {@link SafetyCheckProfileAssembler} で付ける
     */
    public SafetyCheckResultsResponse getResults(Long safetyCheckId, Long userId) {
        SafetyCheckEntity check = findSafetyCheckOrThrow(safetyCheckId);
        // 束3 AC-1-4: 回答状況（誰が安全/要支援か）はスコープ管理者のみ閲覧可
        accessControlService.checkAdminOrAbove(userId, check.getScopeId(), check.getScopeType().name());

        List<SafetyResponseEntity> responses = safetyResponseRepository
                .findBySafetyCheckIdOrderByRespondedAtAsc(safetyCheckId);
        List<Long> respondedUserIds = responses.stream().map(SafetyResponseEntity::getUserId).toList();
        // 総数（発動時点）からの引き算ではなく、未回答者一覧・リマインドの宛先と同じ集合を数える
        long unrespondedCount = audienceResolver.resolveUnrespondedUserIds(
                check.getScopeType(), check.getScopeId(), check.getCreatedAt(), respondedUserIds).size();

        return new SafetyCheckResultsResponse(
                safetyCheckId, check.getTotalTargetCount(), (long) responses.size(),
                countByStatus(responses, SafetyResponseStatus.SAFE),
                countByStatus(responses, SafetyResponseStatus.NEED_SUPPORT),
                countByStatus(responses, SafetyResponseStatus.OTHER),
                unrespondedCount,
                mapper.toSafetyResponseResponseList(responses).stream()
                        .map(response -> new SafetyCheckResultItemResponse(response, "", null))
                        .toList());
    }

    /**
     * 未回答の対象者の一覧を取得する。
     *
     * @param safetyCheckId 安否確認ID
     * @param actorUserId   操作者ID（スコープ ADMIN/DEPUTY_ADMIN のみ閲覧可）
     * @return 未回答の対象者（ユーザーIDの昇順）
     */
    public List<UnrespondedUserResponse> getUnrespondedUsers(Long safetyCheckId, Long actorUserId) {
        SafetyCheckEntity safetyCheck = findSafetyCheckOrThrow(safetyCheckId);
        // 束3 AC-1-4: 未回答者（安否不明者）の氏名一覧はスコープ管理者のみ閲覧可
        accessControlService.checkAdminOrAbove(actorUserId, safetyCheck.getScopeId(), safetyCheck.getScopeType().name());
        return profileAssembler.toUnrespondedUsers(audienceResolver.resolveUnrespondedUserIds(
                safetyCheck.getScopeType(), safetyCheck.getScopeId(), safetyCheck.getCreatedAt(),
                safetyResponseRepository.findRespondedUserIdsBySafetyCheckId(safetyCheckId)));
    }

    /**
     * 安否確認履歴を取得する（クローズ済み）。
     *
     * <p><b>認可</b>: {@link #listSafetyChecks} と同一（宣言スコープのメンバーのみ）。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param page      ページ番号
     * @param size      ページサイズ
     * @param userId    操作者ID
     * @return 履歴一覧
     */
    public Page<SafetyCheckResponse> getHistory(String scopeType, Long scopeId, int page, int size, Long userId) {
        SafetyCheckScopeType scope = parseScopeType(scopeType);
        requireScopeMember(userId, scope, scopeId);
        PageRequest pageRequest = PageRequest.of(page, size);

        return withViewerState(safetyCheckRepository.findClosedByScopeOrderByClosedAtDesc(scope, scopeId, pageRequest),
                scope, scopeId, userId);
    }

    /**
     * 未回答の対象者だけにリマインドを送信する。未回答者がいなければ通知は送らず成功とする。
     * 直前のリマインドから {@link SafetyCheckEntity#isReminderTooSoon 最短間隔} が過ぎるまでは送れない。
     *
     * @param safetyCheckId 安否確認ID
     * @param userId        操作者ID
     */
    @Transactional
    public void sendReminder(Long safetyCheckId, Long userId) {
        SafetyCheckEntity entity = findSafetyCheckForUpdateOrThrow(safetyCheckId);
        // 束3 AC-1-4: リマインド送信はスコープの ADMIN/DEPUTY_ADMIN のみ許可
        accessControlService.checkAdminOrAbove(userId, entity.getScopeId(), entity.getScopeType().name());
        validateActive(entity);

        if (entity.isReminderTooSoon(LocalDateTime.now())) {
            throw new BusinessException(SafetyCheckErrorCode.REMIND_TOO_FREQUENT);
        }

        entity.updateLastReminderAt();
        safetyCheckRepository.save(entity);

        List<Long> unrespondedUserIds = audienceResolver.resolveUnrespondedUserIds(
                entity.getScopeType(), entity.getScopeId(), entity.getCreatedAt(),
                safetyResponseRepository.findRespondedUserIdsBySafetyCheckId(safetyCheckId));
        publishNotification(SafetyCheckNotificationKind.REMINDER, entity, userId, unrespondedUserIds);

        log.info("リマインド送信: safetyCheckId={}, sentBy={}, recipients={}",
                safetyCheckId, userId, unrespondedUserIds.size());
    }

    // --- プライベートメソッド ---

    /** 通知は業務TXの外（AFTER_COMMIT）で作るため、ここでは宛先と事実だけを publish する。 */
    private void publishNotification(SafetyCheckNotificationKind kind, SafetyCheckEntity check, Long actorUserId,
                                     List<Long> recipientUserIds) {
        if (recipientUserIds.isEmpty()) {
            return;
        }
        eventPublisher.publishEvent(new SafetyCheckNotificationEvent(
                kind, check.getId(), check.getTitle(), Boolean.TRUE.equals(check.getIsDrill()),
                check.getScopeType().name(), check.getScopeId(), actorUserId, recipientUserIds));
    }

    private static long countByStatus(List<SafetyResponseEntity> responses, SafetyResponseStatus status) {
        return responses.stream().filter(response -> response.getStatus() == status).count();
    }

    private Page<SafetyCheckResponse> withViewerState(Page<SafetyCheckEntity> page, SafetyCheckScopeType scopeType,
                                                      Long scopeId, Long viewerId) {
        return new PageImpl<>(withViewerState(page.getContent(), scopeType, scopeId, viewerId),
                page.getPageable(), page.getTotalElements());
    }

    /**
     * 1スコープの安否確認を、閲覧者に見せてよい集計（管理者だけ）と閲覧者本人の回答を付けた応答にする。
     * 回答数・本人の回答はそれぞれ1回の照会でまとめて取る（件数に比例させない）。
     */
    private List<SafetyCheckResponse> withViewerState(List<SafetyCheckEntity> checks, SafetyCheckScopeType scopeType,
                                                      Long scopeId, Long viewerId) {
        if (checks.isEmpty()) {
            return List.of();
        }
        List<Long> ids = checks.stream().map(SafetyCheckEntity::getId).toList();
        boolean showsSummary = scopeContentAccessGate.isScopeAdminOrAbove(viewerId, scopeId, scopeType.name());
        Map<Long, Long> respondedCounts = new HashMap<>();
        if (showsSummary) {
            safetyResponseRepository.countBySafetyCheckIds(ids)
                    .forEach(row -> respondedCounts.put(row.getSafetyCheckId(), row.getRespondedCount()));
        }
        Map<Long, MySafetyResponse> myResponses = new HashMap<>();
        safetyResponseRepository.findBySafetyCheckIdInAndUserId(ids, viewerId)
                .forEach(response -> myResponses.put(response.getSafetyCheckId(), toMyResponse(response)));
        return checks.stream()
                .map(check -> mapper.toSafetyCheckResponse(check).withViewerState(
                        showsSummary ? respondedCounts.getOrDefault(check.getId(), 0L) : null,
                        myResponses.get(check.getId())))
                .toList();
    }

    private static MySafetyResponse toMyResponse(SafetyResponseEntity response) {
        return new MySafetyResponse(response.getStatus().name(), response.getMessage(),
                response.getRespondedAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toOffsetDateTime());
    }

    /**
     * 安否確認を取得する。存在しない場合は例外をスローする。
     */
    SafetyCheckEntity findSafetyCheckOrThrow(Long id) {
        return safetyCheckRepository.findById(id)
                .orElseThrow(() -> new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND));
    }

    /** 状態を変える操作のために、安否確認を排他ロックで取得する。存在しない場合は例外をスローする。 */
    private SafetyCheckEntity findSafetyCheckForUpdateOrThrow(Long id) {
        return safetyCheckRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND));
    }

    /**
     * 宣言スコープのメンバーであることを要求する（参照系の入口ガード）。
     *
     * <p>{@code GROUP} スコープは {@code scopeId} がチーム／組織 ID ではなくグループ ID を指し、
     * {@code memberships} で所属解決ができない（{@code ScopeType.valueOf("GROUP")} は例外）。
     * {@code SafetyCheckRepository#searchByKeyword} の既存方針と揃え <b>fail-closed</b> で拒否する。</p>
     *
     * <p>番人テスト {@code AuthzControllerGuardArchTest} は Controller 起点で 2 ホップまでしか
     * 委譲を辿らないため、{@code accessControlService} は本メソッドから<b>直接</b>呼ぶこと。</p>
     */
    private void requireScopeMember(Long userId, SafetyCheckScopeType scope, Long scopeId) {
        if (scope == SafetyCheckScopeType.GROUP || userId == null
                || !accessControlService.isMember(userId, scopeId, scope.name())) {
            throw new BusinessException(SafetyCheckErrorCode.ACCESS_DENIED);
        }
    }

    /**
     * アクティブ状態を検証する。
     */
    private void validateActive(SafetyCheckEntity entity) {
        if (entity.getStatus() == SafetyCheckStatus.CLOSED) {
            throw new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_ALREADY_CLOSED);
        }
    }

    /**
     * スコープ種別文字列をEnumに変換する。
     */
    private SafetyCheckScopeType parseScopeType(String scopeType) {
        try {
            return SafetyCheckScopeType.valueOf(scopeType);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(SafetyCheckErrorCode.INVALID_SCOPE_TYPE);
        }
    }
}
