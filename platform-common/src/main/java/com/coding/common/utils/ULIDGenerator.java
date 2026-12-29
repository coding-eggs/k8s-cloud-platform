package com.coding.common.utils;

import java.security.SecureRandom;
import java.time.Instant;

/** 生成 ULID 标识并处理其字节表示。 */
public class ULIDGenerator {

    private static final SecureRandom random = new SecureRandom();

    /** 生成 ULID 格式的标识。 */
    public static String generateULID () {
        long timestamp = Instant.now().toEpochMilli();
        byte [] randomBytes = new byte[10];
        random.nextBytes(randomBytes);
        long ulid = (timestamp << 16) | byteArrayToLong(randomBytes);
        return Long.toHexString(ulid);
    }

    private static long byteArrayToLong (byte [] bytes) {
        long result = 0;
        for (byte aByte : bytes) {
            result = (result << 8) | (aByte & 0xFF);
        }
        return result;
    }


    /**
     * 在标准输出中打印一个由 {@link #generateULID()} 生成的十六进制标识。
     *
     * @param args 命令行参数，当前不读取
     */
    public static void main(String[] args) {
        System.out.println(generateULID());
    }

}
