package com.siwei.web;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.stream.Collectors;

/** 无状态页面展示格式化器，用于把后端状态码、大字节数和时间戳转换为可读文本。 */
public final class ConsoleFormat {
    public static final ConsoleFormat INSTANCE = new ConsoleFormat();
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final String[] UNITS = {"B", "KB", "MB", "GB", "TB", "PB", "EB"};
    private static final BigDecimal STEP = BigDecimal.valueOf(1024);

    private ConsoleFormat() {}

    public String bytes(Object value) {
        if (value == null) return "-";
        BigDecimal number;
        try {
            number = new BigDecimal(value.toString().trim());
        } catch (NumberFormatException ignored) {
            return value.toString();
        }
        if (number.signum() < 0) return value.toString();
        int index = 0;
        while (number.compareTo(STEP) >= 0 && index < UNITS.length - 1) {
            number = number.divide(STEP, 4, RoundingMode.HALF_UP);
            index++;
        }
        if (index == 0) return number.setScale(0, RoundingMode.DOWN).toPlainString() + " B";
        int scale = number.compareTo(BigDecimal.TEN) < 0 ? 2 : (number.compareTo(BigDecimal.valueOf(100)) < 0 ? 1 : 0);
        return number.setScale(scale, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " " + UNITS[index];
    }

    public String exactBytes(Object value) {
        return value == null ? "0" : value.toString();
    }

    public String capacity(String value) {
        if (value == null || value.isBlank() || "UNKNOWN".equals(value)) return "未知";
        if (value.startsWith("BYTES:")) return bytes(value.substring("BYTES:".length()));
        return value;
    }

    public String time(Object value) {
        if (value == null) return "-";
        Instant instant = toInstant(value);
        return instant == null ? value.toString() : TIME_FORMAT.format(instant) + " UTC";
    }

    public String duration(Object secondsObj) {
        if (secondsObj == null) return "-";
        long seconds;
        try {
            seconds = Math.round(Double.parseDouble(secondsObj.toString()));
        } catch (NumberFormatException ignored) {
            return secondsObj.toString();
        }
        if (seconds < 0) seconds = 0;
        if (seconds < 60) return seconds + " 秒";
        long mins = seconds / 60;
        long rem = seconds % 60;
        if (mins < 60) return rem == 0 ? mins + " 分" : mins + " 分 " + rem + " 秒";
        long hours = mins / 60;
        long remMins = mins % 60;
        return hours + " 小时 " + remMins + " 分";
    }

    public String shortId(Object value) {
        if (value == null) return "-";
        String s = value.toString();
        return s.length() > 8 ? s.substring(0, 8) : s;
    }

    public String join(Object value) {
        if (value == null) return "-";
        if (value instanceof Collection<?>) {
            Collection<?> items = (Collection<?>) value;
            if (items.isEmpty()) return "-";
            return items.stream().map(String::valueOf).collect(Collectors.joining(", "));
        }
        String s = value.toString().trim();
        return s.isEmpty() ? "-" : s;
    }

    public String direction(String value) {
        if ("PUSH".equals(value)) return "推送";
        if ("PULL".equals(value)) return "拉取";
        return value == null ? "-" : value;
    }

    public String trigger(String value) {
        if (value == null) return "-";
        switch (value) {
            case "API": return "接口触发";
            case "SCHEDULE": return "定时监听";
            case "MANUAL": return "手动触发";
            case "XML": return "XML 调度";
            default: return value;
        }
    }

    public String taskStatus(String value) {
        if (value == null) return "-";
        switch (value) {
            case "QUEUED": return "排队中";
            case "RUNNING": return "执行中";
            case "WAITING_FEEDBACK": return "等待反馈";
            case "RECONCILING": return "发布待核对";
            case "WAITING_SOURCE": return "等待源就绪";
            case "WAITING_ACCEPTANCE": return "待平台验收";
            case "SUCCEEDED": return "已完成";
            case "FAILED": return "执行失败";
            case "REJECTED": return "已拒绝";
            case "NO_NEW_DATA": return "无新增数据";
            default: return value;
        }
    }

    public String taskDisplay(String display) {
        if (display == null || display.isBlank()) return "-";
        return taskStatus(display);
    }

    public String phase(String value) {
        if (value == null) return "-";
        switch (value) {
            case "QUEUED": return "排队等待";
            case "PRECHECK":
            case "PRECHECKING": return "预检查";
            case "SCANNING": return "扫描源端";
            case "TRANSFERRING":
            case "UPLOADING":
            case "DOWNLOADING": return "数据传输";
            case "VERIFYING": return "完整性核验";
            case "PUBLISHING": return "发布成果";
            case "NOTIFYING": return "回调通知";
            case "WAITING_FEEDBACK": return "等待中心确认";
            case "PRECHECK_ACKED": return "预检已确认";
            case "WAITING_SOURCE": return "等待源就绪";
            case "WAITING_ACCEPTANCE": return "待业务验收";
            case "COMPLETE":
            case "COMPLETED": return "流程闭环";
            case "FAILED": return "异常终止";
            case "REJECTED": return "已拒绝";
            case "NO_NEW_DATA": return "无新数据";
            default: return value;
        }
    }

    public String acceptance(String value) {
        if (value == null) return "未开始";
        switch (value) {
            case "NOT_STARTED": return "未开始";
            case "PENDING":
            case "WAITING":
            case "WAITING_ACCEPTANCE": return "待验收";
            case "ACCEPTED": return "验收通过";
            case "REJECTED": return "验收拒绝";
            case "NOT_APPLICABLE": return "无需验收";
            default: return value;
        }
    }

    public String probeStatus(String value) {
        if (value == null) return "未检测";
        switch (value) {
            case "RUNNING": return "检测中";
            case "COMPLETED": return "检测完成";
            case "FAILED": return "检测失败";
            case "TIMED_OUT": return "检测超时";
            case "INTERRUPTED": return "检测中断";
            case "BUSY": return "检测繁忙";
            default: return value;
        }
    }

    public String probeMetric(Object passedObj, Object detailsObj, String stage) {
        if (Boolean.TRUE.equals(passedObj)) return "通过";
        String details = detailsObj == null ? "" : detailsObj.toString();
        String prefix = stage + ": ";
        boolean tested = details.lines().anyMatch(line -> line.startsWith(prefix) && !line.startsWith(prefix + "NOT_TESTED"));
        return tested ? "未通过" : "未检测";
    }

    public String listenerRunStatus(String value) {
        if (value == null) return "尚未扫描";
        switch (value) {
            case "SCANNING": return "扫描中";
            case "SUCCEEDED": return "扫描完成";
            case "BASELINED": return "基线已登记";
            case "FAILED": return "扫描失败";
            case "INTERRUPTED": return "扫描中断";
            default: return value;
        }
    }

    public String unitType(String value) {
        if ("FILE".equals(value)) return "单文件";
        if ("PACKAGE_DIR".equals(value)) return "目录产品包";
        return value == null ? "-" : value;
    }

    public String validation(String value) {
        if ("HASH".equals(value)) return "哈希校验 (HASH)";
        if ("BASIC".equals(value)) return "基础校验 (BASIC)";
        return value == null ? "-" : value;
    }

    public String coalesced(String reason) {
        if (reason == null) return "";
        switch (reason) {
            case "PERIOD_COALESCED": return "本轮周期扫描已合并";
            case "MANUAL_ALREADY_RUNNING": return "已有手动扫描运行中，重复触发已合并";
            default: return reason;
        }
    }

    public String noticeKind(String kind) {
        if (kind == null) return "-";
        switch (kind) {
            case "NOTICE": return "回调通知";
            case "RECEIPT": return "验收回执";
            case "OPERATION": return "运维操作";
            default: return kind;
        }
    }

    public String noticeEvent(String event) {
        if (event == null) return "-";
        switch (event) {
            case "PRECHECK": return "预检查反馈";
            case "COMPLETE": return "完成结果通知";
            case "DELIVERY":
            case "PULL_READY": return "拉取交付通知";
            case "ACCEPTED": return "验收通过";
            case "REJECTED": return "验收拒绝";
            case "RESEND": return "补发原通知";
            case "RECHECK": return "核对发布结果";
            case "ENDPOINT_PROBE": return "触发连接探测";
            case "ENDPOINT_TOGGLE": return "切换连接启停";
            case "LISTENER_RUN": return "手动执行扫描";
            case "LISTENER_TOGGLE": return "切换监听启停";
            default: return event;
        }
    }

    public String noticeStatus(String status) {
        if (status == null) return "-";
        switch (status) {
            case "PENDING": return "待发送";
            case "SENDING": return "发送中";
            case "ACKED": return "已确认";
            case "RETRY_WAIT": return "等待重试";
            case "NEEDS_ATTENTION": return "待人工处理";
            case "ACCEPTED": return "已受理";
            case "REJECTED": return "已拒绝";
            case "REQUESTED": return "已提交";
            default: return status;
        }
    }

    public String tone(String status) {
        if (status == null) return "tone-neutral";
        switch (status) {
            case "SUCCEEDED":
            case "COMPLETED":
            case "BASELINED":
            case "ACKED":
            case "ACCEPTED":
            case "通过":
                return "tone-success";
            case "RUNNING":
            case "SCANNING":
            case "SENDING":
            case "TRANSFERRING":
            case "VERIFYING":
            case "PUBLISHING":
                return "tone-info";
            case "WAITING_ACCEPTANCE":
            case "WAITING_SOURCE":
            case "WAITING_FEEDBACK":
            case "RECONCILING":
            case "RETRY_WAIT":
            case "NEEDS_ATTENTION":
            case "BUSY":
            case "TIMED_OUT":
            case "INTERRUPTED":
            case "PENDING":
            case "WAITING":
            case "待验收":
                return "tone-warning";
            case "FAILED":
            case "REJECTED":
            case "未通过":
                return "tone-danger";
            default:
                return "tone-neutral";
        }
    }

    public String taskTone(String status, String acceptanceStatus, Object pendingNotices) {
        if ("FAILED".equals(status) || "REJECTED".equals(status) || "REJECTED".equals(acceptanceStatus)) {
            return "tone-danger";
        }
        if ("RECONCILING".equals(status) || "WAITING_ACCEPTANCE".equals(status) || "WAITING_SOURCE".equals(status)
                || "WAITING_FEEDBACK".equals(status)) {
            return "tone-warning";
        }
        if ("SUCCEEDED".equals(status)) {
            long pending = pendingNotices instanceof Number ? ((Number) pendingNotices).longValue() : 0L;
            return pending > 0 ? "tone-warning" : "tone-success";
        }
        if ("RUNNING".equals(status)) return "tone-info";
        return "tone-neutral";
    }

    public boolean navActive(String currentPath, String section) {
        if (currentPath == null) return false;
        switch (section) {
            case "services": return currentPath.equals("/") || currentPath.startsWith("/services");
            case "tasks": return currentPath.startsWith("/tasks");
            case "endpoints": return currentPath.equals("/config") || currentPath.startsWith("/config/endpoints");
            case "routes":
                return currentPath.startsWith("/config/routes") || currentPath.startsWith("/config/listeners")
                        || currentPath.startsWith("/config/push") || currentPath.startsWith("/config/pull");
            default: return false;
        }
    }

    private static Instant toInstant(Object value) {
        if (value instanceof Instant) return (Instant) value;
        if (value instanceof Timestamp) return ((Timestamp) value).toInstant();
        if (value instanceof OffsetDateTime) return ((OffsetDateTime) value).toInstant();
        if (value instanceof java.util.Date) return ((java.util.Date) value).toInstant();
        try {
            return Instant.parse(value.toString());
        } catch (Exception ignored) {
            return null;
        }
    }
}
