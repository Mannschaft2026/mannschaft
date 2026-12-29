package com.mannschaft.moneyauthzfixture.web;

import com.mannschaft.moneyauthzfixture.pay.EntryTargetService;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * fixture: helper の帰属（陣立て書 §2.4・AC-6(d)）。
 *
 * <ul>
 *   <li>{@link #load} は 2 つの EP が共有する helper。EP ごとに 1 組と数え、認可のある EP は合格、無い EP だけが違反</li>
 *   <li>{@link #convert} はメソッド参照（{@code this::convert}）でだけ使われる helper。逆に辿るときに参照も辿るので、
 *       参照する EP に帰属する</li>
 * </ul>
 * 違反の行は EP の署名をキーにし、helper の名前はキーに出さない。
 */
@RestController
@RequestMapping("/money-fixture/shared-helper")
public class SharedHelperController {

    private final EntryTargetService target = new EntryTargetService();

    /** 共有 helper を呼ぶ・{@code @PreAuthorize} あり → 違反にしない。 */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/authorized")
    public long authorizedLoad(Long id) {
        return load(id);
    }

    /** 共有 helper を呼ぶ・局所の認可なし → β1 違反。 */
    @GetMapping("/open")
    public long openLoad(Long id) {
        return load(id);
    }

    /** helper へのメソッド参照・局所の認可なし → β1 違反。 */
    @GetMapping("/open-ref")
    public List<Long> openConvert(List<Long> ids) {
        return ids.stream().map(this::convert).toList();
    }

    /** helper へのメソッド参照・{@code @PreAuthorize} あり → 違反にしない。 */
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/authorized-ref")
    public List<Long> authorizedConvert(List<Long> ids) {
        return ids.stream().map(this::convert).toList();
    }

    private long load(Long id) {
        return target.fee(id);
    }

    private Long convert(Long id) {
        return target.fee(id);
    }
}
