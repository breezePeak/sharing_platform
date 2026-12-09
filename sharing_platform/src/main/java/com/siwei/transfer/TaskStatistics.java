package com.siwei.transfer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.time.DayOfWeek;
import java.util.*;

/** Task creation cohorts, with exact business bytes rather than network traffic. */
public final class TaskStatistics {
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final List<String> METRICS = List.of("total", "succeeded", "failed", "bytes");
    public final Map<String, BigDecimal> summary = zero();
    public final Map<String, Map<String, BigDecimal>> byType = new LinkedHashMap<>();
    public final List<Map<String, Object>> trend;

    public TaskStatistics(List<LocalDate> periods, List<Map<String, Object>> rows) {
        byType.put("PUSH", zero());
        byType.put("PULL", zero());
        Map<String, Map<String, Object>> buckets = new LinkedHashMap<>();
        for (LocalDate date : periods) {
            Map<String, Object> point = new LinkedHashMap<>(zero());
            point.put("bucket", date.toString());
            buckets.put(date.toString(), point);
        }
        for (var row : rows) {
            var point = buckets.get(row.get("bucket").toString());
            var type = byType.get(row.get("direction").toString());
            for (String metric : METRICS) {
                BigDecimal value = new BigDecimal(row.get(metric).toString());
                summary.merge(metric, value, BigDecimal::add);
                type.merge(metric, value, BigDecimal::add);
                point.put(metric, ((BigDecimal) point.get(metric)).add(value));
            }
        }
        trend = new ArrayList<>(buckets.values());
    }

    public static List<LocalDate> periods(LocalDate since, LocalDate until, String period) {
        if (!Set.of("day", "week", "month").contains(period))
            throw new IllegalArgumentException("统计周期无效，请选择日、周或月。");
        if (since.isAfter(until) || since.getYear() < 1 || until.getYear() > 9999)
            throw new IllegalArgumentException("日期范围无效，请检查起始与截止日期。");
        LocalDate date = period.equals("week") ? since.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                : period.equals("month") ? since.withDayOfMonth(1) : since;
        List<LocalDate> dates = new ArrayList<>();
        while (!date.isAfter(until)) {
            if (dates.size() == 366)
                throw new IllegalArgumentException("最多展示 366 个统计周期，请缩短日期范围或选择周、月周期。");
            dates.add(date);
            date = period.equals("month") ? date.plusMonths(1) : date.plusDays(period.equals("week") ? 7 : 1);
        }
        return dates;
    }

    private static Map<String, BigDecimal> zero() {
        Map<String, BigDecimal> result = new LinkedHashMap<>();
        for (String metric : METRICS) result.put(metric, BigDecimal.ZERO);
        return result;
    }
}
