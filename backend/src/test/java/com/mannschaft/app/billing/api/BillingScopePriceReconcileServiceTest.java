package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.*;
import com.mannschaft.app.billing.BillingContractPriceReconcileStateWriter.*;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BillingScopePriceReconcileServiceTest {
    @Mock BillingAccessGuard access;
    @Mock BillingScopedPriceHoldQueryRepository holds;
    @Mock BillingContractRepository contracts;
    @Mock BillingPriceBandVersionRepository bands;
    @Mock BillingContractPriceReconcileStateWriter stateWriter;
    @Mock BillingPriceObservationGateway gateway;
    @Mock BillingContractPriceReconcileService reconcile;
    final UUID contractId = UUID.randomUUID(), bandId = UUID.randomUUID(), customerId = UUID.randomUUID();
    final Instant now = Instant.parse("2026-12-21T00:00:00Z");

    BillingScopePriceReconcileService service() {
        return new BillingScopePriceReconcileService(access, holds, contracts, bands, stateWriter, gateway,
                reconcile, Clock.fixed(now, ZoneOffset.UTC));
    }
    void allowed(EntitlementScopeKind kind) { given(access.canManageByActorId(11L, kind, 42L)).willReturn(true); }
    BillingContractEntity contract(EntitlementScopeKind kind, long scope) {
        var c = BillingContractEntity.builder().scopeKind(kind).scopeId(scope).contractKind(ContractKind.PLAN)
                .planKey("BASIC").version(4L).status(ContractStatus.ACTIVE).priceBandVersionId(bandId)
                .billingCustomerId(customerId).pspSubscriptionRef("sub_owned").pspCustomerRef("cus_owned")
                .priceReconcileReason("ITEM_MISMATCH").priceReconcileCheckedAt(now.minusSeconds(1)).build();
        c.setId(contractId); return c;
    }
    Plan plan(EntitlementScopeKind kind, long version) {
        return plan(kind, version, "cus_owned", null);
    }

    private Plan plan(EntitlementScopeKind kind, long version, String contractCustomer, UUID initialRegistration) {
        Band band = new Band(bandId, 1L, BillingProductKind.PLAN, "BASIC", kind, "price_expected", 1000L, "JPY");
        Customer customer = new Customer(customerId, 1L, "cus_owned", "ACTIVE", kind, 42L, null);
        return new Plan(new Snapshot(contractId, kind, 42L, version, bandId, customerId, "sub_owned", contractCustomer,
                ContractKind.PLAN, "BASIC", ContractStatus.ACTIVE, 1100, null, null,
                "ITEM_MISMATCH", now.minusSeconds(1), null, band, customer, new Operation(null,null,null,0L), null, false, initialRegistration));
    }
    BillingPriceObservationGateway.Observation observation(String customer) {
        return new BillingPriceObservationGateway.Observation("sub_owned", customer,
                List.of(new BillingPriceObservationGateway.Item("price_actual", new BigDecimal("1234.50"), "JPY")),
                true, BillingPriceObservationGateway.PendingChange.NO);
    }
    @ParameterizedTest
    @EnumSource(value=EntitlementScopeKind.class,names={"TEAM","ORG"})
    void listingIsScopedAndNeverContactsStripe(EntitlementScopeKind kind) {
        allowed(kind); given(holds.findForScope(eq(kind),eq(42L),any())).willReturn(new PageImpl<>(List.of()));
        var result=service().list(11,kind,42L,0,500);
        assertThat(result.getItems()).isEmpty(); assertThat(result.getSize()).isEqualTo(100);
        verifyNoInteractions(gateway,stateWriter,reconcile);
    }
    @Test
    void listIncludesOnlyRequestedScopeAndBatchLoadsPriceWithoutStripe() {
        allowed(EntitlementScopeKind.TEAM);
        var c=contract(EntitlementScopeKind.TEAM,42);
        var band=BillingPriceBandVersionEntity.builder().productKind(BillingProductKind.PLAN).productKey("BASIC")
                .scopeKind(EntitlementScopeKind.TEAM).inputAmount(1000L).currency("JPY").build();
        band.setId(bandId);
        given(holds.findForScope(eq(EntitlementScopeKind.TEAM),eq(42L),any())).willReturn(new PageImpl<>(List.of(c)));
        given(bands.findAllById(any())).willReturn(List.of(band));
        var result=service().list(11,EntitlementScopeKind.TEAM,42L,0,20);
        assertThat(result.getItems()).singleElement().satisfies(item->{
            assertThat(item.getContractId()).isEqualTo(contractId); assertThat(item.getExpectedUnitAmount()).isEqualTo("1000");
            assertThat(item.getObservedUnitAmount()).isNull(); assertThat(item.getObservedAt()).isNull();
        });
        verifyNoInteractions(gateway,stateWriter,reconcile);
    }
    @ParameterizedTest
    @EnumSource(value=EntitlementScopeKind.class,names={"TEAM","ORG"})
    void memberWithoutBillingPermissionGets403(EntitlementScopeKind kind) {
        given(access.isScopeMember(11L,kind,42L)).willReturn(true);
        assertThatThrownBy(()->service().detail(11,kind,42L,contractId)).isInstanceOfSatisfying(BusinessException.class,
                e->assertThat(e.getErrorCode()).isEqualTo(EntitlementErrorCode.SCOPE_FORBIDDEN));
        verifyNoInteractions(contracts,gateway,reconcile);
    }
    @Test
    void outsiderIncludingSystemAdminWithoutMembershipGets404() {
        assertThatThrownBy(()->service().detail(11,EntitlementScopeKind.TEAM,42L,contractId))
                .isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        verifyNoInteractions(contracts,gateway,reconcile);
    }
    @Test
    void differentScopeContractIs404BeforeObservationOrMutation() {
        allowed(EntitlementScopeKind.TEAM);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(contract(EntitlementScopeKind.TEAM,43)));
        assertThatThrownBy(()->service().detail(11,EntitlementScopeKind.TEAM,42L,contractId))
                .isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        verifyNoInteractions(gateway,stateWriter,reconcile);
    }
    @Test
    void missingContractIs404AndUserScopeIsRejected() {
        allowed(EntitlementScopeKind.ORG);
        assertThatThrownBy(()->service().detail(11,EntitlementScopeKind.ORG,42L,contractId))
                .isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        assertThatThrownBy(()->service().list(11,EntitlementScopeKind.USER,42L,0,20)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(gateway,stateWriter,reconcile);
    }
    @Test
    void recoveredContractIsNotAVisibleHold() {
        allowed(EntitlementScopeKind.TEAM);
        var recovered=contract(EntitlementScopeKind.TEAM,42);
        recovered.setPriceReconcileReason(null);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(recovered));
        assertThatThrownBy(()->service().detail(11,EntitlementScopeKind.TEAM,42L,contractId))
                .isInstanceOfSatisfying(BusinessException.class,
                        e->assertThat(e.getErrorCode()).isEqualTo(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        verifyNoInteractions(gateway,stateWriter,reconcile);
    }
    @Test
    void detailReadsCurrentStripeAmountOnlyWithOwnershipAndSameGeneration() {
        allowed(EntitlementScopeKind.TEAM);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(contract(EntitlementScopeKind.TEAM,42)));
        given(stateWriter.begin(contractId,4L,EntitlementScopeKind.TEAM,42L)).willReturn(plan(EntitlementScopeKind.TEAM,4));
        given(stateWriter.begin(contractId,null,EntitlementScopeKind.TEAM,42L)).willReturn(plan(EntitlementScopeKind.TEAM,4));
        given(gateway.observe("sub_owned")).willReturn(observation("cus_owned"));
        var result=service().detail(11,EntitlementScopeKind.TEAM,42L,contractId);
        assertThat(result.getExpectedUnitAmount()).isEqualTo("1000"); assertThat(result.getObservedUnitAmount()).isEqualTo("1234.5");
        assertThat(result.getObservedCurrency()).isEqualTo("JPY"); assertThat(result.getObservedAt()).isEqualTo(now);
        verifyNoInteractions(reconcile); verify(stateWriter,never()).complete(any(),any());
    }
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cus_dedicated", "cus_owned"})
    void dedicatedDetailAcceptsOnlyTheStripeCustomerOfTheContract(String observedCustomer) {
        var kind = EntitlementScopeKind.ORG;
        allowed(kind);
        var registration = UUID.randomUUID();
        var held = contract(kind, 42L);
        held.setPspCustomerRef("cus_dedicated");
        held.setInitialCardRegistrationId(registration);
        var dedicated = plan(kind, 4L, "cus_dedicated", registration);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(held));
        given(stateWriter.begin(contractId, 4L, kind, 42L)).willReturn(dedicated);
        given(stateWriter.begin(contractId, null, kind, 42L)).willReturn(dedicated);
        given(gateway.observe("sub_owned")).willReturn(observation(observedCustomer));

        var result = service().detail(11L, kind, 42L, contractId);
        if ("cus_dedicated".equals(observedCustomer)) {
            assertThat(result.getStatus()).isEqualTo("HELD");
            assertThat(result.getObservedUnitAmount()).isEqualTo("1234.5");
        } else {
            assertThat(result.getStatus()).isEqualTo("UNVERIFIED");
            assertThat(result.getObservedUnitAmount()).isNull();
        }
        verifyNoInteractions(reconcile);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"foreignCustomer", "changedGeneration"})
    void foreignCustomerAndChangedGenerationNeverExposeObservation(String cause) {
        allowed(EntitlementScopeKind.ORG);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(contract(EntitlementScopeKind.ORG,42)));
        given(stateWriter.begin(contractId,4L,EntitlementScopeKind.ORG,42L)).willReturn(plan(EntitlementScopeKind.ORG,4));
        given(stateWriter.begin(contractId,null,EntitlementScopeKind.ORG,42L))
                .willReturn(plan(EntitlementScopeKind.ORG,"changedGeneration".equals(cause) ? 5 : 4));
        given(gateway.observe("sub_owned")).willReturn(observation("foreignCustomer".equals(cause) ? "cus_other" : "cus_owned"));
        var result=service().detail(11,EntitlementScopeKind.ORG,42L,contractId);
        assertThat(result.getObservedUnitAmount()).isNull(); assertThat(result.getObservedAt()).isNull();
        verifyNoInteractions(reconcile);
    }

    @Test
    void detailSuppressesProviderFailureAndDoesNotChangeHold() {
        allowed(EntitlementScopeKind.TEAM);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(contract(EntitlementScopeKind.TEAM,42)));
        given(stateWriter.begin(contractId,4L,EntitlementScopeKind.TEAM,42L)).willReturn(plan(EntitlementScopeKind.TEAM,4));
        given(stateWriter.begin(contractId,null,EntitlementScopeKind.TEAM,42L)).willReturn(plan(EntitlementScopeKind.TEAM,4));
        given(gateway.observe("sub_owned")).willThrow(new IllegalStateException("provider unavailable"));
        var result=service().detail(11,EntitlementScopeKind.TEAM,42L,contractId);
        assertThat(result.getReason()).isEqualTo("ITEM_MISMATCH");
        assertThat(result.getStatus()).isEqualTo("UNVERIFIED");
        assertThat(result.getObservedUnitAmount()).isNull(); assertThat(result.getObservedAt()).isNull();
        verifyNoInteractions(reconcile); verify(stateWriter,never()).complete(any(),any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"empty", "multiple", "incomplete", "pending"})
    void uncertainItemsNeverExposeTheObservedAmount(String cause) {
        allowed(EntitlementScopeKind.TEAM);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(contract(EntitlementScopeKind.TEAM,42)));
        given(stateWriter.begin(contractId,4L,EntitlementScopeKind.TEAM,42L)).willReturn(plan(EntitlementScopeKind.TEAM,4));
        given(stateWriter.begin(contractId,null,EntitlementScopeKind.TEAM,42L)).willReturn(plan(EntitlementScopeKind.TEAM,4));
        var item=new BillingPriceObservationGateway.Item("price_actual",new BigDecimal("1234"),"JPY");
        var items="empty".equals(cause) ? List.<BillingPriceObservationGateway.Item>of()
                : "multiple".equals(cause) ? List.of(item,item) : List.of(item);
        given(gateway.observe("sub_owned")).willReturn(new BillingPriceObservationGateway.Observation(
                "sub_owned","cus_owned",items,!"incomplete".equals(cause),
                "pending".equals(cause) ? BillingPriceObservationGateway.PendingChange.YES : BillingPriceObservationGateway.PendingChange.NO));
        var response=service().detail(11,EntitlementScopeKind.TEAM,42L,contractId);
        assertThat(response.getStatus()).isEqualTo("UNVERIFIED");
        assertThat(response.getObservedUnitAmount()).isNull(); assertThat(response.getObservedAt()).isNull();
        verifyNoInteractions(reconcile);
    }

    @Test
    void reconcileUsesAuthorizedScopeAndVersionAndReportsRecoveryOnlyAfterReadback() {
        allowed(EntitlementScopeKind.TEAM);
        var contract=contract(EntitlementScopeKind.TEAM,42);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(contract));
        var applied = new BillingContractPriceReconcileService.ReconcileResult(contractId, 5L, null, now,
                BillingContractPriceReconcileService.Outcome.MATCHED, new BigDecimal("1000"), "JPY");
        given(stateWriter.begin(contractId,4L,EntitlementScopeKind.TEAM,42L)).willReturn(plan(EntitlementScopeKind.TEAM,4));
        given(reconcile.reconcile(contractId,4L,EntitlementScopeKind.TEAM,42L)).willReturn(applied);
        Plan old=plan(EntitlementScopeKind.TEAM,5);
        Snapshot s=old.snapshot();
        Snapshot recovered=new Snapshot(s.contractId(),s.scopeKind(),s.scopeId(),s.version(),s.bandId(),s.customerId(),
                s.subscriptionRef(),s.customerRef(),s.kind(),s.productKey(),s.status(),s.priceJpySnapshot(),
                s.memberCountSnapshot(),s.bandNoSnapshot(),null,now,s.requestedAt(),s.band(),s.customer(),
                s.latestOperation(),s.operationId(),s.pendingChange(),s.initialCardRegistrationId());
        given(stateWriter.begin(contractId,null,EntitlementScopeKind.TEAM,42L)).willReturn(new Plan(recovered));
        var response=service().reconcile(11,EntitlementScopeKind.TEAM,42L,contractId);
        assertThat(response.getStatus()).isEqualTo("RECOVERED");
        assertThat(response.getObservedAt()).isEqualTo(now);
        assertThat(response.getObservedUnitAmount()).isEqualTo("1000");
        verify(reconcile).reconcile(contractId,4L,EntitlementScopeKind.TEAM,42L);
        verifyNoInteractions(gateway);
    }

    @Test
    void detailNeverSerializesStripeIdentifiers() throws Exception {
        allowed(EntitlementScopeKind.TEAM);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(contract(EntitlementScopeKind.TEAM,42)));
        given(stateWriter.begin(contractId,4L,EntitlementScopeKind.TEAM,42L)).willReturn(plan(EntitlementScopeKind.TEAM,4));
        given(stateWriter.begin(contractId,null,EntitlementScopeKind.TEAM,42L)).willReturn(plan(EntitlementScopeKind.TEAM,4));
        given(gateway.observe("sub_owned")).willReturn(observation("cus_owned"));
        var response=service().detail(11,EntitlementScopeKind.TEAM,42L,contractId);
        String json=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().writeValueAsString(response);
        assertThat(json).doesNotContain("sub_owned", "cus_owned", "price_expected", "price_actual");
    }

    @Test
    void reconcileDoesNotExposeAnObservationIfThePriceBandChangedDuringReadback() {
        allowed(EntitlementScopeKind.TEAM);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(contract(EntitlementScopeKind.TEAM,42)));
        Plan before=plan(EntitlementScopeKind.TEAM,4);
        given(stateWriter.begin(contractId,4L,EntitlementScopeKind.TEAM,42L)).willReturn(before);
        given(reconcile.reconcile(contractId,4L,EntitlementScopeKind.TEAM,42L)).willReturn(
                new BillingContractPriceReconcileService.ReconcileResult(contractId,5L,null,now,
                        BillingContractPriceReconcileService.Outcome.MATCHED,new BigDecimal("1000"),"JPY"));
        Snapshot s=before.snapshot();
        Band changed=new Band(bandId,2L,BillingProductKind.PLAN,"BASIC",EntitlementScopeKind.TEAM,"price_expected",2000L,"JPY");
        Snapshot after=new Snapshot(s.contractId(),s.scopeKind(),s.scopeId(),5L,s.bandId(),s.customerId(),
                s.subscriptionRef(),s.customerRef(),s.kind(),s.productKey(),s.status(),s.priceJpySnapshot(),
                s.memberCountSnapshot(),s.bandNoSnapshot(),null,now,s.requestedAt(),changed,s.customer(),
                s.latestOperation(),s.operationId(),s.pendingChange(),s.initialCardRegistrationId());
        given(stateWriter.begin(contractId,null,EntitlementScopeKind.TEAM,42L)).willReturn(new Plan(after));
        var response=service().reconcile(11,EntitlementScopeKind.TEAM,42L,contractId);
        assertThat(response.getStatus()).isEqualTo("UNVERIFIED");
        assertThat(response.getObservedUnitAmount()).isNull(); assertThat(response.getObservedAt()).isNull();
    }

    @Test
    void appendedOperationEvenWithSameLatestIdSuppressesOldObservation() {
        allowed(EntitlementScopeKind.TEAM);
        given(contracts.findByIdAndDeletedAtIsNull(contractId)).willReturn(Optional.of(contract(EntitlementScopeKind.TEAM,42)));
        Snapshot base=plan(EntitlementScopeKind.TEAM,4).snapshot();
        UUID operationId=UUID.randomUUID();
        Snapshot original=new Snapshot(base.contractId(),base.scopeKind(),base.scopeId(),base.version(),base.bandId(),base.customerId(),
                base.subscriptionRef(),base.customerRef(),base.kind(),base.productKey(),base.status(),base.priceJpySnapshot(),
                base.memberCountSnapshot(),base.bandNoSnapshot(),base.reason(),base.checkedAt(),base.requestedAt(),base.band(),base.customer(),
                new Operation(operationId,1L,BillingOperationStatus.APPLIED,1L),null,false,base.initialCardRegistrationId());
        Plan before=new Plan(original);
        given(stateWriter.begin(contractId,4L,EntitlementScopeKind.TEAM,42L)).willReturn(before);
        given(gateway.observe("sub_owned")).willReturn(observation("cus_owned"));
        Snapshot s=before.snapshot();
        Snapshot after=new Snapshot(s.contractId(),s.scopeKind(),s.scopeId(),s.version(),s.bandId(),s.customerId(),
                s.subscriptionRef(),s.customerRef(),s.kind(),s.productKey(),s.status(),s.priceJpySnapshot(),
                s.memberCountSnapshot(),s.bandNoSnapshot(),s.reason(),s.checkedAt(),s.requestedAt(),s.band(),s.customer(),
                new Operation(operationId,1L,BillingOperationStatus.APPLIED,2L),null,false,s.initialCardRegistrationId());
        given(stateWriter.begin(contractId,null,EntitlementScopeKind.TEAM,42L)).willReturn(new Plan(after));
        var response=service().detail(11,EntitlementScopeKind.TEAM,42L,contractId);
        assertThat(response.getStatus()).isEqualTo("UNVERIFIED");
        assertThat(response.getObservedUnitAmount()).isNull(); assertThat(response.getObservedAt()).isNull();
    }
}
