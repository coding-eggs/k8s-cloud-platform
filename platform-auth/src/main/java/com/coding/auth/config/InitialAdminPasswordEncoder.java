package com.coding.auth.config;

import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** The installer issues a random 256-bit credential. DAO login replaces its digest with BCrypt. */
final class InitialAdminPasswordEncoder implements PasswordEncoder {
    private static final String PREFIX = "{install-token}";
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");
    private final PasswordEncoder delegate;

    InitialAdminPasswordEncoder(PasswordEncoder delegate) {
        this.delegate = delegate;
    }

    /** 将口令编码为持久化表示。 */
    @Override
    public String encode(CharSequence rawPassword) {
        return delegate.encode(rawPassword);
    }

    /** 按已存口令的标记区分常规编码与初始管理员凭据，分别执行匹配。 */
    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
        if (encodedPassword == null || !encodedPassword.startsWith(PREFIX)) {
            return delegate.matches(rawPassword, encodedPassword);
        }
        // 安装凭据和去掉前缀的摘要都必须匹配 64 位小写十六进制格式。
        String digest = encodedPassword.substring(PREFIX.length());
        if (rawPassword == null || !TOKEN.matcher(rawPassword).matches() || !TOKEN.matcher(digest).matches()) {
            return false;
        }
        try {
            byte[] actual = MessageDigest.getInstance("SHA-256")
                    .digest(rawPassword.toString().getBytes(StandardCharsets.US_ASCII));
            return MessageDigest.isEqual(actual, HexFormat.of().parseHex(digest));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 判断已存凭据是否需要重新编码。 */
    @Override
    public boolean upgradeEncoding(String encodedPassword) {
        return encodedPassword != null && encodedPassword.startsWith(PREFIX);
    }
}
