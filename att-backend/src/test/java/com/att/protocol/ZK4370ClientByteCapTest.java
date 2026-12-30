package com.att.protocol;

import com.att.util.PullLimits;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-9：4370 批量读累计字节上限（此前 30s 内无限 baos.write 可撑爆堆）。
 */
class ZK4370ClientByteCapTest {

    @Test
    @DisplayName("D-9 累计字节达到上限允许，超出即中止")
    void bulkReadByteCap() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] chunk = "12345".getBytes(StandardCharsets.US_ASCII);
        ZK4370Client.appendCapped(baos, chunk, 10, "批量读");
        ZK4370Client.appendCapped(baos, chunk, 10, "批量读");
        assertEquals(10, baos.size());

        IOException ex = assertThrows(IOException.class,
            () -> ZK4370Client.appendCapped(baos, chunk, 10, "批量读"));
        assertTrue(ex.getMessage().contains("字节上限"), ex.getMessage());
        assertEquals(10, baos.size(), "超限的字节不得写入");
    }

    @Test
    @DisplayName("D-9 Options 默认上限为 16MB 且禁止非正值")
    void optionDefault() {
        assertEquals(PullLimits.MAX_BULK_READ_BYTES, new ZK4370Client.Options().maxBulkBytes);
        assertTrue(new ZK4370Client.Options().maxBulkBytes > 0);
    }
}
