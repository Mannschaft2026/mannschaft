package com.mannschaft.app.ranch.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ranchsource.SourceOutboxAdminService;
import com.mannschaft.app.common.ranchsource.SourceOutboxErrorCode;
import com.mannschaft.app.common.ranchsource.api.SourceOutboxAdminFacade;
import com.mannschaft.app.common.ranchsource.api.SourceOutboxAdminProvider;
import com.mannschaft.app.common.ranchsource.api.SourceOutboxHealthRow;
import com.mannschaft.app.ranch.RanchErrorCode;
import com.mannschaft.app.ranch.reward.RanchRewardSourceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 管理窓口と四源集計の契約を検証する。fresh HTTP認可と実際の源取得は実ITで検証する。 */
@ExtendWith(MockitoExtension.class)
class RanchSourceAdminFacadeTest {
    private static final Long ACTOR = 71L;
    private final ObjectMapper mapper = new ObjectMapper();
    private final RanchAdminAdmission admission = mock(RanchAdminAdmission.class);
    @Mock private ObjectProvider<SourceOutboxAdminFacade> provider;
    private final SourceOutboxAdminFacade source = mock(SourceOutboxAdminFacade.class);
    private RanchSourceAdminFacade facade;

    @BeforeEach
    void setup() {
        facade = new RanchSourceAdminFacade(admission, new RanchAdminInputParser(), provider);
        // この単体試験の受付済み主体。認可のDB判定を成功証明へ代用しない。
        when(admission.checked(eq(ACTOR), any())).thenAnswer(invocation -> {
            Supplier<?> operation = invocation.getArgument(1);
            return operation.get();
        });
    }

    @Test
    void 源窓口不在は正常ゼロや確定破棄004ではなく不確実503を返す() {
        assertThatThrownBy(() -> facade.health(ACTOR))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", SourceOutboxErrorCode.SOURCEOUTBOX_001)
                .hasFieldOrPropertyWithValue("httpStatusOverride", HttpStatus.SERVICE_UNAVAILABLE);
        verifyNoInteractions(source);
    }

    @Test
    void 四源を列挙順に集計して従来の時刻と件数文字列を返す() {
        var now = Instant.parse("2026-12-22T12:00:00.123456789Z");
        var observedAt = Instant.parse("2026-12-22T12:00:00.123456Z");
        var expected = List.of(
                new SourceOutboxHealthRow(RanchRewardSourceType.ATTENDANCE_RESPONSE, "0", "0", null),
                new SourceOutboxHealthRow(RanchRewardSourceType.TIMELINE_ORIGINAL, "1", "0", 0L),
                new SourceOutboxHealthRow(RanchRewardSourceType.BLOG_FIRST_PUBLISH, "9007199254740993", "2", 3L),
                new SourceOutboxHealthRow(RanchRewardSourceType.PERSONAL_RECALL_COMPLETE, "0", "4", null));
        var providers = new ArrayList<SourceOutboxAdminProvider>();
        for (var row : expected.reversed()) {
            var outbox = mock(SourceOutboxAdminProvider.class);
            when(outbox.sourceType()).thenReturn(row.sourceType());
            when(outbox.health(observedAt)).thenReturn(row);
            providers.add(outbox);
        }
        when(provider.getIfAvailable()).thenReturn(new SourceOutboxAdminService(providers,
                Clock.fixed(now, ZoneOffset.UTC)));

        var response = facade.health(ACTOR);

        assertThat(response.observedAt()).isEqualTo(observedAt);
        assertThat(response.sources()).containsExactlyElementsOf(expected);
    }

    @Test
    void 四源の取得失敗は部分集計や正常ゼロを返さない() {
        var now = Instant.parse("2026-12-22T12:00:00Z");
        var providers = new ArrayList<SourceOutboxAdminProvider>();
        for (var sourceType : RanchRewardSourceType.values()) {
            var outbox = mock(SourceOutboxAdminProvider.class);
            when(outbox.sourceType()).thenReturn(sourceType);
            providers.add(outbox);
        }
        when(providers.getFirst().health(now)).thenThrow(new DataAccessResourceFailureException("fixture"));
        when(provider.getIfAvailable()).thenReturn(new SourceOutboxAdminService(providers,
                Clock.fixed(now, ZoneOffset.UTC)));

        assertThatThrownBy(() -> facade.health(ACTOR))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", SourceOutboxErrorCode.SOURCEOUTBOX_001);
    }

    @Test
    void 源の保存後ACK不明例外を確定拒否へ再分類しない() throws Exception {
        when(provider.getIfAvailable()).thenReturn(source);
        UUID event = UUID.randomUUID(), key = UUID.randomUUID();
        var failure = new BusinessException(SourceOutboxErrorCode.SOURCEOUTBOX_001, HttpStatus.SERVICE_UNAVAILABLE);
        doThrow(failure).when(source).retry(eq(ACTOR), eq(RanchRewardSourceType.BLOG_FIRST_PUBLISH), eq(event), eq(key), any());
        var body = mapper.readTree("{\"reasonCode\":\"MANUAL_RETRY\"}");
        assertThatThrownBy(() -> facade.retry(ACTOR, RanchRewardSourceType.BLOG_FIRST_PUBLISH, event, key, body))
                .isSameAs(failure);
    }

    @Test
    void 本文でactorを指定した再処理は源を呼ぶ前に拒否する() throws Exception {
        var body = mapper.readTree("{\"reasonCode\":\"MANUAL_RETRY\",\"actorUserId\":99}");
        assertThatThrownBy(() -> facade.retry(ACTOR, RanchRewardSourceType.BLOG_FIRST_PUBLISH, UUID.randomUUID(), UUID.randomUUID(), body))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", RanchErrorCode.RANCH_006);
        verifyNoInteractions(provider, source);
    }
}
