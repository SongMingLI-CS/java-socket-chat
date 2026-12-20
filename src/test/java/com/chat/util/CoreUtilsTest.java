package com.chat.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PasswordUtil} 与 {@link Validator} 的单元测试。
 *
 * <p>这两个类位于所有写入路径的最前端：口令哈希决定了「拖库后能否还原明文」，
 * 输入校验决定了「脏数据能否进入数据库」。因此它们必须有测试覆盖，
 * 且断言要具体（例如校验失败必须携带正确的 {@link ErrorCode}，
 * 而不是只断言「抛了异常」）。</p>
 *
 * @author java-socket-chat
 * @since 1.3.0
 */
class CoreUtilsTest {

    /* ==================== PasswordUtil ==================== */

    @Test
    @DisplayName("同一口令使用独立的盐，编码不会超出数据库字段")
    void hashUsesIndependentSalt() {
        String first = PasswordUtil.hash("fixture-one");
        assertTrue(first.length() <= 100);
        assertFalse(PasswordUtil.legacy(first));
        assertNotEquals(first, PasswordUtil.hash("fixture-one"));
        assertTrue(PasswordUtil.verify("fixture-one", first));
        assertFalse(PasswordUtil.verify("fixture-one", first.substring(1)));
    }

    @Test
    @DisplayName("哈希后不再包含明文口令")
    void hashDoesNotLeakPlaintext() {
        String plain = "MyC0mplexP@ss";
        assertFalse(PasswordUtil.hash(plain).contains(plain));
    }

    @Test
    @DisplayName("不同口令产生不同哈希")
    void differentPasswordsDifferentHashes() {
        assertNotEquals(PasswordUtil.hash("abc12345"), PasswordUtil.hash("abc12346"));
    }

    @Test
    @DisplayName("verify 在正确口令下返回 true，错误口令 / null 返回 false")
    void verifyBehaviour() {
        String hash = PasswordUtil.hash("correct-horse");
        assertTrue(PasswordUtil.verify("correct-horse", hash));
        assertFalse(PasswordUtil.verify("wrong-horse", hash));
        assertFalse(PasswordUtil.verify(null, hash));
        assertFalse(PasswordUtil.verify("correct-horse", null));
    }

    @Test
    @DisplayName("verify 对大小写不同的十六进制哈希同样认可")
    void verifyIsCaseInsensitive() {
        String hash = com.chat.db.SchemaMigrator.sha256("Abc12345").toUpperCase();
        assertTrue(PasswordUtil.verify("Abc12345", hash));
    }

    /* ==================== Validator：账号 ==================== */

    @Test
    @DisplayName("合法账号被接受并去除首尾空白")
    void acceptsValidQqId() {
        assertEquals("10001", Validator.requireQqId("  10001  "));
        assertEquals("user_1", Validator.requireQqId("user_1"));
    }

    @Test
    @DisplayName("非法账号被拒绝：空、超长、含特殊字符")
    void rejectsInvalidQqId() {
        ValidationException empty = assertThrows(ValidationException.class,
                () -> Validator.requireQqId("   "));
        assertEquals(ErrorCode.VALIDATION_FAILED, empty.getErrorCode());

        assertThrows(ValidationException.class, () -> Validator.requireQqId(null));
        assertThrows(ValidationException.class, () -> Validator.requireQqId("123456789012345678901"));
        assertThrows(ValidationException.class, () -> Validator.requireQqId("bad id"));
        assertThrows(ValidationException.class, () -> Validator.requireQqId("drop;table"));
    }

    /* ==================== Validator：口令 ==================== */

    @Test
    @DisplayName("口令长度不足时被拒绝，满足最小长度时通过")
    void enforcesPasswordLength() {
        // 默认最小长度为 6
        assertThrows(ValidationException.class, () -> Validator.requirePassword("12345"));
        assertEquals("123456", Validator.requirePassword("123456"));
        assertThrows(ValidationException.class, () -> Validator.requirePassword(""));
        assertThrows(ValidationException.class, () -> Validator.requirePassword(null));
    }

    @Test
    @DisplayName("超长口令被拒绝，避免绕过哈希成本或撑爆列宽")
    void rejectsTooLongPassword() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 65; i++) {
            sb.append('a');
        }
        assertThrows(ValidationException.class, () -> Validator.requirePassword(sb.toString()));
    }

    /* ==================== Validator：消息正文 ==================== */

    @Test
    @DisplayName("消息正文会剔除控制字符但保留换行与制表符")
    void cleansMessageContent() {
        String cleaned = Validator.requireMessageContent("hello\u0000world\u0007\nsecond\tline");
        assertEquals("helloworld\nsecond\tline", cleaned);
    }

    @Test
    @DisplayName("纯空白或纯控制字符的消息被拒绝")
    void rejectsBlankMessage() {
        assertThrows(ValidationException.class, () -> Validator.requireMessageContent("   "));
        assertThrows(ValidationException.class, () -> Validator.requireMessageContent("\u0000\u0001"));
        assertThrows(ValidationException.class, () -> Validator.requireMessageContent(null));
    }

    @Test
    @DisplayName("超过长度上限的消息被拒绝")
    void rejectsOverlongMessage() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Validator.MAX_CONTENT_LENGTH + 1; i++) {
            sb.append('x');
        }
        assertThrows(ValidationException.class, () -> Validator.requireMessageContent(sb.toString()));
    }

    /* ==================== Validator：长度与收敛 ==================== */

    @Test
    @DisplayName("requireMaxLength 仅在超长时报错")
    void requireMaxLengthBehaviour() {
        assertEquals("abc", Validator.requireMaxLength("abc", 3, "字段"));
        assertThrows(ValidationException.class, () -> Validator.requireMaxLength("abcd", 3, "字段"));
        // null 视为「未提供」，直接放过
        assertEquals(null, Validator.requireMaxLength(null, 3, "字段"));
    }

    @Test
    @DisplayName("clamp 把数值收敛到区间内")
    void clampBehaviour() {
        assertEquals(1, Validator.clamp(0, 1, 10, "x"));
        assertEquals(10, Validator.clamp(99, 1, 10, "x"));
        assertEquals(5, Validator.clamp(5, 1, 10, "x"));
    }

    @Test
    @DisplayName("clientMsgId 超长被拒绝，合法值原样返回")
    void clientMsgIdBehaviour() {
        assertEquals("abc", Validator.checkClientMsgId("abc"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Validator.MAX_CLIENT_MSG_ID_LENGTH + 1; i++) {
            sb.append('a');
        }
        assertThrows(ValidationException.class, () -> Validator.checkClientMsgId(sb.toString()));
    }

    @Test
    void profileTextRejectsEmptyAndUnsafeValuesWithoutBreakingEmoji() {
        assertEquals("骑行 🚴‍♀️", Validator.singleLine("  骑行 🚴‍♀️ ", 12, "昵称", true));
        org.junit.jupiter.api.Assertions.assertNull(Validator.singleLine(null, 50, "签名", false));
        assertEquals("", Validator.singleLine("\u3000\u200b", 50, "签名", false));
        for (String text : new String[]{"\u3000\u00a0", "\u200d", "a\nb", "\u001b", "a\u202eb", "\ud800", "x".repeat(51)}) {
            assertThrows(ValidationException.class, () -> Validator.singleLine(text, 50, "昵称", true));
        }
    }

    @Test
    void registrationPolicyDoesNotChangeAnExistingPassword() {
        assertEquals("  old ", Validator.loginPassword("  old "));
        assertEquals("abc", Validator.loginPassword("abc"));
        assertEquals(" hi there ", Validator.requirePassword(" hi there "));
        for (String text : new String[]{"      ", "\u3000".repeat(8), "a\nhello", "\udc00hello"}) {
            assertThrows(ValidationException.class, () -> Validator.requirePassword(text));
        }
        assertThrows(ValidationException.class, () -> Validator.loginPassword("x".repeat(65)));
    }
}
