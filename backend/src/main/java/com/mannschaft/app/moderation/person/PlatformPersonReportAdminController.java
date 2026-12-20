package com.mannschaft.app.moderation.person;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import org.springframework.web.bind.annotation.*;
import static com.mannschaft.app.moderation.person.PersonReportDtos.*;

/** 運営宛ての人通報を現役のシステム管理者が処理する。 */
@RestController
@RequestMapping("/api/v1/admin/moderation/person-reports")
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@AuthorizedByPathConfig("/api/v1/admin/moderation/**")
@RequiredArgsConstructor
public class PlatformPersonReportAdminController {
    private final PersonReportService service;

    @GetMapping
    @Operation(operationId = "listPlatformPersonReports")
    public ApiResponse<Page<Item>> list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.of(service.platformList(SecurityUtils.getCurrentUserId(), page, size));
    }

    @GetMapping("/{id}")
    @Operation(operationId = "getPlatformPersonReport")
    public ApiResponse<Item> detail(@PathVariable UUID id) {
        return ApiResponse.of(service.platformDetail(SecurityUtils.getCurrentUserId(), id));
    }

    @PatchMapping("/{id}/outcome")
    @Operation(operationId = "recordPlatformPersonReportOutcome")
    public ApiResponse<PlatformOutcome> outcome(@PathVariable UUID id, @Valid @RequestBody Outcome body) {
        return ApiResponse.of(service.platformOutcome(SecurityUtils.getCurrentUserId(), id, body));
    }
}
