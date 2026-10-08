package com.tencent.supersonic.headless.chat.utils;

import com.tencent.supersonic.common.pojo.enums.DatePeriodEnum;
import com.tencent.supersonic.common.pojo.enums.TimeMode;
import com.tencent.supersonic.headless.api.pojo.TimeDefaultConfig;
import com.tencent.supersonic.headless.chat.corrector.S2SqlDateHelper;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;

class S2SqlDateHelperTest {

    @Test
    void testCurrentTimeMode() {
        TimeDefaultConfig timeDefaultConfig = new TimeDefaultConfig();
        timeDefaultConfig.setTimeMode(TimeMode.CURRENT);
        timeDefaultConfig.setPeriod(DatePeriodEnum.MONTH);

        Pair<String, String> dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2024-09-01");
        assert dateRange.getRight().equals("2024-09-21");

        timeDefaultConfig.setPeriod(DatePeriodEnum.YEAR);
        dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2024-01-01");
        assert dateRange.getRight().equals("2024-09-21");
    }

    @Test
    void testRecentTimeMode() {
        TimeDefaultConfig timeDefaultConfig = new TimeDefaultConfig();
        timeDefaultConfig.setTimeMode(TimeMode.RECENT);
        timeDefaultConfig.setUnit(3);
        timeDefaultConfig.setPeriod(DatePeriodEnum.DAY);

        Pair<String, String> dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2024-09-18");
        assert dateRange.getRight().equals("2024-09-21");

        timeDefaultConfig.setPeriod(DatePeriodEnum.WEEK);
        dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2024-08-31");
        assert dateRange.getRight().equals("2024-09-21");

        timeDefaultConfig.setPeriod(DatePeriodEnum.MONTH);
        dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2024-06-21");
        assert dateRange.getRight().equals("2024-09-21");

        timeDefaultConfig.setPeriod(DatePeriodEnum.YEAR);
        dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2021-09-21");
        assert dateRange.getRight().equals("2024-09-21");
    }

    @Test
    void testLastTimeMode() {
        TimeDefaultConfig timeDefaultConfig = new TimeDefaultConfig();
        timeDefaultConfig.setTimeMode(TimeMode.LAST);
        timeDefaultConfig.setUnit(3);
        timeDefaultConfig.setPeriod(DatePeriodEnum.DAY);

        Pair<String, String> dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2024-09-18");
        assert dateRange.getRight().equals("2024-09-18");

        timeDefaultConfig.setPeriod(DatePeriodEnum.WEEK);
        dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2024-08-31");
        assert dateRange.getRight().equals("2024-08-31");

        timeDefaultConfig.setPeriod(DatePeriodEnum.MONTH);
        dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2024-06-21");
        assert dateRange.getRight().equals("2024-06-21");

        timeDefaultConfig.setPeriod(DatePeriodEnum.YEAR);
        dateRange =
                S2SqlDateHelper.calculateDateRange("2024-09-21", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2021-09-21");
        assert dateRange.getRight().equals("2021-09-21");
    }

    @Test
    void testNewRecentTimeMode() {
        TimeDefaultConfig timeDefaultConfig = new TimeDefaultConfig();
        timeDefaultConfig.setTimeMode(TimeMode.NEWRECENT);
        timeDefaultConfig.setUnit(7);
        timeDefaultConfig.setPeriod(DatePeriodEnum.DAY);

        Pair<String, String> dateRange =
                S2SqlDateHelper.calculateDateRange(1L, "2026-05-01", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRange.getLeft().equals("2026-04-24");
        assert dateRange.getRight().equals("2026-05-01");

        Pair<String, String> dateRangeFallback =
                S2SqlDateHelper.calculateDateRange(1L, "", timeDefaultConfig, "yyyy-MM-dd");
        assert dateRangeFallback.getLeft() != null;
        assert dateRangeFallback.getRight() != null;
    }
}
