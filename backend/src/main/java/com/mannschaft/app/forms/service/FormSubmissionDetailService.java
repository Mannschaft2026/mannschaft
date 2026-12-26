package com.mannschaft.app.forms.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.forms.FormErrorCode;
import com.mannschaft.app.forms.FormMapper;
import com.mannschaft.app.forms.FormScopes;
import com.mannschaft.app.forms.dto.FormSubmissionResponse;
import com.mannschaft.app.forms.entity.FormSubmissionEntity;
import com.mannschaft.app.forms.entity.FormSubmissionValueEntity;
import com.mannschaft.app.forms.entity.FormTemplateEntity;
import com.mannschaft.app.forms.repository.FormSubmissionRepository;
import com.mannschaft.app.forms.repository.FormSubmissionValueRepository;
import com.mannschaft.app.forms.repository.FormTemplateRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 提出の詳細取得。
 *
 * <p>閲覧者の役割の判定は role ドメインを読むため、トランザクションを持たないこのクラスに置く
 * （{@code @Transactional} はドメイン内に閉じる）。読み取りだけで、遅延読み込みする関連も無い。</p>
 */
@Service
@RequiredArgsConstructor
public class FormSubmissionDetailService {

    private final FormSubmissionRepository submissionRepository;
    private final FormSubmissionValueRepository valueRepository;
    private final FormTemplateRepository templateRepository;
    private final FormMapper formMapper;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 提出詳細を取得する。見られるのは提出者本人と、そのスコープの ADMIN / DEPUTY_ADMIN だけ。
     * それ以外の在籍者・別スコープの URL は 404 で存在を教えない。
     *
     * @param scopeType    スコープ種別
     * @param scopeId      スコープID
     * @param userId       操作ユーザーID
     * @param submissionId 提出ID
     * @return 提出レスポンス
     */
    public FormSubmissionResponse getSubmission(String scopeType, Long scopeId, Long userId, Long submissionId) {
        FormSubmissionEntity entity = submissionRepository.findById(submissionId)
                .filter(s -> s.getScopeType().equalsIgnoreCase(scopeType) && s.getScopeId().equals(scopeId))
                .orElseThrow(() -> new BusinessException(FormErrorCode.SUBMISSION_NOT_FOUND));
        String canonical = FormScopes.canonical(scopeType);
        scopeContentAccessGate.checkScopeContentAccess(userId, scopeId, canonical);
        if (!userId.equals(entity.getSubmittedBy())
                && !accessControlService.isAdminOrAbove(userId, scopeId, canonical)) {
            throw new BusinessException(FormErrorCode.SUBMISSION_NOT_FOUND);
        }
        List<FormSubmissionValueEntity> values = valueRepository.findBySubmissionId(submissionId);
        String templateName = templateRepository.findById(entity.getTemplateId())
                .map(FormTemplateEntity::getName).orElse(null);
        return formMapper.toSubmissionResponseWithValues(entity, values, templateName);
    }
}
