package com.mannschaft.app.parking.service;

import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.parking.ParkingMapper;
import com.mannschaft.app.parking.entity.ParkingApplicationEntity;
import com.mannschaft.app.parking.event.ParkingApplicationDecidedEvent;
import com.mannschaft.app.parking.event.ParkingApplicationNotificationListener;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class ParkingResultLocalizationTest {

    private ResourceBundleMessageSource messages() {
        ResourceBundleMessageSource source = new ResourceBundleMessageSource();
        source.setBasename("messages");
        source.setDefaultEncoding("UTF-8");
        source.setFallbackToSystemLocale(false);
        return source;
    }

    @Test
    void 受信者の言語で抽選通知を組み立てる() {
        NotificationHelper helper = mock(NotificationHelper.class);
        ParkingApplicationNotificationListener listener = new ParkingApplicationNotificationListener(helper, messages());
        listener.onDecided(new ParkingApplicationDecidedEvent("TEAM", 1L, 2L, 3L, 4L,
                ParkingApplicationDecidedEvent.Outcome.LOTTERY_WON,
                LocalDateTime.of(2026, 11, 24, 12, 0)));

        ArgumentCaptor<NotificationHelper.LocalizedMessageBuilder> builder =
                ArgumentCaptor.forClass(NotificationHelper.LocalizedMessageBuilder.class);
        verify(helper).notifyAllLocalized(eq(List.of(3L)), eq("PARKING_LOTTERY_RESULT"), eq("PARKING_APPLICATION"),
                eq(2L), eq(NotificationScopeType.TEAM), eq(1L), isNull(), eq(4L), builder.capture());

        var localized = new HashSet<NotificationHelper.LocalizedMessage>();
        for (String language : List.of("ja", "en", "de", "es", "ko", "zh")) {
            var message = builder.getValue().build(3L, Locale.forLanguageTag(language));
            assertThat(message.title()).isNotBlank();
            assertThat(message.body()).isNotBlank();
            localized.add(message);
        }
        assertThat(localized).hasSize(6);
    }

    @Test
    void 自動理由は翻訳し予約文字を含む手入力は元の値に戻す() {
        ParkingApplicationResponses responses = new ParkingApplicationResponses(
                Mappers.getMapper(ParkingMapper.class), null, null, null, messages());
        LocaleContextHolder.setLocale(Locale.ENGLISH);
        try {
            var automatic = ParkingApplicationEntity.builder().rejectionReason(ParkingApplicationResponses.LOTTERY_LOST).build();
            assertThat(responses.toResponse(automatic).getRejectionReason())
                    .isEqualTo("Your application was not selected in the lottery");

            var previous = ParkingApplicationEntity.builder().rejectionReason("抽選の結果、落選しました").build();
            assertThat(responses.toResponse(previous).getRejectionReason()).isEqualTo("抽選の結果、落選しました");

            String manual = ParkingApplicationResponses.OTHER_APPROVED;
            var escaped = ParkingApplicationEntity.builder()
                    .rejectionReason(ParkingApplicationResponses.storeManualReason(manual)).build();
            assertThat(responses.toResponse(escaped).getRejectionReason()).isEqualTo(manual);
        } finally {
            LocaleContextHolder.resetLocaleContext();
        }
    }
}
