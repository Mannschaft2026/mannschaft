package com.mannschaft.app.mail.outbox;

/**
 * 管理画面に出す宛先メールアドレスのマスク（CMP-261230-1648）。
 *
 * <p>ローカル部の先頭最大2文字＋{@code ***@}＋ドメイン。null・空・空白だけは {@code null}、
 * {@code @} を含まない値は形式が読めないため {@code ***} にする。</p>
 */
public final class EmailAddressMasker {

    private static final String MASK = "***";
    private static final int VISIBLE_LOCAL_CHARS = 2;

    private EmailAddressMasker() {
    }

    public static String mask(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        int at = address.lastIndexOf('@');
        if (at < 0) {
            return MASK;
        }
        String local = address.substring(0, at);
        int visible = Math.min(VISIBLE_LOCAL_CHARS, local.codePointCount(0, local.length()));
        return local.substring(0, local.offsetByCodePoints(0, visible)) + MASK + address.substring(at);
    }
}
