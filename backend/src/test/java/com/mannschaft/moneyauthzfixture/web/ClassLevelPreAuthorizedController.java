package com.mannschaft.moneyauthzfixture.web;

import com.mannschaft.moneyauthzfixture.pay.EntryTargetService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** fixture: クラスに {@code @PreAuthorize} が付いた Controller → EP は局所の認可を持つ → 違反にしない。 */
@RestController
@PreAuthorize("isAuthenticated()")
@RequestMapping("/money-fixture/class-pre-authorized")
public class ClassLevelPreAuthorizedController {

    private final EntryTargetService target = new EntryTargetService();

    @GetMapping
    public long read(Long id) {
        return target.charge(id);
    }
}
