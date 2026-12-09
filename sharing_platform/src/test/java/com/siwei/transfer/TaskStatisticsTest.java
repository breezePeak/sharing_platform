package com.siwei.transfer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class TaskStatisticsTest {
    @Test void fillsPeriodsAndKeepsExactTotalsAndTypeBreakdown() {
        var dates = TaskStatistics.periods(LocalDate.parse("2026-11-30"), LocalDate.parse("2026-12-02"), "day");
        var stats = new TaskStatistics(dates, List.of(
                Map.of("bucket", "2026-11-30", "direction", "PUSH", "total", 4, "succeeded", 2, "failed", 1, "bytes", "9007199254740993"),
                Map.of("bucket", "2026-11-30", "direction", "PULL", "total", 2, "succeeded", 1, "failed", 1, "bytes", "1024")));
        assertThat(stats.summary).containsEntry("total", new BigDecimal("6"))
                .containsEntry("succeeded", new BigDecimal("3")).containsEntry("failed", new BigDecimal("2"))
                .containsEntry("bytes", new BigDecimal("9007199254742017"));
        assertThat(stats.byType.get("PULL").get("bytes")).isEqualByComparingTo("1024");
        assertThat(stats.trend).hasSize(3);
        assertThat(stats.trend.get(0).get("bytes")).isEqualTo(stats.summary.get("bytes"));
        assertThat(stats.trend.get(1)).containsEntry("bucket", "2026-12-01").containsEntry("total", BigDecimal.ZERO);
        assertThat(new TaskStatistics(dates, List.of()).summary.values()).allMatch(BigDecimal.ZERO::equals);
    }

    @Test void usesMondayAndMonthStartsAndBoundsTheNumberOfPeriods() {
        assertThat(TaskStatistics.periods(LocalDate.parse("2026-11-29"), LocalDate.parse("2026-12-01"), "week"))
                .containsExactly(LocalDate.parse("2026-11-23"), LocalDate.parse("2026-11-30"));
        assertThat(TaskStatistics.periods(LocalDate.parse("2026-11-29"), LocalDate.parse("2027-01-02"), "month"))
                .containsExactly(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-12-01"), LocalDate.parse("2027-01-01"));
        assertThat(TaskStatistics.periods(LocalDate.parse("2024-01-01"), LocalDate.parse("2024-12-31"), "day")).hasSize(366);
        assertThatThrownBy(() -> TaskStatistics.periods(LocalDate.parse("2024-01-01"), LocalDate.parse("2025-01-01"), "day"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("366");
        assertThatThrownBy(() -> TaskStatistics.periods(LocalDate.parse("2026-12-01"), LocalDate.parse("2026-11-01"), "day"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TaskStatistics.periods(LocalDate.now(), LocalDate.now(), "year"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("统计周期无效");
    }
}
