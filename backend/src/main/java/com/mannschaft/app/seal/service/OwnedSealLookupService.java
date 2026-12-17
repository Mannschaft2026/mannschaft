package com.mannschaft.app.seal.service;

import com.mannschaft.app.seal.repository.ElectronicSealRepository;
import com.mannschaft.app.seal.spi.OwnedSeal;
import com.mannschaft.app.seal.spi.OwnedSealLookup;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * {@link OwnedSealLookup} の実装（先行リリース 陣 A4-5 T9。CMP-261201-2347）。
 *
 * <p>照会は {@code SealService#findSealOrThrow} と同じ {@code findByIdAndUserId}。論理削除済みは
 * エンティティの {@code @SQLRestriction} で除かれる。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OwnedSealLookupService implements OwnedSealLookup {

    private final ElectronicSealRepository sealRepository;

    @Override
    public Optional<OwnedSeal> findOwnedSeal(Long sealId, Long ownerUserId) {
        if (sealId == null || ownerUserId == null) {
            return Optional.empty();
        }
        return sealRepository.findByIdAndUserId(sealId, ownerUserId)
                .map(seal -> new OwnedSeal(seal.getId(), seal.getUserId(), seal.getVariant().name()));
    }
}
