package com.mannschaft.app.onboarding.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.onboarding.OnboardingCompletionType;
import com.mannschaft.app.onboarding.OnboardingErrorCode;
import com.mannschaft.app.onboarding.OnboardingMapper;
import com.mannschaft.app.onboarding.OnboardingProgressStatus;
import com.mannschaft.app.onboarding.OnboardingStepType;
import com.mannschaft.app.onboarding.OnboardingTemplateStatus;
import com.mannschaft.app.onboarding.dto.*;
import com.mannschaft.app.onboarding.entity.OnboardingProgressEntity;
import com.mannschaft.app.onboarding.entity.OnboardingStepCompletionEntity;
import com.mannschaft.app.onboarding.entity.OnboardingTemplateEntity;
import com.mannschaft.app.onboarding.entity.OnboardingTemplateStepEntity;
import com.mannschaft.app.onboarding.event.OnboardingCompletedEvent;
import com.mannschaft.app.onboarding.event.OnboardingReminderNotificationEvent;
import com.mannschaft.app.onboarding.event.OnboardingStartedEvent;
import com.mannschaft.app.onboarding.repository.OnboardingProgressRepository;
import com.mannschaft.app.onboarding.repository.OnboardingStepCompletionRepository;
import com.mannschaft.app.onboarding.repository.OnboardingTemplateRepository;
import com.mannschaft.app.onboarding.repository.OnboardingTemplateStepRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * オンボーディング進捗管理サービス（自ドメインの読み書きだけを担う）。
 *
 * <p>氏名・スコープ名・在籍・プロフィールは他ドメインの値なので、ここでは読まない（本クラスのトランザクションの中で
 * 他ドメインへ越境しないため）。それらを補う入口は {@link OnboardingProgressFacade}。</p>
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class OnboardingProgressService {

    private final OnboardingProgressRepository progressRepository;
    private final OnboardingStepCompletionRepository stepCompletionRepository;
    private final OnboardingTemplateRepository templateRepository;
    private final OnboardingTemplateStepRepository stepRepository;
    private final OnboardingMapper mapper;
    private final DomainEventPublisher domainEventPublisher;
    /**
     * Issue #2834 / CMP-056: 付随通知は業務トランザクションの外（AFTER_COMMIT）で発火させるため、
     * 業務メソッドはイベントを publish するだけに留める（backend/.claudecode.md 原則5）。
     * 既存の {@link DomainEventPublisher} は {@code DomainEvent} 実装のみを扱うため、
     * 通知配送イベントは型確立PR #2910 と同じく Spring の {@link ApplicationEventPublisher} で publish する。
     */
    private final ApplicationEventPublisher eventPublisher;

    /**
     * 有効なテンプレートがあり、本人の進捗がまだ無ければオンボーディングを開始する。
     *
     * <p>テンプレートが無い・進捗が既にある（状態を問わない。再加入を含む）のは想定内なので、例外にせず空を返す。
     * 同時に届いた重複イベントの敗者は UNIQUE 違反（{@code uq_op_template_user}）になる。</p>
     *
     * @return 新しく作った進捗のID。何もしなかったときは空
     */
    @Transactional
    public Optional<Long> startIfAbsent(Long userId, String scopeType, Long scopeId) {
        List<OnboardingTemplateEntity> activeTemplates = templateRepository
                .findByScopeTypeAndScopeIdAndStatus(scopeType, scopeId, OnboardingTemplateStatus.ACTIVE);
        if (activeTemplates.isEmpty() || hasProgressIn(userId, activeTemplates)) {
            return Optional.empty();
        }
        OnboardingTemplateEntity template = activeTemplates.get(0);
        long stepCount = stepRepository.countByTemplateId(template.getId());
        if (stepCount == 0) {
            // 有効化の検査を入れる前に有効になった空のテンプレート。始めても完了できない
            return Optional.empty();
        }

        LocalDateTime startedAt = LocalDateTime.now();
        OnboardingProgressEntity saved = progressRepository.save(OnboardingProgressEntity.builder()
                .userId(userId)
                .templateId(template.getId())
                .scopeType(scopeType)
                .scopeId(scopeId)
                .totalSteps((short) stepCount)
                .startedAt(startedAt)
                .deadlineAt(template.getDeadlineDays() != null ? startedAt.plusDays(template.getDeadlineDays()) : null)
                .build());

        domainEventPublisher.publish(new OnboardingStartedEvent(
                saved.getId(), userId, scopeType, scopeId));

        log.info("オンボーディング開始: progressId={}, userId={}, templateId={}", saved.getId(), userId, template.getId());
        return Optional.of(saved.getId());
    }

    /**
     * スコープの有効なテンプレートについて、本人の進捗が既にあるか。
     */
    public boolean hasStarted(Long userId, String scopeType, Long scopeId) {
        List<OnboardingTemplateEntity> activeTemplates = templateRepository
                .findByScopeTypeAndScopeIdAndStatus(scopeType, scopeId, OnboardingTemplateStatus.ACTIVE);
        return !activeTemplates.isEmpty() && hasProgressIn(userId, activeTemplates);
    }

    /**
     * 進捗詳細を取得する（ステップ完了状況含む）。
     *
     * <p><b>認可は呼び出し元の責務</b>。{@code OnboardingProgressController}（ADMIN用）は
     * 呼び出し前に {@code verifyProgressAccess} でスコープ ADMIN を検証する。
     * メンバー本人向けの入口は {@link #getByIdForMember} を使うこと。</p>
     */
    public OnboardingProgressDetailResponse getById(Long progressId) {
        return toDetails(List.of(findProgressOrThrow(progressId))).get(0);
    }

    /**
     * メンバー本人向けに進捗詳細を取得する（本人所有チェック）。
     *
     * <p>認可根治戦役 Wave7: {@code progressId} から進捗エンティティを取得し、
     * 所有者が操作者本人であることを要求する。本人以外は
     * {@code ONBOARDING_003}（404・存在秘匿）とする。</p>
     */
    public OnboardingProgressDetailResponse getByIdForMember(Long progressId, Long userId) {
        OnboardingProgressEntity progress = findProgressOrThrow(progressId);
        verifyOwner(progress, userId);
        return toDetails(List.of(progress)).get(0);
    }

    /**
     * ADMIN用スコープ別進捗一覧を取得する。氏名・アバターは呼び出し元が補う。
     */
    public Page<OnboardingProgressResponse> listByScope(String scopeType, Long scopeId,
                                                         OnboardingProgressStatus status, Pageable pageable) {
        Page<OnboardingProgressEntity> page;
        if (status != null) {
            page = progressRepository.findByScopeTypeAndScopeIdAndStatus(
                    scopeType, scopeId, status, pageable);
        } else {
            page = progressRepository.findByScopeTypeAndScopeId(
                    scopeType, scopeId, pageable);
        }
        Map<Long, OnboardingTemplateEntity> templates = findTemplates(page.getContent());
        return page.map(progress -> toProgressResponse(progress, templates.get(progress.getTemplateId())));
    }

    /**
     * メンバー用自分の進捗一覧をステップつきで取得する（新しく始まった順）。スコープ名は呼び出し元が補う。
     */
    public List<OnboardingProgressDetailResponse> listByUser(Long userId, OnboardingProgressStatus status) {
        return toDetails(status != null
                ? progressRepository.findByUserIdAndStatusOrderByStartedAtDescIdDesc(userId, status)
                : progressRepository.findByUserIdOrderByStartedAtDescIdDesc(userId));
    }

    /**
     * 本人の進行中の進捗IDを取得する。
     */
    public List<Long> findInProgressIds(Long userId) {
        return progressRepository.findByUserIdAndStatus(userId, OnboardingProgressStatus.IN_PROGRESS).stream()
                .map(OnboardingProgressEntity::getId)
                .toList();
    }

    /**
     * ステップを完了する。順序強制時は前ステップ検証。全完了時はcompleteOnboarding。
     */
    @Transactional
    public StepCompletionResponse completeStep(Long progressId, Long stepId, OnboardingCompletionType completionType) {
        OnboardingProgressEntity progress = lockProgressOrThrow(progressId);
        return completeStep(progress, findStepOrThrow(progress, stepId), completionType);
    }

    /**
     * メンバー自身の手動完了（MANUAL/URL と、参照先の無い FORM/KNOWLEDGE_BASE のみ）。
     *
     * <p>認可根治戦役 Wave7: {@link #getByIdForMember} と同一の本人チェックを先に適用し、
     * 進捗の所有者が操作者本人であることを要求する。他人の進捗は
     * {@code ONBOARDING_003}（404・存在秘匿）とする。</p>
     */
    @Transactional
    public StepCompletionResponse completeStepByMember(Long progressId, Long stepId, Long userId) {
        OnboardingProgressEntity progress = lockProgressOrThrow(progressId);
        verifyOwner(progress, userId);
        OnboardingTemplateStepEntity step = findStepOrThrow(progress, stepId);
        if (!isSelfCompletable(step)) {
            throw new BusinessException(OnboardingErrorCode.ONBOARDING_011);
        }
        return completeStep(progress, step, OnboardingCompletionType.MANUAL);
    }

    /**
     * いま自動完了できる PROFILE_COMPLETION ステップが残っている進行中の進捗なら、その持ち主を返す。
     */
    public Optional<Long> findOwnerAwaitingProfile(Long progressId) {
        OnboardingProgressEntity progress = findProgressOrThrow(progressId);
        if (progress.getStatus() != OnboardingProgressStatus.IN_PROGRESS) {
            return Optional.empty();
        }
        StepBoard board = loadBoard(progress);
        return board.steps().stream().anyMatch(step -> isOpenProfileStep(board, step))
                ? Optional.of(progress.getUserId()) : Optional.empty();
    }

    /**
     * 順序の制約を満たす未完了の PROFILE_COMPLETION ステップをすべて自動完了する。
     *
     * <p>プロフィールが揃っていることの確認は呼び出し元の責務。完了できるステップが無ければ何もしない。</p>
     *
     * @return 処理後の進捗の集計値
     */
    @Transactional
    public OnboardingProgressState completeProfileSteps(Long progressId) {
        OnboardingProgressEntity progress = lockProgressOrThrow(progressId);
        if (progress.getStatus() == OnboardingProgressStatus.IN_PROGRESS) {
            StepBoard board = loadBoard(progress);
            for (OnboardingTemplateStepEntity step : board.steps()) {
                if (isOpenProfileStep(board, step)) {
                    recordCompletion(progress, step.getId(), OnboardingCompletionType.AUTO_PROFILE);
                    board.completedStepIds().add(step.getId());
                }
            }
        }
        return new OnboardingProgressState(progress.getStatus(), (int) progress.getCompletedSteps(),
                (int) progress.getTotalSteps(), calcCompletionRate(progress.getCompletedSteps(), progress.getTotalSteps()));
    }

    /**
     * ADMIN手動完了（ADMIN_OVERRIDE）。
     */
    @Transactional
    public StepCompletionResponse adminCompleteStep(Long progressId, Long stepId) {
        return completeStep(progressId, stepId, OnboardingCompletionType.ADMIN_OVERRIDE);
    }

    /**
     * オンボーディングをスキップする（IN_PROGRESS→SKIPPED）。
     */
    @Transactional
    public SkipProgressResponse skip(Long progressId) {
        OnboardingProgressEntity progress = lockProgressOrThrow(progressId);

        if (progress.getStatus() != OnboardingProgressStatus.IN_PROGRESS) {
            throw new BusinessException(OnboardingErrorCode.ONBOARDING_008);
        }

        progress.markSkipped();
        progressRepository.save(progress);

        log.info("オンボーディングスキップ: progressId={}", progressId);
        return new SkipProgressResponse(progress.getId(), progress.getStatus(), progress.getCompletedAt());
    }

    /**
     * オンボーディングをリセットする（ステップ完了記録全削除、IN_PROGRESSに戻す）。
     */
    @Transactional
    public ResetProgressResponse reset(Long progressId) {
        OnboardingProgressEntity progress = lockProgressOrThrow(progressId);
        if (!templateRepository.existsById(progress.getTemplateId())) {
            // ステップの定義が残っていないので、やり直しても完了できない
            throw new BusinessException(OnboardingErrorCode.ONBOARDING_001);
        }

        // ステップ完了記録を削除
        stepCompletionRepository.deleteByProgressId(progressId);

        // 進捗リセット
        progress.reset();
        progressRepository.save(progress);

        log.info("オンボーディングリセット: progressId={}", progressId);
        return new ResetProgressResponse(progress.getId(), progress.getStatus(), 0,
                (int) progress.getTotalSteps(), BigDecimal.ZERO);
    }

    /**
     * 手動一括リマインダーを送信する（Issue #2834 / CMP-056 第1群ロットA）。
     *
     * <p>{@code notificationHelper.notify} を直接呼ばず、{@link OnboardingReminderNotificationEvent}
     * を publish するだけに留める。実際の通知生成・配信は
     * {@code OnboardingReminderNotificationListener} が {@code AFTER_COMMIT} で受け取ってから、
     * 受信者ごとに独立トランザクション（{@code REQUIRES_NEW}）で行う。</p>
     *
     * <p><b>戻り値の意味の変化</b>: 是正前の {@code remindedCount} は「同一トランザクション内で
     * {@code notify} 呼び出しが例外を投げなかった件数」だったが、通知はもともと best-effort であり、
     * かつ是正前は1件の DB 例外で rollback-only が残り<b>数えた通知ごと全て消えていた</b>ため、
     * この数値は実際の到達件数を意味していなかった。是正後は<b>配送要求を発行した対象者数</b>を返す
     * （{@code ShiftPreferenceReminderBatchService} / {@code SurveyRemindService} の既存の
     * {@code remindedCount} と同じ意味）。実際の配送成否は配送リスナーの構造化ログで観測する。</p>
     */
    @Transactional
    public RemindResponse sendReminders(String scopeType, Long scopeId) {
        List<OnboardingProgressEntity> inProgress = progressRepository
                .findByScopeTypeAndScopeIdAndStatus(scopeType, scopeId, OnboardingProgressStatus.IN_PROGRESS);

        if (!inProgress.isEmpty()) {
            eventPublisher.publishEvent(new OnboardingReminderNotificationEvent(
                    scopeType, scopeId,
                    inProgress.stream()
                            .map(p -> new OnboardingReminderNotificationEvent.Recipient(
                                    p.getUserId(), p.getId()))
                            .toList()));
        }

        log.info("オンボーディングリマインダー送信要求: scope={}/{}, targets={}",
                scopeType, scopeId, inProgress.size());
        return new RemindResponse(inProgress.size(), inProgress.size());
    }

    // ========================================
    // 内部メソッド
    // ========================================

    private void completeOnboarding(OnboardingProgressEntity progress) {
        progress.markCompleted();
        progressRepository.save(progress);

        domainEventPublisher.publish(new OnboardingCompletedEvent(
                progress.getId(), progress.getUserId(), progress.getScopeType(), progress.getScopeId()));

        log.info("オンボーディング完了: progressId={}, userId={}", progress.getId(), progress.getUserId());
    }

    /**
     * ロック済みの進捗でステップを完了する。
     *
     * <p>完了済みの判定を進捗の状態より先に行う。最後のステップを二度押しすると、2 回目が届いたときには進捗が
     * COMPLETED になっているが、利用者に返すべきなのは「このステップは完了済み」（009）だから。</p>
     */
    private StepCompletionResponse completeStep(OnboardingProgressEntity progress, OnboardingTemplateStepEntity step,
                                                OnboardingCompletionType completionType) {
        StepBoard board = loadBoard(progress);
        if (board.completedStepIds().contains(step.getId())) {
            throw new BusinessException(OnboardingErrorCode.ONBOARDING_009);
        }
        if (progress.getStatus() != OnboardingProgressStatus.IN_PROGRESS) {
            throw new BusinessException(OnboardingErrorCode.ONBOARDING_008);
        }
        if (board.isLocked(step)) {
            throw new BusinessException(OnboardingErrorCode.ONBOARDING_010);
        }

        OnboardingStepCompletionEntity completion = recordCompletion(progress, step.getId(), completionType);
        int completedSteps = progress.getCompletedSteps();
        return new StepCompletionResponse(
                step.getId(), true, completion.getCompletedAt(), completionType,
                progress.getStatus(), completedSteps, (int) progress.getTotalSteps(),
                calcCompletionRate(completedSteps, progress.getTotalSteps()));
    }

    private OnboardingStepCompletionEntity recordCompletion(OnboardingProgressEntity progress, Long stepId,
                                                            OnboardingCompletionType completionType) {
        OnboardingStepCompletionEntity completion = stepCompletionRepository.save(OnboardingStepCompletionEntity.builder()
                .progressId(progress.getId())
                .stepId(stepId)
                .completionType(completionType)
                .build());

        progress.incrementCompletedSteps();
        progressRepository.save(progress);
        log.info("オンボーディングステップ完了: progressId={}, stepId={}, type={}, completed={}/{}",
                progress.getId(), stepId, completionType, progress.getCompletedSteps(), progress.getTotalSteps());

        if (progress.getCompletedSteps() >= progress.getTotalSteps()) {
            completeOnboarding(progress);
        }
        return completion;
    }

    /** 1 件の進捗についての、並び順のステップと完了済みステップ。順序の判定をここに集める。 */
    private record StepBoard(boolean orderEnforced, List<OnboardingTemplateStepEntity> steps, Set<Long> completedStepIds) {

        /** 順序強制で、前のステップが未完了のため進められないか。 */
        boolean isLocked(OnboardingTemplateStepEntity target) {
            return orderEnforced && steps.stream().anyMatch(step ->
                    step.getSortOrder() < target.getSortOrder() && !completedStepIds.contains(step.getId()));
        }
    }

    private StepBoard loadBoard(OnboardingProgressEntity progress) {
        OnboardingTemplateEntity template = templateRepository.findById(progress.getTemplateId())
                .orElseThrow(() -> new BusinessException(OnboardingErrorCode.ONBOARDING_001));
        return new StepBoard(Boolean.TRUE.equals(template.getIsOrderEnforced()),
                stepRepository.findByTemplateIdOrderBySortOrder(template.getId()),
                stepCompletionRepository.findByProgressId(progress.getId()).stream()
                        .map(OnboardingStepCompletionEntity::getStepId)
                        .collect(Collectors.toCollection(HashSet::new)));
    }

    private static boolean isOpenProfileStep(StepBoard board, OnboardingTemplateStepEntity step) {
        return step.getStepType() == OnboardingStepType.PROFILE_COMPLETION
                && !board.completedStepIds().contains(step.getId())
                && !board.isLocked(step);
    }

    /**
     * 本人が自分で完了できる種別か。参照先を持つ FORM/KNOWLEDGE_BASE は提出・閲覧で、PROFILE_COMPLETION は
     * プロフィールの登録で自動完了する。参照先の無い FORM/KNOWLEDGE_BASE は自動完了の機会が無いため本人に任せる。
     */
    private static boolean isSelfCompletable(OnboardingTemplateStepEntity step) {
        return switch (step.getStepType()) {
            case MANUAL, URL -> true;
            case FORM, KNOWLEDGE_BASE -> step.getReferenceId() == null;
            case PROFILE_COMPLETION -> false;
        };
    }

    private boolean hasProgressIn(Long userId, List<OnboardingTemplateEntity> templates) {
        return progressRepository.existsByUserIdAndTemplateIdIn(
                userId, templates.stream().map(OnboardingTemplateEntity::getId).toList());
    }

    private static void verifyOwner(OnboardingProgressEntity progress, Long userId) {
        if (!progress.getUserId().equals(userId)) {
            throw new BusinessException(OnboardingErrorCode.ONBOARDING_003);
        }
    }

    private OnboardingProgressEntity findProgressOrThrow(Long progressId) {
        return progressRepository.findById(progressId)
                .orElseThrow(() -> new BusinessException(OnboardingErrorCode.ONBOARDING_003));
    }

    private OnboardingProgressEntity lockProgressOrThrow(Long progressId) {
        return progressRepository.findByIdForUpdate(progressId)
                .orElseThrow(() -> new BusinessException(OnboardingErrorCode.ONBOARDING_003));
    }

    /** この進捗のテンプレートに属するステップだけを返す（別テンプレートのステップは存在しない扱い）。 */
    private OnboardingTemplateStepEntity findStepOrThrow(OnboardingProgressEntity progress, Long stepId) {
        return stepRepository.findById(stepId)
                .filter(step -> step.getTemplateId().equals(progress.getTemplateId()))
                .orElseThrow(() -> new BusinessException(OnboardingErrorCode.ONBOARDING_002));
    }

    private Map<Long, OnboardingTemplateEntity> findTemplates(Collection<OnboardingProgressEntity> progresses) {
        if (progresses.isEmpty()) {
            return Map.of();
        }
        return templateRepository.findAllById(
                        progresses.stream().map(OnboardingProgressEntity::getTemplateId).distinct().toList()).stream()
                .collect(Collectors.toMap(OnboardingTemplateEntity::getId, Function.identity()));
    }

    private OnboardingProgressResponse toProgressResponse(OnboardingProgressEntity progress, OnboardingTemplateEntity template) {
        return new OnboardingProgressResponse(
                progress.getId(), new UserSummary(progress.getUserId(), null, null),
                template != null ? template.getName() : null, progress.getStatus(),
                (int) progress.getTotalSteps(), (int) progress.getCompletedSteps(),
                calcCompletionRate(progress.getCompletedSteps(), progress.getTotalSteps()),
                progress.getDeadlineAt(), progress.getStartedAt(), progress.getCompletedAt());
    }

    /** 進捗をステップつきの応答へ変換する。テンプレート・ステップ・完了記録は件数によらずまとめて引く。 */
    private List<OnboardingProgressDetailResponse> toDetails(List<OnboardingProgressEntity> progresses) {
        if (progresses.isEmpty()) {
            return List.of();
        }
        Map<Long, OnboardingTemplateEntity> templates = findTemplates(progresses);
        // 論理削除済みのテンプレートは templates に入らない。ステップも出さない
        Map<Long, List<OnboardingTemplateStepEntity>> steps = templates.isEmpty() ? Map.of() : stepRepository
                .findByTemplateIdInOrderByTemplateIdAscSortOrderAscIdAsc(templates.keySet()).stream()
                .collect(Collectors.groupingBy(OnboardingTemplateStepEntity::getTemplateId));
        Map<Long, List<OnboardingStepCompletionEntity>> completions = stepCompletionRepository
                .findByProgressIdIn(progresses.stream().map(OnboardingProgressEntity::getId).toList()).stream()
                .collect(Collectors.groupingBy(OnboardingStepCompletionEntity::getProgressId));
        return progresses.stream()
                .map(progress -> toDetail(progress, templates.get(progress.getTemplateId()),
                        steps.getOrDefault(progress.getTemplateId(), List.of()),
                        completions.getOrDefault(progress.getId(), List.of())))
                .toList();
    }

    private OnboardingProgressDetailResponse toDetail(
            OnboardingProgressEntity progress, OnboardingTemplateEntity template,
            List<OnboardingTemplateStepEntity> steps, List<OnboardingStepCompletionEntity> completions) {
        Map<Long, OnboardingStepCompletionEntity> completionByStep = completions.stream()
                .collect(Collectors.toMap(OnboardingStepCompletionEntity::getStepId, Function.identity(), (a, b) -> a));
        StepBoard board = new StepBoard(template != null && Boolean.TRUE.equals(template.getIsOrderEnforced()),
                steps, completionByStep.keySet());

        return new OnboardingProgressDetailResponse(
                progress.getId(), progress.getScopeType(), progress.getScopeId(), null,
                template != null ? template.getName() : null,
                template != null ? template.getWelcomeMessage() : null,
                progress.getStatus(), (int) progress.getTotalSteps(), (int) progress.getCompletedSteps(),
                calcCompletionRate(progress.getCompletedSteps(), progress.getTotalSteps()),
                progress.getDeadlineAt(), progress.getStartedAt(), toUserOffset(progress.getCompletedAt()),
                steps.stream().map(step -> toStepProgress(progress, board, step, completionByStep.get(step.getId()))).toList());
    }

    private StepProgressResponse toStepProgress(OnboardingProgressEntity progress, StepBoard board,
                                                OnboardingTemplateStepEntity step, OnboardingStepCompletionEntity completion) {
        boolean open = progress.getStatus() == OnboardingProgressStatus.IN_PROGRESS && completion == null;
        boolean locked = open && board.isLocked(step);
        return new StepProgressResponse(
                step.getId(), step.getTitle(), step.getDescription(),
                step.getStepType(), step.getReferenceId(), step.getReferenceUrl(),
                completion != null,
                completion != null ? completion.getCompletedAt() : null,
                completion != null ? completion.getCompletionType() : null,
                step.getDeadlineOffsetDays() != null ? progress.getStartedAt().plusDays(step.getDeadlineOffsetDays()) : null,
                open && !locked && isSelfCompletable(step),
                locked);
    }

    /** ほかの日時項目（LocalDateTime は直列化時に変換される）と同じ、利用者のタイムゾーンの日時にする。 */
    private static OffsetDateTime toUserOffset(LocalDateTime value) {
        return value == null ? null : value.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE)
                .withZoneSameInstant(TimezoneContextHolder.get()).toOffsetDateTime();
    }

    private BigDecimal calcCompletionRate(int completed, int total) {
        if (total == 0) {
            return BigDecimal.ZERO;
        }
        return BigDecimal.valueOf(completed)
                .divide(BigDecimal.valueOf(total), 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100))
                .setScale(1, RoundingMode.HALF_UP);
    }
}
