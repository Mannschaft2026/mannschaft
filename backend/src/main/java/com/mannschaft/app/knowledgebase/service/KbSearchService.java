package com.mannschaft.app.knowledgebase.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.knowledgebase.KnowledgeBaseMapper;
import com.mannschaft.app.knowledgebase.dto.KbPageSummaryResponse;
import com.mannschaft.app.knowledgebase.repository.KbPageQueryRepository;
import com.mannschaft.app.knowledgebase.repository.KbPageRepository;
import com.mannschaft.app.search.SearchQueryText;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * ナレッジベース全文検索サービス。
 * キーワードによるページ検索とアクセスレベルフィルタリングを担当する。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class KbSearchService {

    private final KbPageRepository pageRepository;
    private final KbPageQueryRepository pageQueryRepository;
    private final KnowledgeBaseMapper mapper;

    /**
     * 公開ページを検索する。空白で区切った語をすべて含むページを、関連度の高い順に返す（閲覧できるページだけ）。
     *
     * @param keyword 検索キーワード（記号は文字として扱う。空白だけなら COMMON_001）
     * @param admin   閲覧者がスコープの管理者か
     */
    public List<KbPageSummaryResponse> search(String keyword, String scopeType, Long scopeId, boolean admin) {
        String normalized = SearchQueryText.normalize(keyword);
        if (normalized.isEmpty()) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        List<String> likePatterns = SearchQueryText.terms(normalized).stream()
                .map(SearchQueryText::containsPattern)
                .toList();
        List<Long> pageIds = pageQueryRepository.searchPublished(normalized, likePatterns, scopeType, scopeId, !admin);

        return pageRepository.findAllInOrder(pageIds).stream()
                .filter(p -> KbAccessGuard.isVisible(p, admin))
                .map(mapper::toSummaryResponse)
                .toList();
    }
}
