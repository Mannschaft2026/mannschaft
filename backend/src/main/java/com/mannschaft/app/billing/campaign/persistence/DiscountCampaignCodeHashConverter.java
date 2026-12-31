package com.mannschaft.app.billing.campaign.persistence;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import java.nio.charset.StandardCharsets;

/** 16進の照合値をバイト列として保存し、照合順序に依存しない等値検索を行う。 */
@Converter
public class DiscountCampaignCodeHashConverter implements AttributeConverter<String, byte[]> {
    @Override
    public byte[] convertToDatabaseColumn(String value) {
        if (value == null) return null;
        if (!value.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("不正なコード照合値です");
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    @Override
    public String convertToEntityAttribute(byte[] value) {
        if (value == null) return null;
        String decoded = new String(value, StandardCharsets.US_ASCII);
        if (!decoded.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("不正なコード照合値です");
        return decoded;
    }
}
