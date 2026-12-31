package com.chinazhouwy.feishubot.reminder;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Set;

/** A 股交易日历与已授权的观察提醒时点（与 my-quant core/calendar.py 及 reminders.py 保持 1:1 同步）。 */
public final class ChinaTradingCalendar {
    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    /** 2024–2027 沪深交易所法定休市工作日。 */
    private static final Set<LocalDate> HOLIDAYS = Set.of(
            // 2024
            LocalDate.of(2024, 1, 1),
            LocalDate.of(2024, 2, 9), LocalDate.of(2024, 2, 12), LocalDate.of(2024, 2, 13),
            LocalDate.of(2024, 2, 14), LocalDate.of(2024, 2, 15), LocalDate.of(2024, 2, 16),
            LocalDate.of(2024, 4, 4), LocalDate.of(2024, 4, 5),
            LocalDate.of(2024, 5, 1), LocalDate.of(2024, 5, 2), LocalDate.of(2024, 5, 3),
            LocalDate.of(2024, 6, 10),
            LocalDate.of(2024, 9, 16), LocalDate.of(2024, 9, 17),
            LocalDate.of(2024, 10, 1), LocalDate.of(2024, 10, 2), LocalDate.of(2024, 10, 3),
            LocalDate.of(2024, 10, 4), LocalDate.of(2024, 10, 7),
            // 2025
            LocalDate.of(2025, 1, 1),
            LocalDate.of(2025, 1, 28), LocalDate.of(2025, 1, 29), LocalDate.of(2025, 1, 30), LocalDate.of(2025, 1, 31),
            LocalDate.of(2025, 2, 3), LocalDate.of(2025, 2, 4),
            LocalDate.of(2025, 4, 4),
            LocalDate.of(2025, 5, 1), LocalDate.of(2025, 5, 2), LocalDate.of(2025, 5, 5),
            LocalDate.of(2025, 6, 2),
            LocalDate.of(2025, 10, 1), LocalDate.of(2025, 10, 2), LocalDate.of(2025, 10, 3),
            LocalDate.of(2025, 10, 6), LocalDate.of(2025, 10, 7), LocalDate.of(2025, 10, 8),
            // 2026
            LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2),
            LocalDate.of(2026, 2, 16), LocalDate.of(2026, 2, 17), LocalDate.of(2026, 2, 18),
            LocalDate.of(2026, 2, 19), LocalDate.of(2026, 2, 20), LocalDate.of(2026, 2, 23),
            LocalDate.of(2026, 4, 6),
            LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 4), LocalDate.of(2026, 5, 5),
            LocalDate.of(2026, 6, 19),
            LocalDate.of(2026, 9, 25),
            LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 2), LocalDate.of(2026, 10, 5),
            LocalDate.of(2026, 10, 6), LocalDate.of(2026, 10, 7),
            // 2027
            LocalDate.of(2027, 1, 1),
            LocalDate.of(2027, 2, 5), LocalDate.of(2027, 2, 8), LocalDate.of(2027, 2, 9),
            LocalDate.of(2027, 2, 10), LocalDate.of(2027, 2, 11),
            LocalDate.of(2027, 4, 5),
            LocalDate.of(2027, 5, 3), LocalDate.of(2027, 5, 4), LocalDate.of(2027, 5, 5),
            LocalDate.of(2027, 6, 9),
            LocalDate.of(2027, 9, 15),
            LocalDate.of(2027, 10, 1), LocalDate.of(2027, 10, 4), LocalDate.of(2027, 10, 5),
            LocalDate.of(2027, 10, 6), LocalDate.of(2027, 10, 7)
    );

    public static final Set<String> REGULAR_SLOTS = Set.of(
            "09:00", "10:00", "10:30", "11:00", "11:30", "13:30", "14:00", "14:30"
    );

    public static final Set<String> CLOSE_SLOTS = Set.of(
            "14:45", "14:46", "14:47", "14:48", "14:49",
            "14:50", "14:51", "14:52", "14:53", "14:54",
            "14:55", "14:56", "14:57", "14:58", "14:59"
    );

    private ChinaTradingCalendar() {}

    public static boolean isTradingDay(LocalDate date) {
        if (date == null || date.getYear() < 2024 || date.getYear() > 2027) {
            return false;
        }
        DayOfWeek dow = date.getDayOfWeek();
        return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY && !HOLIDAYS.contains(date);
    }

    /** 若当前北京时间处于已授权的提醒时点，返回 HH:mm；否则返回 null（15:00 及之后不补发）。 */
    public static String scheduledSlot(ZonedDateTime now) {
        ZonedDateTime shanghai = now.withZoneSameInstant(SHANGHAI);
        if (!isTradingDay(shanghai.toLocalDate())) {
            return null;
        }
        String hm = shanghai.format(HM);
        return (REGULAR_SLOTS.contains(hm) || CLOSE_SLOTS.contains(hm)) ? hm : null;
    }

    public static boolean isCloseSlot(String slot) {
        return slot != null && CLOSE_SLOTS.contains(slot);
    }

    public static boolean usesInteractiveCard(String slot) {
        return slot != null && (REGULAR_SLOTS.contains(slot) || "14:45".equals(slot));
    }
}
