package com.mesmax.common;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.List;

/**
 * 业务时间字符串的唯一解析入口。
 *
 * <p>前端与第三方接口可能提交 {@code 2026-09-30 08:30:00}、ISO 的 {@code T} 格式、不带秒，
 * 甚至纯日期；此前 Jackson 配置与排产接口各写一套解析，结果排产接口只认 ISO。
 *
 * <p>另外所有格式都启用 {@link ResolverStyle#STRICT}：默认的 SMART 解析会把
 * {@code 2026-02-30} 悄悄改成 {@code 2026-02-28}，把一个明显的录入错误变成另一天的计划。
 */
public final class DateTimes {

    private static final List<DateTimeFormatter> INPUT_FORMATS = List.of(
            strict("uuuu-MM-dd HH:mm:ss"),
            DateTimeFormatter.ISO_LOCAL_DATE_TIME,
            strict("uuuu-MM-dd HH:mm"),
            strict("uuuu-MM-dd'T'HH:mm"),
            DateTimeFormatter.ISO_LOCAL_DATE
    );

    private DateTimes() {
    }

    private static DateTimeFormatter strict(String pattern) {
        return DateTimeFormatter.ofPattern(pattern).withResolverStyle(ResolverStyle.STRICT);
    }

    /** 解析业务时间；空白或格式非法时返回 null（调用方决定是报错还是忽略）。 */
    public static LocalDateTime parseOrNull(String text) {
        if (text == null || text.isBlank()) return null;
        String s = text.trim();
        for (DateTimeFormatter f : INPUT_FORMATS) {
            try {
                if (f == DateTimeFormatter.ISO_LOCAL_DATE) return LocalDate.parse(s, f).atStartOfDay();
                return LocalDateTime.parse(s, f);
            } catch (DateTimeParseException ignored) {
                // 尝试下一种格式
            }
        }
        return null;
    }

    /** 解析业务时间；非法输入抛出 {@link DateTimeParseException}（统一由异常处理器转 400）。 */
    public static LocalDateTime parse(String text) {
        LocalDateTime v = parseOrNull(text);
        if (v == null) {
            throw new DateTimeParseException("时间格式不正确：" + text + "（应形如 2026-09-30 08:30:00）",
                    text == null ? "" : text, 0);
        }
        return v;
    }
}
