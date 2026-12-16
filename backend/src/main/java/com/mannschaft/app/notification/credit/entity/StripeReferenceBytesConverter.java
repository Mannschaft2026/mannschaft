package com.mannschaft.app.notification.credit.entity;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import java.nio.charset.StandardCharsets;

/** Stripe の参照を、データベースの照合順序に依存せず完全一致で保存する。 */
@Converter
public class StripeReferenceBytesConverter implements AttributeConverter<String, byte[]> {

    @Override
    public byte[] convertToDatabaseColumn(String reference) {
        if (reference == null) {
            return null;
        }
        if (!StandardCharsets.US_ASCII.newEncoder().canEncode(reference)) {
            throw new IllegalArgumentException("Stripe の参照は ASCII である必要があります");
        }
        return reference.getBytes(StandardCharsets.US_ASCII);
    }

    @Override
    public String convertToEntityAttribute(byte[] reference) {
        return reference == null ? null : new String(reference, StandardCharsets.US_ASCII);
    }
}
