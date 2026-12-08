package com.mannschaft.app.chart;

import com.mannschaft.app.common.storage.StorageService;
import java.time.Duration;
import java.time.LocalDateTime;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** プライベートなカルテ写真の短時間の署名付き URL を生成する。 */
@Component
@RequiredArgsConstructor
public class DefaultChartPhotoUrlProvider implements ChartPhotoUrlProvider {

    private static final Duration TTL = Duration.ofMinutes(15);
    private final StorageService storageService;

    @Override
    public String generateSignedUrl(String r2Key) {
        return storageService.generateDownloadUrl(r2Key, TTL);
    }

    @Override
    public LocalDateTime getExpiresAt() {
        return LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE).plus(TTL);
    }
}
