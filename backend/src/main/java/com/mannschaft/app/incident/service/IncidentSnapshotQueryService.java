package com.mannschaft.app.incident.service;

import com.mannschaft.app.incident.repository.IncidentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Optional;

/**
 * 他ドメインがインシデントの内容を読むための窓口。Entity と Repository をドメインの外へ出さない。
 *
 * <p>認可は行わない。インシデントのイベントを受けたシステム内部の処理から呼ぶこと。</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class IncidentSnapshotQueryService {

    private final IncidentRepository incidentRepository;

    /** インシデントの読み取り専用の写し。{@code createdOn} は作成日（作成日時が無ければ {@code null}）。 */
    public record IncidentSnapshot(String scopeType, Long scopeId, String title, String description,
                                   LocalDate createdOn) {}

    /** 未削除のインシデントを返す。不在・削除済みなら空。 */
    public Optional<IncidentSnapshot> findSnapshot(Long incidentId) {
        return incidentRepository.findByIdAndDeletedAtIsNull(incidentId)
                .map(i -> new IncidentSnapshot(i.getScopeType(), i.getScopeId(), i.getTitle(),
                        i.getDescription(),
                        i.getCreatedAt() != null ? i.getCreatedAt().toLocalDate() : null));
    }
}
