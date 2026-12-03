package com.mannschaft.app.landing.service;

import com.mannschaft.app.landing.dto.PublicStatsResponse;
import com.mannschaft.app.landing.repository.PublicStatsRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ランディングページ公開統計サービス。
 */
@Service
@RequiredArgsConstructor
public class PublicStatsService {

    private final PublicStatsRepository publicStatsRepository;

    @Transactional(readOnly = true)
    @Cacheable("public-stats")
    public PublicStatsResponse getPublicStats() {
        return publicStatsRepository.readCounts();
    }
}
