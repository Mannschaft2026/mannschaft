package com.mannschaft.app.knowledgebase.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.knowledgebase.KnowledgeBaseErrorCode;
import com.mannschaft.app.knowledgebase.KnowledgeBaseMapper;
import com.mannschaft.app.knowledgebase.dto.KbPageSummaryResponse;
import com.mannschaft.app.knowledgebase.entity.KbPageEntity;
import com.mannschaft.app.knowledgebase.entity.KbPageFavoriteEntity;
import com.mannschaft.app.knowledgebase.repository.KbPageFavoriteRepository;
import com.mannschaft.app.knowledgebase.repository.KbPageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * ナレッジベースお気に入りサービス。
 * お気に入りの取得・追加・削除を担当する。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class KbFavoriteService {

    /** お気に入り上限件数 */
    private static final int MAX_FAVORITES = 50;

    private final KbPageRepository pageRepository;
    private final KbPageFavoriteRepository favoriteRepository;
    private final KnowledgeBaseMapper mapper;

    /**
     * 自分のお気に入りのうち、指定スコープの閲覧できるページを、登録の新しい順に取得する。
     */
    public List<KbPageSummaryResponse> getFavorites(Long userId, String scopeType, Long scopeId, boolean admin) {
        List<Long> pageIds = favoriteRepository.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .map(KbPageFavoriteEntity::getKbPageId)
                .toList();
        return pageRepository.findAllInOrder(pageIds).stream()
                .filter(p -> p.getScopeType().equals(scopeType) && p.getScopeId().equals(scopeId))
                .filter(p -> KbAccessGuard.isVisible(p, admin))
                .map(mapper::toSummaryResponse)
                .toList();
    }

    /**
     * お気に入りを追加する。同じスコープの閲覧できるページだけを受ける（別スコープは KB_001、閲覧不可は KB_002）。
     */
    @Transactional
    public void addFavorite(Long pageId, String scopeType, Long scopeId, Long userId, boolean admin) {
        KbPageEntity page = pageRepository.findByIdAndScopeTypeAndScopeIdAndDeletedAtIsNull(pageId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(KnowledgeBaseErrorCode.KB_001));
        if (!KbAccessGuard.isVisible(page, admin)) {
            throw new BusinessException(KnowledgeBaseErrorCode.KB_002);
        }

        // 重複確認
        if (favoriteRepository.findByKbPageIdAndUserId(pageId, userId).isPresent()) {
            return; // 既にお気に入り登録済みの場合は冪等に処理
        }

        // 上限確認 (KB_008)
        int currentCount = favoriteRepository.countByUserId(userId);
        if (currentCount >= MAX_FAVORITES) {
            throw new BusinessException(KnowledgeBaseErrorCode.KB_008);
        }

        KbPageFavoriteEntity favorite = KbPageFavoriteEntity.builder()
                .kbPageId(pageId)
                .userId(userId)
                .build();
        favoriteRepository.save(favorite);

        log.info("お気に入りを追加しました: pageId={}, userId={}", pageId, userId);
    }

    /**
     * お気に入りを削除する（物理削除）。登録後に見えなくなった・削除されたページも、自分の登録は外せる。
     * 別スコープのページは KB_001。
     */
    @Transactional
    public void removeFavorite(Long pageId, String scopeType, Long scopeId, Long userId) {
        boolean inOtherScope = pageRepository.findById(pageId)
                .filter(p -> !p.getScopeType().equals(scopeType) || !p.getScopeId().equals(scopeId))
                .isPresent();
        if (inOtherScope) {
            throw new BusinessException(KnowledgeBaseErrorCode.KB_001);
        }

        favoriteRepository.findByKbPageIdAndUserId(pageId, userId)
                .ifPresent(favorite -> {
                    favoriteRepository.delete(favorite);
                    log.info("お気に入りを削除しました: pageId={}, userId={}", pageId, userId);
                });
    }
}
