package com.mannschaft.app.postal.event;

import com.mannschaft.app.common.event.BaseEvent;

/**
 * 郵便番号→地方公共団体コードのマスタ（postal_code_regions）の取り込みがコミットされたことを通知する
 * （CMP-261216-1824）。auth が受けて利用者の地域コードを再計算する。
 */
public class PostalCodeRegionImportedEvent extends BaseEvent {
}
