package com.mannschaft.app.recruitment.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;

import java.io.IOException;

/** 免除対象IDは JSON の整数のみ受け付け、端数の切り捨てや文字列からの型変換は行わない。 */
public class RecruitmentNoShowWaiverIdDeserializer extends StdDeserializer<Long> {

    public RecruitmentNoShowWaiverIdDeserializer() {
        super(Long.class);
    }

    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
            return context.reportInputMismatch(Long.class, "A NO_SHOW record ID must be a JSON integer");
        }
        return parser.getLongValue();
    }
}
