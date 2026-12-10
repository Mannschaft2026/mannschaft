package com.mannschaft.app.notification.credit;

import com.mannschaft.app.config.jackson.LocalDateTimeTimezoneDeserializer;
import com.mannschaft.app.notification.credit.entity.NotificationSourceType;
import com.mannschaft.app.notification.credit.entity.OrganizationNotificationBalanceEntity;
import com.mannschaft.app.notification.credit.event.NotificationCreditFreeQuotaAlertEvent;
import com.mannschaft.app.notification.credit.event.NotificationCreditQuotaReachedEvent;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPackageRepository;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.notification.credit.repository.NotificationMonthlyUsageRepository;
import com.mannschaft.app.notification.credit.repository.OrganizationNotificationBalanceRepository;
import com.mannschaft.app.notification.credit.service.NotificationCreditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 通知クレジットの「上限到達（送信停止の予告）」通知の発行条件（戦役 CMP-261201-2347 陣 A3-2、マスター裁可 3）。
 *
 * <p>無料枠（月 10,000 通）とクレジット残高を使い切って猶予期間（72 時間）が始まった瞬間に、
 * {@link NotificationCreditQuotaReachedEvent} を<b>1 回だけ</b>発行する（猶予期間中の追加送信では再発行しない）。
 * 「上限に近い」（9,000 通・90%）の既存アラートは月 1 回のまま変えない。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("通知クレジット 上限到達の通知（陣 A3-2）")
class NotificationCreditQuotaReachedEventTest {

    @Mock private OrganizationNotificationBalanceRepository balanceRepository;
    @Mock private NotificationCreditPurchaseRepository purchaseRepository;
    @Mock private NotificationCreditPackageRepository packageRepository;
    @Mock private NotificationMonthlyUsageRepository monthlyUsageRepository;
    @Mock private ApplicationEventPublisher eventPublisher;

    /** 猶予期間の開始は注入した壁時計で行う（#5517、CMP-261002-1600）。実時刻から離れた固定時刻を与える。 */
    private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 1, 15, 12, 0, 0);

    private NotificationCreditService service;

    private OrganizationNotificationBalanceEntity balance;

    @BeforeEach
    void setUp() {
        Clock fixedClock = Clock.fixed(
                FIXED_NOW.atZone(LocalDateTimeTimezoneDeserializer.SERVER_ZONE).toInstant(),
                LocalDateTimeTimezoneDeserializer.SERVER_ZONE);
        service = new NotificationCreditService(balanceRepository, purchaseRepository, packageRepository,
                monthlyUsageRepository, eventPublisher, fixedClock);
        balance = OrganizationNotificationBalanceEntity.builder()
                .organizationId(1L)
                .freeUsedThisMonth(9_950L)
                .freeQuotaMonth(LocalDate.now().withDayOfMonth(1))
                .alertSentThisMonth(true)
                .creditBalance(0L)
                .gracePeriodDebt(0L)
                .build();
        given(balanceRepository.findByOrganizationIdForUpdate(1L)).willReturn(Optional.of(balance));
        given(balanceRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
        given(monthlyUsageRepository.findByOrganizationIdAndMonthAndSourceType(any(), any(), any()))
                .willReturn(Optional.empty());
        given(monthlyUsageRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
    }

    @Test
    @DisplayName("無料枠と残高を使い切って猶予期間が始まった送信で 1 回だけ発行し、猶予期間中の追加送信では発行しない")
    void 猶予開始で1回だけ発行する() {
        service.consume(1L, 100, NotificationSourceType.NOTIFY_ALL);

        assertThat(balance.getGracePeriodStartAt()).isNotNull();
        verify(eventPublisher, times(1)).publishEvent(new NotificationCreditQuotaReachedEvent(1L));

        service.consume(1L, 30, NotificationSourceType.NOTIFY_ALL);
        service.consume(1L, 30, NotificationSourceType.CONFIRMABLE);

        verify(eventPublisher, times(1)).publishEvent(isA(NotificationCreditQuotaReachedEvent.class));
    }

    @Test
    @DisplayName("無料枠の範囲内（上限未到達）では発行しない")
    void 上限未到達では発行しない() {
        service.consume(1L, 50, NotificationSourceType.NOTIFY_ALL);

        assertThat(balance.getGracePeriodStartAt()).isNull();
        verify(eventPublisher, never()).publishEvent(isA(NotificationCreditQuotaReachedEvent.class));
    }

    @Test
    @DisplayName("クレジット残高で賄える超過（購入済み）は送信が止まらないので発行しない")
    void 残高で賄えれば発行しない() {
        balance.addCredits(1_000L);

        service.consume(1L, 100, NotificationSourceType.NOTIFY_ALL);

        verify(eventPublisher, never()).publishEvent(isA(NotificationCreditQuotaReachedEvent.class));
    }

    @Test
    @DisplayName("上限に近い（9,000 通）アラートは従来どおり月 1 回（既に送信済みの月は再発行しない）")
    void 上限に近いアラートは月1回() {
        service.consume(1L, 10, NotificationSourceType.NOTIFY_ALL);

        verify(eventPublisher, never()).publishEvent(isA(NotificationCreditFreeQuotaAlertEvent.class));
    }
}
