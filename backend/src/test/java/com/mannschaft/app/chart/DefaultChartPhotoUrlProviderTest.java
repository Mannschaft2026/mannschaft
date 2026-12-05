package com.mannschaft.app.chart;

import com.mannschaft.app.common.storage.StorageService;
import java.time.Duration;
import java.time.LocalDateTime;
import com.mannschaft.app.common.timezone.TimezoneContextHolder;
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
        LocalDateTime before = LocalDateTime.now(TimezoneContextHolder.get());
        assertThat(provider.generateSignedUrl("charts/key")).isEqualTo("signed");
        assertThat(provider.getExpiresAt()).isBetween(before.plusMinutes(15),
                LocalDateTime.now(TimezoneContextHolder.get()).plusMinutes(15));
        verify(storage).generateDownloadUrl("charts/key", Duration.ofMinutes(15));
    }

    @Test
    void 署名失敗は公開URLへ代替せず伝播する() {
        StorageService storage = mock(StorageService.class);
        when(storage.generateDownloadUrl("charts/key", Duration.ofMinutes(15))).thenThrow(new IllegalStateException());
        assertThatThrownBy(() -> new DefaultChartPhotoUrlProvider(storage).generateSignedUrl("charts/key"))
                .isInstanceOf(IllegalStateException.class);
    }
}
