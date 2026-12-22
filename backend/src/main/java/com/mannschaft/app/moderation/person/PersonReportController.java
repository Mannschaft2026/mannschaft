package com.mannschaft.app.moderation.person;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import static com.mannschaft.app.moderation.person.PersonReportDtos.*;

/** 本人の閲覧可能な人について、共通所属先への通報を受け付ける。 */
@RestController
@RequestMapping("/api/v1/person-reports")
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class PersonReportController {
    private final PersonReportService service;

    /** 対象の公開状態と共通所属を PersonReportService#eligible で検査する。 */
    @AuthorizedInService
    @GetMapping("/eligible-scopes")
    @Operation(operationId = "listEligiblePersonReportScopes")
    public ApiResponse<Page<ScopeOption>> eligible(@RequestParam String targetType, @RequestParam String targetKey,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.of(service.eligible(SecurityUtils.getCurrentUserId(), targetType, targetKey, page, size));
    }
    /** 対象の公開状態と双方の現役所属を PersonReportService#create で検査する。 */
    @AuthorizedInService
    @PostMapping
    @Operation(operationId = "createPersonReport")
    public ResponseEntity<ApiResponse<Created>> create(@Valid @RequestBody Create body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(service.create(SecurityUtils.getCurrentUserId(), body)));
    }
    @AuthorizedInService
    @PostMapping("/platform")
    @Operation(operationId = "createPlatformPersonReport", responses = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "受付完了"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429", description = "受付上限",
                    headers = @io.swagger.v3.oas.annotations.headers.Header(name = "Retry-After", description = "再試行までの秒数"))})
    public ResponseEntity<ApiResponse<Created>> createPlatform(@Valid @RequestBody PlatformCreate body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(service.createPlatform(SecurityUtils.getCurrentUserId(), body)));
    }

}
