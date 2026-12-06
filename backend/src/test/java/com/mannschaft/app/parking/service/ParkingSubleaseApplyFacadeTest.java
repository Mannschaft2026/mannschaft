package com.mannschaft.app.parking.service;

import com.mannschaft.app.parking.dto.ApplySubleaseRequest;
import com.mannschaft.app.parking.dto.SubleaseApplicationResponse;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.service.ProxyInputExecutionRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ParkingSubleaseApplyFacade} の単体テスト（CMP-261124-2329）。
 * 申込（parking の TX）→ 代理記録（proxy の窓口）の順に確定させ、代理記録の失敗は申込を補償で取り消すことを固定する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ParkingSubleaseApplyFacade 単体テスト")
class ParkingSubleaseApplyFacadeTest {

    private static final List<Long> SPACE_IDS = List.of(1L);
    private static final Long SUBLEASE_ID = 5L;
    private static final Long APPLICATION_ID = 77L;

    @Mock
    private ParkingSubleaseService subleaseService;

    @Mock
    private ProxyInputExecutionRecorder recorder;

    private ProxyInputContext proxyInputContext;
    private ParkingSubleaseApplyFacade facade;
    private ApplySubleaseRequest request;
    private SubleaseApplicationResponse response;

    @BeforeEach
    void setUp() {
        proxyInputContext = new ProxyInputContext();
        facade = new ParkingSubleaseApplyFacade(subleaseService, proxyInputContext, recorder);
        request = mock(ApplySubleaseRequest.class);
        response = mock(SubleaseApplicationResponse.class);
        lenient().when(response.getId()).thenReturn(APPLICATION_ID);
        given(subleaseService.apply(SPACE_IDS, SUBLEASE_ID, 10L, request)).willReturn(response);
    }

    private void activateProxy() {
        proxyInputContext.activate(10L, 3L, "PAPER_FORM", "cabinet-A", Set.of(), 500L);
    }

    @Test
    @DisplayName("本人の申込は代理記録を呼ばない")
    void 本人の申込は代理記録なし() {
        assertThat(facade.apply("TEAM", 40L, SPACE_IDS, SUBLEASE_ID, 10L, request)).isSameAs(response);

        verify(recorder, never()).recordExecution(anyString(), anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("代理入力（TEAM）は申込の後に代理記録をチーム文脈つきで呼ぶ")
    void 代理入力TEAMは申込の後に代理記録() {
        activateProxy();

        assertThat(facade.apply("TEAM", 40L, SPACE_IDS, SUBLEASE_ID, 10L, request)).isSameAs(response);

        InOrder order = inOrder(subleaseService, recorder);
        order.verify(subleaseService).apply(SPACE_IDS, SUBLEASE_ID, 10L, request);
        order.verify(recorder).recordExecution("PARKING_APPLICATION", "PARKING_SUBLEASE_APPLICATION", APPLICATION_ID, 40L);
        verify(subleaseService, never()).discardApplication(anyLong());
    }

    @Test
    @DisplayName("代理入力（ORGANIZATION）はチーム文脈なしで代理記録を呼ぶ")
    void 代理入力ORGはチーム文脈なし() {
        activateProxy();

        facade.apply("ORGANIZATION", 500L, SPACE_IDS, SUBLEASE_ID, 10L, request);

        verify(recorder).recordExecution("PARKING_APPLICATION", "PARKING_SUBLEASE_APPLICATION", APPLICATION_ID, null);
    }

    @Test
    @DisplayName("代理記録が失敗したら申込を取り消して元の例外を返す（代理記録の無い代理申込を残さない）")
    void 代理記録の失敗は申込を補償する() {
        activateProxy();
        IllegalStateException failure = new IllegalStateException("proxy down");
        willThrow(failure).given(recorder)
                .recordExecution("PARKING_APPLICATION", "PARKING_SUBLEASE_APPLICATION", APPLICATION_ID, 40L);

        assertThatThrownBy(() -> facade.apply("TEAM", 40L, SPACE_IDS, SUBLEASE_ID, 10L, request)).isSameAs(failure);

        verify(subleaseService).discardApplication(APPLICATION_ID);
    }

    @Test
    @DisplayName("補償も失敗したら補償の例外を元の例外に添えて返す（握りつぶさない）")
    void 補償の失敗は元の例外に添える() {
        activateProxy();
        IllegalStateException failure = new IllegalStateException("proxy down");
        IllegalStateException compensation = new IllegalStateException("db down");
        willThrow(failure).given(recorder)
                .recordExecution("PARKING_APPLICATION", "PARKING_SUBLEASE_APPLICATION", APPLICATION_ID, 40L);
        willThrow(compensation).given(subleaseService).discardApplication(APPLICATION_ID);

        assertThatThrownBy(() -> facade.apply("TEAM", 40L, SPACE_IDS, SUBLEASE_ID, 10L, request))
                .isSameAs(failure)
                .satisfies(ex -> assertThat(ex.getSuppressed()).containsExactly(compensation));
    }
}
