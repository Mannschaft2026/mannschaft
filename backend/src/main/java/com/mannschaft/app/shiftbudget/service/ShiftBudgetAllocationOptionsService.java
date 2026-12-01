package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.common.*;
import com.mannschaft.app.shiftbudget.*;
import com.mannschaft.app.shiftbudget.dto.*;
import com.mannschaft.app.todo.*;
import com.mannschaft.app.budget.service.ShiftBudgetOptionBudgetReadService;
import com.mannschaft.app.organization.service.ShiftBudgetOptionOrganizationReadService;
import com.mannschaft.app.todo.service.ShiftBudgetOptionProjectReadService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.*;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.util.*;

/** 作成フォーム候補を束ねる（この取りまとめ役はトランザクションを持たない）。 */
@Service @RequiredArgsConstructor
public class ShiftBudgetAllocationOptionsService {
 private final ShiftBudgetFeatureService feature; private final AccessControlService access;
 private final ShiftBudgetOptionBudgetReadService budgetRead;
 private final ShiftBudgetOptionOrganizationReadService organizationRead;
 private final ShiftBudgetOptionProjectReadService projectRead;
 public ShiftBudgetAllocationOptionsResponse options(Long org,String kind,Long fiscalYearId,String projectScope,Long teamId,ProjectStatus status,int page,int size){
  feature.requireEnabled(org); Long u=SecurityUtils.getCurrentUserId();
  if(!access.isSystemAdmin(u)&&(!access.isMember(u,org,"ORGANIZATION")||!access.hasPermission(u,org,"ORGANIZATION","BUDGET_ADMIN"))) throw new BusinessException(ShiftBudgetErrorCode.BUDGET_ADMIN_REQUIRED);
  return switch(kind){
   case "fiscalYears" -> budgetRead.fiscalYears(org);
   case "categories" -> budgetRead.categories(org,fiscalYearId);
   case "teams" -> organizationRead.teams(org);
   case "projects" -> projectRead.projects(org,u,projectScope,teamId,status,page,size);
   default -> throw bad();}; }
 private ResponseStatusException bad(){ return new ResponseStatusException(HttpStatus.BAD_REQUEST); }
}
