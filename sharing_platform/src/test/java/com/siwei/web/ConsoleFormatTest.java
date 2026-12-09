package com.siwei.web;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ConsoleFormatTest {
    private final ConsoleFormat ui = ConsoleFormat.INSTANCE;

    @Test
    void formatsBytesWithoutLosingLargeIntegerPrecision() {
        assertThat(ui.bytes(0)).isEqualTo("0 B");
        assertThat(ui.bytes(1024)).isEqualTo("1 KB");
        assertThat(ui.bytes(1536)).isEqualTo("1.5 KB");
        assertThat(ui.bytes(1048576)).isEqualTo("1 MB");
        assertThat(ui.bytes(9007199254740993L)).isEqualTo("8 PB");
        assertThat(ui.exactBytes(new BigInteger("9007199254740993"))).isEqualTo("9007199254740993");
        assertThat(ui.capacity("UNKNOWN")).isEqualTo("未知");
        assertThat(ui.capacity("BYTES:2048")).isEqualTo("2 KB");
    }

    @Test
    void translatesStatusesMetricsAndNavigationPaths() {
        assertThat(ui.taskStatus("WAITING_ACCEPTANCE")).isEqualTo("待平台验收");
        assertThat(ui.taskStatus("RECONCILING")).isEqualTo("发布待核对");
        assertThat(ui.taskDisplay("目标核验中")).isEqualTo("目标核验中");
        assertThat(ui.taskDisplay("SUCCEEDED")).isEqualTo("已完成");
        assertThat(ui.probeMetric(true, "", "READ")).isEqualTo("通过");
        assertThat(ui.probeMetric(false, "READ: SFTP_STATUS_3", "READ")).isEqualTo("未通过");
        assertThat(ui.probeMetric(false, "READ: NOT_TESTED_SPECIFY_TEST_OBJECT", "READ")).isEqualTo("未检测");
        assertThat(ui.time(Instant.parse("2026-11-23T05:10:09Z"))).isEqualTo("2026-11-23 13:10:09 北京时间");
        assertThat(ui.time(java.sql.Timestamp.from(Instant.parse("2026-11-30T16:00:00Z"))))
                .isEqualTo("2026-12-01 00:00:00 北京时间");
        assertThat(ui.time(null)).isEqualTo("-");
        assertThat(ui.duration(135)).isEqualTo("2 分 15 秒");
        assertThat(ui.join(List.of("alpha", "beta"))).isEqualTo("alpha, beta");
        assertThat(ui.navActive("/services", "services")).isTrue();
        assertThat(ui.navActive("/tasks/123", "tasks")).isTrue();
        assertThat(ui.navActive("/config/endpoints/new", "endpoints")).isTrue();
        for (String path : List.of("/config/routes", "/config/listeners/1/runs", "/config/push/callbacks/edit",
                "/config/push/routes/new", "/config/pull/directories/1", "/config/routes/pull-sources/new"))
            assertThat(ui.navActive(path, "routes")).isTrue();
        assertThat(ui.navActive("/config/endpoints", "routes")).isFalse();
        assertThat(ui.navActive("/tasks", "services")).isFalse();
    }

    @Test
    void translatesListenerScanErrorsToReadableChinese() {
        assertThat(ui.listenerError(null)).isNull();
        assertThat(ui.listenerError("LISTENER_SCOPE_REVIEW_REQUIRED"))
                .isEqualTo("来源规则或连接读取根已被修改，与监听保存的配置不一致，需人工确认后重新保存监听配置。");
        assertThat(ui.listenerError("SCAN_IO")).isEqualTo("连接 FTP/SFTP 失败或网络中断，本轮扫描未完成。");
        assertThat(ui.listenerError("SOURCE_MISSING")).isEqualTo("源路径在服务器上不存在，可能已被删除或改名。");
        assertThat(ui.listenerError("HASH_SOURCE_REQUIRES_DIRECTORY")).isEqualTo("哈希校验需要监听目录，请将来源路径改为目录。");
        assertThat(ui.listenerError("SCAN_SUPERSEDED")).isEqualTo("扫描进行中监听配置被修改，本轮作废，下一轮按新配置执行。");
        assertThat(ui.listenerError("SOME_FUTURE_CODE")).isEqualTo("SOME_FUTURE_CODE");
    }
}
