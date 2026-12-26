package com.mannschaft.app.effortrecord.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.i18n.WithdrawnAuthorLabel;
import com.mannschaft.app.effortrecord.dto.EffortSharedRecord;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class EffortSharedRecordAssemblerTest {
    @Test
    void 退会者の共有は六言語で匿名化し本文を保つ() {
        var messages = new ResourceBundleMessageSource();
        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        var names = mock(NameResolverService.class);
        var assembler = new EffortSharedRecordAssembler(mock(EffortShareProjector.class), names,
                new WithdrawnAuthorLabel(messages));
        var field = new EffortSharedRecord.Field("body", "本文", null, null, null, "内容", "内容");
        var projection = new EffortShareProjector.Projection("Asia/Tokyo", "共有", 1, List.of(field));
        var authors = new EffortSharedRecordAssembler.Authors(Map.of(42L, "旧名"), Map.of(42L, "旧画像"));
        try {
            Map.of("ja", "名無しさん", "en", "Anonymous", "de", "Anonym", "es", "Anónimo",
                    "ko", "익명", "zh", "匿名用户").forEach((language, label) -> {
                LocaleContextHolder.setLocale(Locale.forLanguageTag(language));
                for (boolean purged : List.of(true, false)) {
                    var visibleAuthors = purged ? authors : new EffortSharedRecordAssembler.Authors(Map.of(), Map.of());
                    var result = assembler.build(UUID.randomUUID(), 1, 1L, 42L, LocalDate.now(), UUID.randomUUID(),
                            projection, Instant.EPOCH, Instant.EPOCH, visibleAuthors, purged);
                    assertThat(result.author().displayName()).isEqualTo(label);
                    assertThat(result.author().userId()).isNull();
                    assertThat(result.author().avatarUrl()).isNull();
                    assertThat(result.fields()).containsExactly(field);
                }
            });
        } finally {
            LocaleContextHolder.resetLocaleContext();
        }
        verifyNoInteractions(names);
    }
}
