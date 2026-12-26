package com.mannschaft.app.common.i18n;

import lombok.RequiredArgsConstructor;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;

/** 共有記録の退会した作者に表示する、閲覧者の言語に応じた名前。 */
@Component
@RequiredArgsConstructor
public class WithdrawnAuthorLabel {
    private final MessageSource messageSource;

    public String get() {
        return messageSource.getMessage("sharedAuthor.withdrawn", null, LocaleContextHolder.getLocale());
    }
}
