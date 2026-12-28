package com.mannschaft.app.forms.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.forms.FormFieldType;

/**
 * リクエストの項目の種類（文字列）の解釈。
 */
final class FormFieldTypes {

    private FormFieldTypes() {
    }

    /** 列挙に無い値は COMMON_001（400）。 */
    static FormFieldType parse(String value) {
        try {
            return FormFieldType.valueOf(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new BusinessException(CommonErrorCode.COMMON_001, e);
        }
    }
}
