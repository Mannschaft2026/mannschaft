package com.mannschaft.app.member.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.MemberMapper;
import com.mannschaft.app.member.PageStatus;
import com.mannschaft.app.member.dto.MemberProfileResponse;
import com.mannschaft.app.member.dto.SelfEditMemberProfileRequest;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.MemberProfileFieldEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.function.Function;
import com.mannschaft.app.member.repository.MemberProfileFieldRepository;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 認可済みの本人編集について member ドメイン内の保存を行う。 */
@Service
@RequiredArgsConstructor
public class MemberProfileSelfEditWriter {
    private final MemberProfileRepository profiles;
    private final MemberProfileFieldRepository fields;
    private final MemberMapper mapper;
    private final ObjectMapper objectMapper;
    private final EntityManager entityManager;

    @Transactional
    public MemberProfileResponse write(Long profileId, Long actorUserId, Long pageId, Long teamId,
                                       SelfEditMemberProfileRequest request) {
        MemberProfileEntity entity = entityManager.find(MemberProfileEntity.class, profileId, LockModeType.PESSIMISTIC_WRITE);
        if (entity == null) throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
        entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
        TeamPageEntity page = entityManager.find(TeamPageEntity.class, pageId, LockModeType.PESSIMISTIC_WRITE);
        if (page == null) throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        entityManager.refresh(page, LockModeType.PESSIMISTIC_WRITE);
        if (!pageId.equals(entity.getTeamPageId()) || !actorUserId.equals(entity.getUserId())
                || !Boolean.TRUE.equals(entity.getIsVisible()) || !teamId.equals(page.getTeamId())
                || page.getStatus() != PageStatus.PUBLISHED) {
            throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
        }
        if (!Boolean.TRUE.equals(page.getAllowSelfEdit())) {
            throw new BusinessException(MemberErrorCode.SELF_EDIT_NOT_ALLOWED);
        }
        String custom = request.getCustomFieldValues() == null ? entity.getCustomFieldValues()
                : mergeSelfFields(teamId, entity.getCustomFieldValues(), request.getCustomFieldValues());
        entity.selfEdit(request.getBio() == null ? entity.getBio() : request.getBio(), entity.getPhotoS3Key(), custom);
        return mapper.toMemberProfileResponse(entity);
    }

    private String mergeSelfFields(Long teamId, String original, String changes) {
        try {
            JsonNode updates = objectMapper.readTree(changes);
            JsonNode existing = original == null ? objectMapper.createObjectNode() : objectMapper.readTree(original);
            if (updates == null || !updates.isObject() || existing == null || !existing.isObject()) {
                throw new BusinessException(MemberErrorCode.INVALID_CUSTOM_FIELD);
            }
            Map<String, MemberProfileFieldEntity> allowed = fields.findByTeamIdAndIsActiveTrueOrderBySortOrder(teamId)
                    .stream().collect(Collectors.toMap(field -> field.getId().toString(), Function.identity()));
            ObjectNode merged = (ObjectNode) existing.deepCopy();
            var entries = updates.fields();
            while (entries.hasNext()) {
                var entry = entries.next();
                MemberProfileFieldEntity field = allowed.get(entry.getKey());
                if (field == null || !entry.getValue().isTextual()) {
                    throw new BusinessException(MemberErrorCode.INVALID_CUSTOM_FIELD);
                }
                validateValue(field, entry.getValue().textValue());
                merged.set(entry.getKey(), entry.getValue());
            }
            return objectMapper.writeValueAsString(merged);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(MemberErrorCode.INVALID_CUSTOM_FIELD);
        }
    }
    private void validateValue(MemberProfileFieldEntity field, String value) throws JsonProcessingException {
        if (value.isBlank()) {
            if (Boolean.TRUE.equals(field.getIsRequired())) throw new BusinessException(MemberErrorCode.INVALID_CUSTOM_FIELD);
            return;
        }
        try {
            switch (field.getFieldType()) {
                case TEXT -> { }
                case NUMBER -> new BigDecimal(value);
                case DATE -> LocalDate.parse(value);
                case SELECT -> {
                    JsonNode options = field.getOptions() == null ? null : objectMapper.readTree(field.getOptions());
                    boolean found = false;
                    if (options != null && options.isArray()) {
                        for (JsonNode option : options) if (option.isTextual() && value.equals(option.textValue())) found = true;
                    }
                    if (!found) throw new BusinessException(MemberErrorCode.INVALID_CUSTOM_FIELD);
                }
            }
        } catch (NumberFormatException | DateTimeParseException ex) {
            throw new BusinessException(MemberErrorCode.INVALID_CUSTOM_FIELD);
        }
    }

}
