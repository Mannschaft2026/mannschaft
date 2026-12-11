package com.mannschaft.app.member.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/** 在籍中の本人が変更できる項目だけを受け取る。 */
@Getter
@Setter
public class SelfEditMemberProfileRequest {
    @Size(max = 500)
    private String bio;
    private String customFieldValues;

    @JsonAnySetter
    public void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("Unknown self-edit field: " + name);
    }
}
