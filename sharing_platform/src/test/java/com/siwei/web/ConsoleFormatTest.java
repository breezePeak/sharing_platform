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
        assertThat(ui.time(Instant.parse("2026-11-23T05:10:09Z"))).isEqualTo("2026-11-23 05:10:09 UTC");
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
}
