package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.dto.BlogScopeSettingsResponse;
import com.mannschaft.app.cms.dto.UpdateBlogScopeSettingsRequest;
import com.mannschaft.app.cms.entity.BlogScopeSettingsEntity;
import com.mannschaft.app.cms.repository.BlogScopeSettingsRepository;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Optional;

/**
 * チーム／組織のブログ設定（掲載申請の承認不要設定）の取得・更新（CMP-261207-0833。仕様 F06.1 {@code blog_scope_settings}）。
 *
 * <p><b>認可はここでしない</b>。呼び出し側（Controller）が取引の外で {@link BlogScopeSettingsAccessGuard} を先に通し、
 * 解決済みのスコープ ID だけを渡す（本クラスの取引から team / organization / role ドメインへ越境しないため。D-3T）。</p>
 *
 * <p>行が無いスコープは既定値（{@code publicationAutoApprove = false}・{@code version = 0}）を返し、行は作らない
 * （読むだけで書かない）。更新は {@code version} を照合し、行が無いときは 0、あるときは行の version と一致しなければ
 * 409（{@link CmsErrorCode#VERSION_CONFLICT}）。初回保存の同時実行（一意キー違反）と、照合後の並行更新（楽観ロック失敗）も
 * 同じ 409 に写す。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BlogScopeSettingsService {

    /** 設定の行が無いスコープ（既定値のまま）の version。 */
    static final int ABSENT_VERSION = 0;

    private final BlogScopeSettingsRepository repository;

    /** チーム（{@code team=true}）または組織の設定を取得する。行が無ければ既定値。 */
    public BlogScopeSettingsResponse get(boolean team, Long scopeId) {
        return find(team, scopeId)
                .map(BlogScopeSettingsService::toResponse)
                .orElseGet(() -> new BlogScopeSettingsResponse(false, ABSENT_VERSION));
    }

    /**
     * 承認不要の設定を掲載申請で読む（CMP-261207-0834 の申請本体が使う）。行が無ければ false。
     */
    public boolean isPublicationAutoApprove(boolean team, Long scopeId) {
        return find(team, scopeId).map(BlogScopeSettingsEntity::getPublicationAutoApprove).orElse(false);
    }

    /** チーム（{@code team=true}）または組織の設定を更新する。 */
    @Transactional
    public BlogScopeSettingsResponse update(boolean team, Long scopeId, Long actorUserId,
                                            UpdateBlogScopeSettingsRequest request) {
        Optional<BlogScopeSettingsEntity> current = find(team, scopeId);
        BlogScopeSettingsEntity entity;
        if (current.isPresent()) {
            entity = current.get();
            if (!Objects.equals(entity.getVersion(), request.getVersion())) {
                throw new BusinessException(CmsErrorCode.VERSION_CONFLICT);
            }
            entity.changePublicationAutoApprove(request.getPublicationAutoApprove());
        } else {
            if (request.getVersion() != ABSENT_VERSION) {
                throw new BusinessException(CmsErrorCode.VERSION_CONFLICT);
            }
            entity = BlogScopeSettingsEntity.builder()
                    .teamId(team ? scopeId : null)
                    .organizationId(team ? null : scopeId)
                    .publicationAutoApprove(request.getPublicationAutoApprove())
                    .build();
        }
        BlogScopeSettingsEntity saved;
        try {
            saved = repository.saveAndFlush(entity);
        } catch (DataIntegrityViolationException | ObjectOptimisticLockingFailureException e) {
            // 初回保存の同時実行（uq_bss_team / uq_bss_org 違反）・照合後の並行更新は、どちらも version 不一致と同じ 409
            throw new BusinessException(CmsErrorCode.VERSION_CONFLICT);
        }
        log.info("ブログ設定更新: scope={} scopeId={} actor={} publicationAutoApprove={}",
                team ? "TEAM" : "ORGANIZATION", scopeId, actorUserId, saved.getPublicationAutoApprove());
        return toResponse(saved);
    }

    private Optional<BlogScopeSettingsEntity> find(boolean team, Long scopeId) {
        return team ? repository.findByTeamId(scopeId) : repository.findByOrganizationId(scopeId);
    }

    private static BlogScopeSettingsResponse toResponse(BlogScopeSettingsEntity entity) {
        return new BlogScopeSettingsResponse(entity.getPublicationAutoApprove(), entity.getVersion());
    }
}
