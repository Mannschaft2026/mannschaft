package com.mannschaft.app.chat.dto;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159: チャンネルメンバー追加の user_ids に null を含む入力を入力エラーで拒否すること
 * （コントローラは {@code @Valid} で検証するため、DTO の制約で固定する）。
 *
 * <p>null が通ると在籍確認をすり抜けて NOT NULL 違反（500）になる。</p>
 */
@DisplayName("AddMemberRequest の入力検証（CMP-261124-0159）")
class AddMemberRequestValidationTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    @Test
    @DisplayName("user_ids に null を含むと制約違反になる")
    void nullを含むと拒否する() {
        Set<ConstraintViolation<AddMemberRequest>> violations =
                validator.validate(new AddMemberRequest(Arrays.asList(200L, null)));

        assertThat(violations).isNotEmpty();
        assertThat(violations).allSatisfy(v -> assertThat(v.getPropertyPath().toString()).startsWith("userIds"));
    }

    @Test
    @DisplayName("null を含まない user_ids は通る")
    void nullを含まなければ通す() {
        assertThat(validator.validate(new AddMemberRequest(List.of(200L, 300L)))).isEmpty();
    }

    @Test
    @DisplayName("空の user_ids は従来どおり拒否する")
    void 空は拒否する() {
        assertThat(validator.validate(new AddMemberRequest(List.of()))).isNotEmpty();
    }
}
