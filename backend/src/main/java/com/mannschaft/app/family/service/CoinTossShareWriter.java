package com.mannschaft.app.family.service;

import com.mannschaft.app.family.repository.CoinTossResultRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * コイントス結果の「共有済み」の印だけを書く部品（CMP-261224-0933）。
 *
 * <p>チャットへの投稿（別ドメインの TX）と混ざらないよう、印の更新を自ドメインの短い TX に閉じる。
 * 段取りは {@link CoinTossShareFacade} が持つ。</p>
 */
@Component
@RequiredArgsConstructor
public class CoinTossShareWriter {

    private final CoinTossResultRepository coinTossResultRepository;

    /**
     * 未共有の行だけを共有済みにする。同時に来た要求のうち1つだけが成功する。
     *
     * @return この呼び出しが共有済みにしたら true。既に共有済みなら false
     */
    @Transactional
    public boolean claim(Long id) {
        return coinTossResultRepository.markSharedIfUnshared(id) == 1;
    }

    /** 投稿できなかった共有の印を戻し、もう一度共有できるようにする。 */
    @Transactional
    public void release(Long id) {
        coinTossResultRepository.markUnshared(id);
    }
}
