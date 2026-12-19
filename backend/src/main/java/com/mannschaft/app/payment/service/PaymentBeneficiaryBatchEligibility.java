package com.mannschaft.app.payment.service;

import com.mannschaft.app.payment.repository.PaymentBeneficiarySettingRepository;
import com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate.EligibilitySubject;
import com.mannschaft.app.role.service.PaymentDirectEligibilityQuery;
import com.mannschaft.app.role.service.PaymentOrgAudienceBatchQuery;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 単発受益者判定と同じ条件を、要求内の複数スコープへ適用する。 */
@Service
@RequiredArgsConstructor
public class PaymentBeneficiaryBatchEligibility {
    private final PaymentBeneficiarySettingRepository settings;
    private final PaymentDirectEligibilityQuery direct;
    private final PaymentOrgAudienceBatchQuery audience;
    Map<EligibilitySubject, Boolean> evaluate(List<EligibilitySubject> subjects) {
        var valid = subjects.stream().filter(s -> s != null && s.userId() != null
                && (s.teamId() != null || s.organizationId() != null)).distinct().toList();
        var validSet = Set.copyOf(valid);
        Set<Long> users = valid.stream().map(EligibilitySubject::userId).collect(Collectors.toSet());
        Set<Long> teams = valid.stream().map(EligibilitySubject::teamId).filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        Set<Long> orgs = valid.stream().filter(s -> s.teamId() == null).map(EligibilitySubject::organizationId).collect(Collectors.toSet());
        Map<Long, Boolean> teamSettings = new HashMap<>();
        Map<Long, Boolean> orgSettings = new HashMap<>();
        if (!teams.isEmpty()) for (var s : settings.findByTeamIdIn(teams))
            teamSettings.put(s.getTeamId(), Boolean.TRUE.equals(s.getBeneficiaryMemberOnly()));
        if (!orgs.isEmpty()) for (var s : settings.findByOrganizationIdIn(orgs))
            orgSettings.put(s.getOrganizationId(), Boolean.TRUE.equals(s.getBeneficiaryMemberOnly()));
        var states = direct.find(users, teams, orgs);
        var orgAudience = audience.find(orgs, users);
        Map<EligibilitySubject, Boolean> result = new LinkedHashMap<>();
        for (var subject : subjects) {
            if (subject == null || !validSet.contains(subject)) { result.put(subject, false); continue; }
            boolean team = subject.teamId() != null;
            Long scopeId = team ? subject.teamId() : subject.organizationId();
            String scopeType = team ? "TEAM" : "ORGANIZATION";
            boolean memberOnly = (team ? teamSettings : orgSettings).getOrDefault(scopeId, true);
            var state = states.getOrDefault(new PaymentDirectEligibilityQuery.Key(subject.userId(), scopeType, scopeId),
                    new PaymentDirectEligibilityQuery.State(false, false));
            boolean directAllowed = memberOnly ? state.memberRole() : state.membership();
            result.put(subject, directAllowed || (!team && orgAudience.contains(
                    new PaymentOrgAudienceBatchQuery.Pair(scopeId, subject.userId()))));
        }
        return result;
    }
}
