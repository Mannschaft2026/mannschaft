package com.mannschaft.app.onboarding.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.onboarding.OnboardingErrorCode;
import com.mannschaft.app.onboarding.dto.CreateStepRequest;
import com.mannschaft.app.onboarding.dto.PresetStepResponse;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * プリセットの {@code steps_json} をステップの配列として読む。
 *
 * <p>各ステップはテンプレート作成の要求（{@link CreateStepRequest}）と同じ制約で検査する。
 * ここを通ったプリセットからは、そのままテンプレートを作成できる。</p>
 */
@Component
@RequiredArgsConstructor
public class OnboardingPresetStepsReader {

    private static final String SORT_ORDER = "sortOrder";

    private final ObjectMapper objectMapper;
    private final Validator validator;

    /**
     * 並び順に整えたステップを返す。{@code sortOrder} が無いステップは配列の位置を並び順とする。
     *
     * @throws BusinessException 配列として読めない・制約を満たさないステップがある（ONBOARDING_016・400）
     */
    public List<PresetStepResponse> read(String stepsJson) {
        JsonNode root = parse(stepsJson);
        if (!root.isArray()) {
            throw invalid(null);
        }
        List<PresetStepResponse> steps = new ArrayList<>();
        for (int i = 0; i < root.size(); i++) {
            CreateStepRequest step = toStep(root.get(i), i);
            steps.add(new PresetStepResponse(step.title(), step.description(), step.stepType(),
                    step.referenceUrl(), step.deadlineOffsetDays(), step.sortOrder()));
        }
        steps.sort(Comparator.comparing(PresetStepResponse::sortOrder));
        return steps;
    }

    private JsonNode parse(String stepsJson) {
        if (stepsJson == null) {
            throw invalid(null);
        }
        try {
            return objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(stepsJson);
        } catch (JsonProcessingException e) {
            throw invalid(e);
        }
    }

    private CreateStepRequest toStep(JsonNode node, int index) {
        if (!(node instanceof ObjectNode object)) {
            throw invalid(null);
        }
        if (!object.hasNonNull(SORT_ORDER)) {
            object.put(SORT_ORDER, index);
        }
        CreateStepRequest step;
        try {
            step = objectMapper.treeToValue(object, CreateStepRequest.class);
        } catch (JsonProcessingException e) {
            throw invalid(e);
        }
        if (!validator.validate(step).isEmpty()) {
            throw invalid(null);
        }
        return step;
    }

    private static BusinessException invalid(Throwable cause) {
        return cause == null
                ? new BusinessException(OnboardingErrorCode.ONBOARDING_016)
                : new BusinessException(OnboardingErrorCode.ONBOARDING_016, cause);
    }
}
