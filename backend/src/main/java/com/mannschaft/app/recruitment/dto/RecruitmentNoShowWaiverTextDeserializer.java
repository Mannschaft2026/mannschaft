package com.mannschaft.app.recruitment.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;

import java.io.IOException;

/** 免除の文字列項目は、数字だけで構成されていても JSON 文字列として渡す。 */
public class RecruitmentNoShowWaiverTextDeserializer extends StdDeserializer<String> {

    public RecruitmentNoShowWaiverTextDeserializer() {
        super(String.class);
    }

    @Override
    public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return context.reportInputMismatch(String.class, "Waiver text must be a JSON string");
        }
        return parser.getText();
    }
}
