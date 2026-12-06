package com.mannschaft.app.notification.credit.event;

import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.role.service.RoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 通知クレジットの「上限に近い」「上限到達で送信停止」の組織管理者向け通知（戦役 CMP-261201-2347 陣 A3-2、マスター裁可 3）。
 *
 * <p>先行リリースでは決済（クレジット購入）を閉じ、無料枠（組織ごと月 10,000 通）で止める運用にする。閉鎖中の通知文は
 * 購入を促さず、「上限（10,000 通）に達すると 72 時間の猶予後に送信が止まる」「翌月 1 日に無料枠が戻る」ことを伝える。
 * 開いているときは従来どおり（購入の案内を含む）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("通知クレジット 上限の通知文（閉鎖中は購入を促さない・陣 A3-2）")
class NotificationCreditQuotaAlertClosureTest {

    @Mock private NotificationDeliveryRunner notificationDeliveryRunner;
    @Mock private RoleService roleService;
    @Mock private UserLocaleCache userLocaleCache;
    @Mock private ExtendedScopeGate extendedScopeGate;

    private NotificationCreditFreeQuotaAlertListener listener;

    @BeforeEach
    void setUp() {
        ResourceBundleMessageSource messageSource = new ResourceBundleMessageSource();
        messageSource.setBasename("messages");
        messageSource.setDefaultEncoding("UTF-8");
        listener = new NotificationCreditFreeQuotaAlertListener(
                notificationDeliveryRunner, roleService, userLocaleCache, messageSource, extendedScopeGate);
        given(roleService.getAdminUserIdsByOrganizationId(1L)).willReturn(List.of(5L, 6L));
        given(userLocaleCache.getLocales(List.of(5L, 6L))).willReturn(Map.of(5L, "ja", 6L, "en"));
        given(notificationDeliveryRunner.sendOne(any())).willReturn(NotificationDeliveryResult.DELIVERED);
    }

    private List<NotificationDeliveryRequest> sent(int expected) {
        ArgumentCaptor<NotificationDeliveryRequest> captor = ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(expected)).sendOne(captor.capture());
        return captor.getAllValues();
    }

    @Test
    @DisplayName("閉鎖中の「上限に近い」（90%）: 組織 ADMIN 全員へ、購入ではなく上限到達で 72 時間後に止まる旨を伝える")
    void 閉鎖中の上限に近い通知は停止予告() {
        given(extendedScopeGate.isClosed()).willReturn(true);

        listener.onNotificationCreditFreeQuotaAlert(new NotificationCreditFreeQuotaAlertEvent(1L));

        List<NotificationDeliveryRequest> requests = sent(2);
        NotificationDeliveryRequest ja = requests.get(0);
        assertThat(ja.notificationType()).isEqualTo("NOTIFICATION_CREDIT_ALERT");
        assertThat(ja.body()).contains("90%").contains("72時間").doesNotContain("クレジットから消費").doesNotContain("購入");
        NotificationDeliveryRequest en = requests.get(1);
        assertThat(en.body()).contains("90%").contains("72 hours").doesNotContain("deducted from credits")
                .doesNotContainIgnoringCase("purchase");
    }

    @Test
    @DisplayName("開いているときの「上限に近い」は従来どおり（超過分はクレジットから消費）")
    void 開いていれば従来文面() {
        given(extendedScopeGate.isClosed()).willReturn(false);

        listener.onNotificationCreditFreeQuotaAlert(new NotificationCreditFreeQuotaAlertEvent(1L));

        assertThat(sent(2).get(0).body()).contains("クレジットから消費");
    }

    @Test
    @DisplayName("閉鎖中の「上限到達」: 組織 ADMIN 全員へ、72 時間後に送信が止まり翌月 1 日に戻る旨を伝える（購入は促さない）")
    void 閉鎖中の上限到達通知() {
        given(extendedScopeGate.isClosed()).willReturn(true);

        listener.onNotificationCreditQuotaReached(new NotificationCreditQuotaReachedEvent(1L));

        List<NotificationDeliveryRequest> requests = sent(2);
        NotificationDeliveryRequest ja = requests.get(0);
        assertThat(ja.recipientUserId()).isEqualTo(5L);
        assertThat(ja.notificationType()).isEqualTo("NOTIFICATION_CREDIT_QUOTA_REACHED");
        assertThat(ja.sourceType()).isEqualTo("NOTIFICATION_CREDIT");
        assertThat(ja.sourceId()).isEqualTo(1L);
        assertThat(ja.actionUrl()).isEqualTo("/organizations/1/settings/notification-credits");
        assertThat(ja.title()).isNotBlank().doesNotContain("{");
        assertThat(ja.body()).contains("72時間").contains("停止").contains("1日").doesNotContain("購入");
        assertThat(requests.get(1).body()).contains("72 hours").doesNotContainIgnoringCase("purchase");
    }

    @Test
    @DisplayName("開いているときの「上限到達」: 送信停止の予告に加えてクレジット購入で継続できる旨を伝える")
    void 開いていれば購入の案内つき() {
        given(extendedScopeGate.isClosed()).willReturn(false);

        listener.onNotificationCreditQuotaReached(new NotificationCreditQuotaReachedEvent(1L));

        NotificationDeliveryRequest ja = sent(2).get(0);
        assertThat(ja.body()).contains("72時間").contains("購入");
    }
}
