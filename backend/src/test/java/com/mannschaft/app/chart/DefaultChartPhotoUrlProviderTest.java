package com.mannschaft.app.chart;

import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import com.mannschaft.app.config.jackson.LocalDateTimeTimezoneSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.Duration;
import java.time.LocalDateTime;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class DefaultChartPhotoUrlProviderTest {
    @Test
    void プライベートストレージへ15分の署名を委譲し期限を返す() {
        StorageService storage = mock(StorageService.class);
        when(storage.generateDownloadUrl("charts/key", Duration.ofMinutes(15))).thenReturn("signed");
        DefaultChartPhotoUrlProvider provider = new DefaultChartPhotoUrlProvider(storage);
        LocalDateTime before = LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE);
        assertThat(provider.generateSignedUrl("charts/key")).isEqualTo("signed");
        assertThat(provider.getExpiresAt()).isBetween(before.plusMinutes(15),
                LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE).plusMinutes(15));
        verify(storage).generateDownloadUrl("charts/key", Duration.ofMinutes(15));
    }

    @Test
    void 応答の有効期限はユーザーのタイムゾーンでも同じ時刻を示す() throws Exception {
        TimezoneContextHolder.set(ZoneOffset.UTC);
        try {
            SimpleModule module = new SimpleModule();
            module.addSerializer(LocalDateTime.class, new LocalDateTimeTimezoneSerializer());
            ObjectMapper mapper = new ObjectMapper().registerModule(module);
            Instant before = Instant.now().plus(Duration.ofMinutes(15));
            String json = mapper.writeValueAsString(new DefaultChartPhotoUrlProvider(mock(StorageService.class)).getExpiresAt());
            Instant expiry = OffsetDateTime.parse(mapper.readValue(json, String.class)).toInstant();
            assertThat(expiry).isBetween(before.minusSeconds(1), Instant.now().plus(Duration.ofMinutes(15)).plusSeconds(1));
        } finally {
            TimezoneContextHolder.clear();
        }
    }

    @Test
    void 署名失敗は公開URLへ代替せず伝播する() {
        StorageService storage = mock(StorageService.class);
        when(storage.generateDownloadUrl("charts/key", Duration.ofMinutes(15))).thenThrow(new IllegalStateException());
        assertThatThrownBy(() -> new DefaultChartPhotoUrlProvider(storage).generateSignedUrl("charts/key"))
                .isInstanceOf(IllegalStateException.class);
    }
}
