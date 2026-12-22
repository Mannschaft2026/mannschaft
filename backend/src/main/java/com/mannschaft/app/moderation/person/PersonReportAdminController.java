package com.mannschaft.app.moderation.person;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
import static com.mannschaft.app.moderation.person.PersonReportDtos.*;

/** 現役のスコープ管理者だけが人通報を処理する。 */
@RestController
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
@AuthorizedInService
public class PersonReportAdminController {
    private final PersonReportService service;
    /** PersonReportService#list が現役所属と管理権限を照合する。 */
    @GetMapping("/api/v1/teams/{scope}/person-reports")
    @Operation(operationId = "listTeamPersonReports")
    public ApiResponse<Page<Item>> teamList(@PathVariable String scope, @RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size) {
        return ApiResponse.of(service.list(SecurityUtils.getCurrentUserId(), "TEAM", scope, page, size));
    }
    /** PersonReportService#list が現役所属と管理権限を照合する。 */
    @GetMapping("/api/v1/organizations/{scope}/person-reports")
    @Operation(operationId = "listOrganizationPersonReports")
    public ApiResponse<Page<Item>> organizationList(@PathVariable String scope, @RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size) {
        return ApiResponse.of(service.list(SecurityUtils.getCurrentUserId(), "ORGANIZATION", scope, page, size));
    }
    /** PersonReportService#detail が権限と対象本人の除外を検査する。 */
    @GetMapping("/api/v1/teams/{scope}/person-reports/{id}")
    @Operation(operationId = "getTeamPersonReport")
    public ApiResponse<Item> teamDetail(@PathVariable String scope, @PathVariable UUID id) {
        return ApiResponse.of(service.detail(SecurityUtils.getCurrentUserId(), "TEAM", scope, id));
    }
    /** PersonReportService#detail が権限と対象本人の除外を検査する。 */
    @GetMapping("/api/v1/organizations/{scope}/person-reports/{id}")
    @Operation(operationId = "getOrganizationPersonReport")
    public ApiResponse<Item> organizationDetail(@PathVariable String scope, @PathVariable UUID id) {
        return ApiResponse.of(service.detail(SecurityUtils.getCurrentUserId(), "ORGANIZATION", scope, id));
    }
    /** PersonReportService#outcome が権限と対象本人の除外を検査する。 */
    @PatchMapping("/api/v1/teams/{scope}/person-reports/{id}/outcome")
    @Operation(operationId = "recordTeamPersonReportOutcome")
    public ApiResponse<Item> teamOutcome(@PathVariable String scope, @PathVariable UUID id, @Valid @RequestBody Outcome body) {
        return ApiResponse.of(service.outcome(SecurityUtils.getCurrentUserId(), "TEAM", scope, id, body));
    }
    /** PersonReportService#outcome が権限と対象本人の除外を検査する。 */
    @PatchMapping("/api/v1/organizations/{scope}/person-reports/{id}/outcome")
    @Operation(operationId = "recordOrganizationPersonReportOutcome")
    public ApiResponse<Item> organizationOutcome(@PathVariable String scope, @PathVariable UUID id, @Valid @RequestBody Outcome body) {
        return ApiResponse.of(service.outcome(SecurityUtils.getCurrentUserId(), "ORGANIZATION", scope, id, body));
    }
}
