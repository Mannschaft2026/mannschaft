package com.mannschaft.app.workflow.service;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorResponse;

import java.io.IOException;
import java.util.List;

/**
 * 申請の入力値（{@code field_values}。MySQL の JSON 列）が保存できる JSON かの検査（CMP-261226-0021）。
 */
final class WorkflowFieldValues {

    /** MySQL の JSON 列が受け付ける入れ子の深さの上限。 */
    private static final int MAX_DEPTH = 100;

    private static final JsonFactory JSON = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(MAX_DEPTH).build()).build();

    private WorkflowFieldValues() {
    }

    /**
     * 未指定（null）と正しい JSON だけを通す。
     *
     * @throws BusinessException COMMON_001（fieldErrors の項目は {@code fieldValues}）
     */
    static void requireValidJson(String fieldValues) {
        if (fieldValues != null && !isSingleJsonValue(fieldValues)) {
            throw new BusinessException(CommonErrorCode.COMMON_001, List.of(ErrorResponse.FieldError.ofKey(
                    "fieldValues", "validation.workflow.field_values_invalid", "入力値はJSON形式で指定してください")));
        }
    }

    private static boolean isSingleJsonValue(String text) {
        int depth = 0;
        int rootValues = 0;
        try (JsonParser parser = JSON.createParser(text)) {
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token.isStructEnd()) {
                    depth--;
                    continue;
                }
                if (depth == 0) {
                    rootValues++;
                }
                if (token.isStructStart()) {
                    depth++;
                } else if (token.isNumeric() && Double.isInfinite(parser.getDoubleValue())) {
                    return false; // MySQL は倍精度に収まらない数を拒む
                }
            }
        } catch (IOException e) {
            return false; // JSON として読めない入力。呼び出し側が 400 で返す
        }
        return rootValues == 1;
    }
}
