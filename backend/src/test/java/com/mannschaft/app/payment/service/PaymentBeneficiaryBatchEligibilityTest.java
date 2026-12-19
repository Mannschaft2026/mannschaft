package com.mannschaft.app.payment.service;

import com.mannschaft.app.payment.entity.PaymentBeneficiarySettingEntity;
import com.mannschaft.app.payment.repository.PaymentBeneficiarySettingRepository;
import com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate.EligibilitySubject;
import com.mannschaft.app.role.service.PaymentDirectEligibilityQuery;
import com.mannschaft.app.role.service.PaymentOrgAudienceBatchQuery;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentBeneficiaryBatchEligibilityTest {
    @Test void mergesMemberOnlySettingsDirectAndOrgAudiencePerRequestedPair() {
        var settings = mock(PaymentBeneficiarySettingRepository.class);
        var direct = mock(PaymentDirectEligibilityQuery.class);
        var audience = mock(PaymentOrgAudienceBatchQuery.class);
        var service = new PaymentBeneficiaryBatchEligibility(settings, direct, audience);
        var teamSupporter = new EligibilitySubject(1L, 10L, null);
        var orgMember = new EligibilitySubject(2L, null, 20L);
        var orgOutsider = new EligibilitySubject(3L, null, 20L);
        var missingScope = new EligibilitySubject(1L, null, null);
        when(settings.findByTeamIdIn(Set.of(10L))).thenReturn(List.of(
                PaymentBeneficiarySettingEntity.builder().teamId(10L).beneficiaryMemberOnly(false).build()));
        when(direct.find(Set.of(1L,2L,3L), Set.of(10L), Set.of(20L))).thenReturn(Map.of(
                new PaymentDirectEligibilityQuery.Key(1L,"TEAM",10L), new PaymentDirectEligibilityQuery.State(true,false)));
        when(audience.find(Set.of(20L),Set.of(1L,2L,3L))).thenReturn(Set.of(new PaymentOrgAudienceBatchQuery.Pair(20L,2L)));
        var result = service.evaluate(List.of(teamSupporter,orgMember,orgOutsider,missingScope));
        assertTrue(result.get(teamSupporter)); assertTrue(result.get(orgMember));
        assertFalse(result.get(orgOutsider)); assertFalse(result.get(missingScope));
        verify(direct).find(Set.of(1L,2L,3L),Set.of(10L),Set.of(20L));
        verify(audience).find(Set.of(20L),Set.of(1L,2L,3L));
    }
}
