package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverSelectedRecord;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository.PersonalDataRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverPersonalDataQueryService {

    private final RecruitmentNoShowWaiverRepository repository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Map<String, Object>> collectPersonalData(Long targetUserId) {
        Map<UUID, ExportOperation> operations = new LinkedHashMap<>();
        for (PersonalDataRow row : repository.findTargetPersonalData(targetUserId)) {
            operations.computeIfAbsent(row.getOperationId(), ignored -> new ExportOperation(row, new ArrayList<>()))
                    .selected().add(RecruitmentNoShowWaiverDetailQueryService.toSelectedRecord(row));
        }
        return operations.values().stream().map(ExportOperation::toExport).toList();
    }

    private record ExportOperation(PersonalDataRow row, List<RecruitmentNoShowWaiverSelectedRecord> selected) {
        Map<String, Object> toExport() {
            return Map.of("operationId", row.getOperationId().toString(),
                    "createdAt", row.getCreatedAt(), "outcome", row.getOutcome().name(),
                    "selectedCount", row.getSelectedCount(), "scopeType", row.getScopeType().name(),
                    "scopeId", row.getScopeId(), "selectedNoShows", List.copyOf(selected));
        }
    }
}
