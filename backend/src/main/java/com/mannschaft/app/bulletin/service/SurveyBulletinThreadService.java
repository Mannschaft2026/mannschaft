package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.BulletinErrorCode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * アンケートと掲示板スレッドの連携サービス。
 *
 * <p>アンケート作成時に専用の掲示板スレッドを自動生成し、
 * アンケート締め切り時にそのスレッドをロックする。</p>
 *
 * <p>クロスドメイン依存の制御:
 * このサービスは bulletin ドメインの Repository のみを使用する。
 * survey ドメインとの連携はイベント経由で行う（直接依存を排除）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SurveyBulletinThreadService {

    private static final String SURVEY_SOURCE_TYPE = "SURVEY";

    private final BulletinThreadRepository bulletinThreadRepository;
    /** フラット enrichment（投稿者名/アバター・カテゴリ・既読・リアクション）を共通経路で適用する。 */
    private final BulletinThreadService bulletinThreadService;
    /** per-scope 所属認可ガード（掲示板ドメインのスレッド読取と同一・非所属は COMMON_002）。 */
    private final BulletinAccessGuard accessGuard;
    /** 親アンケートが下書きの間、専用スレッドを非著者から隠すゲート（CMP-261126-2258）。 */
    private final BulletinSurveyDraftGate surveyDraftGate;
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final SurveyBulletinThreadWriteTransaction transaction;

    /**
     * アンケートに対応する掲示板スレッドを作成する。
     *
     * <p>既にスレッドが存在する場合は重複作成しない（冪等性保証）。</p>
     *
     * <p>スコープ対応: bulletin ドメインは ORGANIZATION / TEAM のみ対応するため、
     * COMMITTEE 等それ以外の scopeType はすべて ORGANIZATION として扱う。</p>
     *
     * <p>authorId は null（システム生成スレッド）。
     * 設計書 F05.1 §3 に従い categoryId も null（未分類）で作成する。</p>
     *
     * @param surveyId  アンケートID
     * @param scopeType スコープ種別文字列（ORGANIZATION / TEAM / COMMITTEE 等）
     * @param scopeId   スコープID
     * @param title     アンケートのタイトル
     * @return 作成または既存のスレッドエンティティ
     */
    public BulletinThreadEntity createForSurvey(long surveyId, String scopeType, long scopeId, String title) {
        ScopeType bulletinScopeType = resolveBulletinScopeType(scopeType);
        return findBySurveyId(surveyId).orElseGet(() -> {
            ExpectedGeneration scope = captureLiveScope(bulletinScopeType, scopeId);
            return transaction.write(scope, () -> findBySurveyId(surveyId)
                    .orElseGet(() -> createThread(surveyId, bulletinScopeType, scopeId, title)));
        });
    }

    private BulletinThreadEntity createThread(long surveyId, ScopeType bulletinScopeType, long scopeId, String title) {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                // categoryId は null（未分類: F05.1 §3 許容済み）
                .scopeType(bulletinScopeType)
                .scopeId(scopeId)
                .authorId(null)           // システム生成スレッドのため author なし
                .title(title + " — 掲示板")
                .body("")
                .sourceType(SURVEY_SOURCE_TYPE)
                .sourceId(surveyId)
                .build();

        BulletinThreadEntity saved = bulletinThreadRepository.save(thread);
        log.info("アンケートスレッド自動作成: surveyId={}, threadId={}", surveyId, saved.getId());
        return saved;
    }

    /**
     * アンケート締め切り時に対応する掲示板スレッドをロックする。
     *
     * <p>スレッドが見つからない場合は何もしない（アンケート作成時の自動生成が
     * 失敗した場合など、スレッドが存在しない状況に対して安全に動作する）。</p>
     *
     * @param surveyId アンケートID
     */
    public void lockForSurvey(long surveyId) {
        findBySurveyId(surveyId).filter(thread -> !thread.getIsLocked()).ifPresent(thread -> {
            ScopeType type = thread.getScopeType();
            Long id = thread.getScopeId();
            ExpectedGeneration scope = captureLiveScope(type, id);
            transaction.write(scope, () -> {
                findBySurveyId(surveyId)
                        .filter(current -> current.getScopeType() == type && id.equals(current.getScopeId()))
                        .filter(current -> !current.getIsLocked())
                        .ifPresent(current -> {
                            current.toggleLock();
                            bulletinThreadRepository.save(current);
                            log.info("アンケートスレッドをロック: surveyId={}, threadId={}", surveyId, current.getId());
                        });
                return null;
            });
        });
    }

    private ExpectedGeneration captureLiveScope(ScopeType type, Long id) {
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(type.name());
        long generation = locks.readGeneration(kind, id);
        // イベント配信前に親が削除済みの場合も、現在の削除世代を保存に使わせない。
        var parent = kind == ScopeLifecycleKind.TEAM
                ? teams.readCommittedState(id) : organizations.readCommittedState(id);
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(BulletinErrorCode.THREAD_NOT_FOUND);
        }
        return new ExpectedGeneration(kind, id, generation, BulletinErrorCode.THREAD_NOT_FOUND);
    }

    /**
     * アンケートIDに対応する掲示板スレッドを検索する。
     *
     * @param surveyId アンケートID
     * @return スレッドエンティティ（存在しない場合は empty）
     */
    public Optional<BulletinThreadEntity> findBySurveyId(long surveyId) {
        return bulletinThreadRepository.findBySourceTypeAndSourceIdAndDeletedAtIsNull(SURVEY_SOURCE_TYPE, surveyId);
    }

    /**
     * アンケートIDに対応する掲示板スレッドをフラット enrich 済みレスポンスで取得する。
     *
     * <p>一覧/詳細と同じ enrichment（投稿者名/アバター・カテゴリ名/色・既読・リアクション集計）を通すため、
     * {@link BulletinThreadService#enrichSingle} に委譲する。スレッドが無ければ empty。</p>
     *
     * <p><b>認可（軍議④・F00漏洩根治）:</b> スレッドが存在する場合は、そのスレッド自身のスコープに対し
     * {@link BulletinAccessGuard#checkScopeContentAccess} で所属を検証する。非所属は COMMON_002(403)。
     * これにより surveyId を知るだけで他スコープの専用スレッド本文/投稿を取得できる漏洩を塞ぐ。
     * 掲示板ドメインのスレッド読取（{@link BulletinThreadService#getThreadGlobal}）と同一の手本。
     * スレッド未存在（empty）はガード前に短絡し、従来どおり 404 となる。</p>
     *
     * @param surveyId      アンケートID
     * @param currentUserId 操作ユーザーID（既読・myReactions の主体。null 可）
     * @return enrich 済みスレッドレスポンス（存在しない場合は empty）
     */
    @Transactional(readOnly = true)
    public Optional<ThreadResponse> findThreadResponseBySurveyId(long surveyId, Long currentUserId) {
        // CMP-261126-2258: 親アンケートが他人の下書きなら、スレッド未存在と同一（empty → 404）。
        if (surveyDraftGate.isSurveyDraftHidden(surveyId, currentUserId)) {
            return Optional.empty();
        }
        return findBySurveyId(surveyId)
                .map(thread -> {
                    // 軍議④ F00漏洩根治: アンケート専用スレッドも per-scope 所属者のみ閲覧可。
                    // 掲示板ドメインのスレッド読取(BulletinThreadService)と同じ BulletinAccessGuard で守る。
                    // 非所属は COMMON_002(403)。スレッド未存在は従来どおり empty→404（存在しないものは gate 前）。
                    accessGuard.checkScopeContentAccess(currentUserId, thread.getScopeType(), thread.getScopeId());
                    return bulletinThreadService.enrichSingle(thread, currentUserId);
                });
    }

    /**
     * survey の scopeType 文字列を bulletin の {@link ScopeType} enum に変換する。
     *
     * <p>bulletin ドメインは ORGANIZATION / TEAM のみ対応する。
     * COMMITTEE 等、TEAM でも ORGANIZATION でもない scopeType は ORGANIZATION として扱う。</p>
     */
    private ScopeType resolveBulletinScopeType(String scopeType) {
        if (scopeType == null) {
            return ScopeType.ORGANIZATION;
        }
        return switch (scopeType.toUpperCase()) {
            case "TEAM" -> ScopeType.TEAM;
            default -> ScopeType.ORGANIZATION;
        };
    }
}
