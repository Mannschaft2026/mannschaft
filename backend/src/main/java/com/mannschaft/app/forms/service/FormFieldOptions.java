package com.mannschaft.app.forms.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.forms.FormErrorCode;
import com.mannschaft.app.forms.FormFieldType;

import java.util.HashSet;
import java.util.Set;

/**
 * フォーム項目の選択肢定義（{@code optionsJson}）の解釈と検査。
 */
final class FormFieldOptions {

    /** 末尾まで読む（{@code ["A"] x} を受け付けない）。 */
    private static final ObjectReader READER =
            new ObjectMapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private FormFieldOptions() {
    }

    /**
     * 保存する値にする。空・空白だけは null。JSON として解釈できなければ FORM_023。
     * 中身の妥当性は問わない（下書きの途中保存を許す）。
     */
    static String normalize(String optionsJson) {
        if (optionsJson == null || optionsJson.isBlank()) {
            return null;
        }
        parse(optionsJson);
        return optionsJson;
    }

    /**
     * 公開できる定義かを検査する。選択式の項目は、空白でない文字列だけの配列で、1件以上あり、
     * 前後の空白を除いて重複しないこと。満たさなければ FORM_023。
     */
    static void checkPublishable(FormFieldType type, String optionsJson) {
        if (type != FormFieldType.SELECT && type != FormFieldType.RADIO && type != FormFieldType.MULTI_SELECT) {
            return;
        }
        JsonNode options = optionsJson == null || optionsJson.isBlank() ? null : parse(optionsJson);
        if (options == null || !options.isArray() || options.isEmpty()) {
            throw new BusinessException(FormErrorCode.INVALID_FIELD_OPTIONS);
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode option : options) {
            if (!option.isTextual() || option.textValue().isBlank() || !seen.add(option.textValue().strip())) {
                throw new BusinessException(FormErrorCode.INVALID_FIELD_OPTIONS);
            }
        }
    }

    private static JsonNode parse(String optionsJson) {
        try {
            return READER.readTree(optionsJson);
        } catch (JsonProcessingException e) {
            throw new BusinessException(FormErrorCode.INVALID_FIELD_OPTIONS, e);
        }
    }
}
