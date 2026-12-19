package com.mannschaft.app.moderation.person;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mannschaft.app.moderation.ReportReason;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;

/** 人通報 API の公開データ型。 */
public final class PersonReportDtos {
    private PersonReportDtos() { }
    public record Create(@NotBlank String targetType, @NotBlank String targetKey,
                         @NotBlank String scopeType, @NotBlank String scopeId,
                         @NotNull ReportReason reason, @Size(max = 1000) String description) { }
    public record PlatformCreate(@NotBlank String targetType, @NotBlank String targetKey,
                                 @NotNull ReportReason reason, @Size(max = 1000) String description) { }
    public record PlatformOutcome(String id, String status, OffsetDateTime reviewedAt) { }
    public record Outcome(@NotBlank String status) { }
    public record ScopeOption(String scopeType, String scopeId, String name) { }
    public record Created(String id, String status) { }
    public record HistoryEntry(String action, OffsetDateTime createdAt) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Item(String id, String status, String reason, String description, String targetUserId,
                       String targetDisplayName, OffsetDateTime createdAt, OffsetDateTime reviewedAt,
                       Boolean targetAlreadyBlocked, java.util.List<HistoryEntry> history) { }
}
