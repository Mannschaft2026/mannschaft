package com.mannschaft.app.member.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.MemberMapper;
import com.mannschaft.app.member.dto.MemberProfileResponse;
import com.mannschaft.app.member.dto.SelfEditMemberProfileRequest;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.repository.MemberProfileFieldRepository;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import java.util.Set;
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

    @Transactional
    public MemberProfileResponse write(MemberProfileEntity entity, Long teamId, SelfEditMemberProfileRequest request) {
        String custom = request.getCustomFieldValues() == null ? entity.getCustomFieldValues()
                : mergeSelfFields(teamId, entity.getCustomFieldValues(), request.getCustomFieldValues());
        entity.selfEdit(request.getBio() == null ? entity.getBio() : request.getBio(), entity.getPhotoS3Key(), custom);
        return mapper.toMemberProfileResponse(profiles.save(entity));
    }

    private String mergeSelfFields(Long teamId, String original, String changes) {
        try {
            JsonNode updates = objectMapper.readTree(changes);
            JsonNode existing = original == null ? objectMapper.createObjectNode() : objectMapper.readTree(original);
            if (updates == null || !updates.isObject() || existing == null || !existing.isObject()) {
                throw new BusinessException(MemberErrorCode.INVALID_CUSTOM_FIELD);
            }
            Set<String> allowed = fields.findByTeamIdAndIsActiveTrueOrderBySortOrder(teamId).stream()
                    .map(field -> field.getId().toString()).collect(Collectors.toSet());
            ObjectNode merged = (ObjectNode) existing.deepCopy();
            var entries = updates.fields();
            while (entries.hasNext()) {
                var entry = entries.next();
                if (!allowed.contains(entry.getKey()) || !entry.getValue().isTextual()) {
                    throw new BusinessException(MemberErrorCode.INVALID_CUSTOM_FIELD);
                }
                merged.set(entry.getKey(), entry.getValue());
            }
            return objectMapper.writeValueAsString(merged);
        } catch (JsonProcessingException ex) {
            throw new BusinessException(MemberErrorCode.INVALID_CUSTOM_FIELD);
        }
    }
}
