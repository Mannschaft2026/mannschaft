package com.mannschaft.app.auth.entity;

import com.mannschaft.app.common.EncryptionServiceHolder;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/** メール暗号列は平文フォールバックを行わず、復号異常を通知する。 */
@Converter
public class UserEmailConverter implements AttributeConverter<String, String> {
    @Override
    public String convertToDatabaseColumn(String value) {
        return EncryptionServiceHolder.getEncryptionService().encrypt(value);
    }

    @Override
    public String convertToEntityAttribute(String value) {
        return EncryptionServiceHolder.getEncryptionService().decrypt(value);
    }
}
