package com.mannschaft.app.onboarding.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.onboarding.OnboardingProgressStatus;
import com.mannschaft.app.onboarding.dto.OnboardingProgressDetailResponse;
import com.mannschaft.app.onboarding.dto.OnboardingProgressResponse;
import com.mannschaft.app.onboarding.dto.OnboardingProgressState;
import com.mannschaft.app.onboarding.dto.ResetProgressResponse;
import com.mannschaft.app.onboarding.dto.StepCompletionResponse;
import com.mannschaft.app.onboarding.dto.UserSummary;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * オンボーディング進捗の段取り役。
 *
 * <p>自ドメインの読み書き（{@link OnboardingProgressService}）に、他ドメインの値（氏名・アバター・スコープ名・在籍・
 * プロフィール）を組み合わせる。自ドメインのトランザクションの中で他ドメインを読まないよう、
 * <b>本クラスには {@code @Transactional} を付けない</b>（backend/BACKEND_CODING_CONVENTION.md「トランザクション管理」の例外）。</p>
 *
 * <p>PROFILE_COMPLETION の自動完了は「進捗を変える処理をコミットした後に評価する」形に揃えてある。機会は
 * 開始直後・ステップ完了直後（順序の解放）・リセット直後・プロフィール更新後の 4 つ。</p>
 */
@Service
@RequiredArgsConstructor
public class OnboardingProgressFacade {

    private static final String SCOPE_TEAM = "TEAM";
    private static final String SCOPE_ORGANIZATION = "ORGANIZATION";
    /** 管理者一覧の既定の並び（新しく始まった順）。 */
    private static final Sort DEFAULT_SORT = Sort.by(Sort.Direction.DESC, "startedAt");
    /** 同値のときにページをまたいで重複・欠落しないための最終キー。 */
    private static final Sort TIE_BREAKER = Sort.by(Sort.Direction.DESC, "id");

    private final OnboardingProgressService progressService;
    private final NameResolverService nameResolverService;
    private final AccessControlService accessControlService;
    private final UserStatusLookupService userStatusLookupService;

    // ── 読み取り ────────────────────────────────────────────────

    /** 進捗詳細（ADMIN用）。認可は呼び出し元の責務。 */
    public OnboardingProgressDetailResponse getById(Long progressId) {
        return withScopeNames(List.of(progressService.getById(progressId))).get(0);
    }

    /** 進捗詳細（本人用）。他人の進捗は 404。 */
    public OnboardingProgressDetailResponse getByIdForMember(Long progressId, Long userId) {
        return withScopeNames(List.of(progressService.getByIdForMember(progressId, userId))).get(0);
    }

    /** 自分の進捗一覧（スコープ名・ステップつき）。 */
    public List<OnboardingProgressDetailResponse> listByUser(Long userId, OnboardingProgressStatus status) {
        return withScopeNames(progressService.listByUser(userId, status));
    }

    /** ADMIN用スコープ別進捗一覧（氏名・アバターつき）。退会などで解決できない氏名・画像は null。 */
    public Page<OnboardingProgressResponse> listByScope(String scopeType, Long scopeId,
                                                        OnboardingProgressStatus status, Pageable pageable) {
        Page<OnboardingProgressResponse> page =
                progressService.listByScope(scopeType, scopeId, status, stableOrder(pageable));
        if (page.isEmpty()) {
            return page;
        }
        Set<Long> userIds = page.stream().map(p -> p.user().id()).collect(Collectors.toSet());
        Map<Long, String> names = nameResolverService.resolveUserFullNames(userIds);
        Map<Long, String> avatars = nameResolverService.resolveUserAvatarUrls(userIds);
        return page.map(p -> {
            Long userId = p.user().id();
            return p.withUser(new UserSummary(userId, names.get(userId), avatars.get(userId)));
        });
    }

    // ── 進捗を変える処理 ─────────────────────────────────────────

    /** 本人によるステップ完了。これで解放されたプロフィールのステップも続けて評価する。 */
    public StepCompletionResponse completeStepByMember(Long progressId, Long stepId, Long userId) {
        return withProfileEvaluated(progressId, progressService.completeStepByMember(progressId, stepId, userId));
    }

    /** ADMIN による代理完了。認可は呼び出し元の責務。 */
    public StepCompletionResponse adminCompleteStep(Long progressId, Long stepId) {
        return withProfileEvaluated(progressId, progressService.adminCompleteStep(progressId, stepId));
    }

    /** リセット。認可は呼び出し元の責務。プロフィールが登録済みなら、そのステップは済んだ状態から始まる。 */
    public ResetProgressResponse reset(Long progressId) {
        ResetProgressResponse reset = progressService.reset(progressId);
        return evaluateProfile(progressId)
                .map(state -> new ResetProgressResponse(reset.id(), state.status(), state.completedSteps(),
                        state.totalSteps(), state.completionRate()))
                .orElse(reset);
    }

    /**
     * 加入したメンバーのオンボーディングを開始する。
     *
     * <p>組織への招待はロールによらず加入の監査イベントを出すため、正式メンバーかどうかをここで確かめる
     * （サポーター・既に退会した利用者は対象外）。同じ加入が重複して届いても進捗は 1 件のまま。</p>
     */
    public void startForNewMember(Long userId, String scopeType, Long scopeId) {
        if (!accessControlService.isRegularMemberOrAbove(userId, scopeId, scopeType)) {
            return;
        }
        Optional<Long> started;
        try {
            started = progressService.startIfAbsent(userId, scopeType, scopeId);
        } catch (DataIntegrityViolationException e) {
            // 重複イベントが同時に走ると、後から INSERT した側が UNIQUE 違反になる。相手が作った進捗があれば目的は達している
            if (progressService.hasStarted(userId, scopeType, scopeId)) {
                return;
            }
            throw e;
        }
        started.ifPresent(this::evaluateProfile);
    }

    /**
     * プロフィール更新後に、本人の進行中の進捗すべて（スコープを問わない）を評価する。
     *
     * <p>1 件の失敗でほかの進捗を止めない。失敗はまとめて最後に投げ直す。</p>
     */
    public void evaluateProfileOf(Long userId) {
        List<Long> progressIds = progressService.findInProgressIds(userId);
        if (progressIds.isEmpty() || !userStatusLookupService.hasDisplayNameAndAvatar(userId)) {
            return;
        }
        RuntimeException failure = null;
        for (Long progressId : progressIds) {
            try {
                progressService.completeProfileSteps(progressId);
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    // ── 内部 ────────────────────────────────────────────────────

    private StepCompletionResponse withProfileEvaluated(Long progressId, StepCompletionResponse done) {
        return evaluateProfile(progressId)
                .map(state -> new StepCompletionResponse(done.stepId(), done.isCompleted(), done.completedAt(),
                        done.completionType(), state.status(), state.completedSteps(), state.totalSteps(), state.completionRate()))
                .orElse(done);
    }

    /** 解放済みのプロフィールのステップがあり、本人のプロフィールが揃っていれば自動完了する。 */
    private Optional<OnboardingProgressState> evaluateProfile(Long progressId) {
        return progressService.findOwnerAwaitingProfile(progressId)
                .filter(userStatusLookupService::hasDisplayNameAndAvatar)
                .map(owner -> progressService.completeProfileSteps(progressId));
    }

    private List<OnboardingProgressDetailResponse> withScopeNames(List<OnboardingProgressDetailResponse> details) {
        Map<Long, String> teams = nameResolverService.resolveTeamNames(scopeIds(details, SCOPE_TEAM));
        Map<Long, String> organizations =
                nameResolverService.resolveOrganizationNames(scopeIds(details, SCOPE_ORGANIZATION));
        return details.stream()
                .map(d -> d.withScopeName((SCOPE_TEAM.equals(d.scopeType()) ? teams : organizations).get(d.scopeId())))
                .toList();
    }

    private static Set<Long> scopeIds(List<OnboardingProgressDetailResponse> details, String scopeType) {
        return details.stream().filter(d -> scopeType.equals(d.scopeType()))
                .map(OnboardingProgressDetailResponse::scopeId).collect(Collectors.toSet());
    }

    private static Pageable stableOrder(Pageable pageable) {
        Sort sort = pageable.getSort().isSorted() ? pageable.getSort() : DEFAULT_SORT;
        return PageRequests.of(pageable.getPageNumber(), pageable.getPageSize(), sort.and(TIE_BREAKER));
    }
}
