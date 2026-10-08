package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.common.pojo.enums.DatePeriodEnum;
import com.tencent.supersonic.common.pojo.enums.TimeMode;
import com.tencent.supersonic.common.util.DateUtils;
import com.tencent.supersonic.headless.api.pojo.TimeDefaultConfig;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Objects;

public class S2SqlDateHelper {

    public static Pair<String, String> calculateDateRange(TimeDefaultConfig timeConfig,
            String timeFormat) {
        return calculateDateRange(DateUtils.getBeforeDate(0), timeConfig, timeFormat);
    }

    public static Pair<String, String> calculateDateRange(String currentDate,
            TimeDefaultConfig timeConfig, String timeFormat) {
        if (timeConfig == null || timeConfig.getUnit() == null || timeConfig.getUnit() < 0) {
            return Pair.of(null, null);
        }

        Integer unit = timeConfig.getUnit();
        TimeMode timeMode = timeConfig.getTimeMode();
        DatePeriodEnum datePeriod = timeConfig.getPeriod();
        String startDate;
        String endDate;
        switch (timeMode) {
            case CURRENT:
                startDate = DateUtils.getBeforeDate(currentDate, datePeriod);
                endDate = currentDate;
                break;
            case RECENT:
                startDate = DateUtils.getBeforeDate(currentDate, unit, datePeriod);
                endDate = currentDate;
                break;
            case NEWRECENT:
                startDate = DateUtils.getBeforeDate(currentDate, unit, datePeriod);
                endDate = currentDate;
                break;

            case LAST:
            default:
                startDate = DateUtils.getBeforeDate(currentDate, unit, datePeriod);
                endDate = DateUtils.getBeforeDate(currentDate, unit, datePeriod);
                break;
        }

        if (StringUtils.isNotBlank(timeFormat)) {
            startDate = reformatDate(startDate, timeFormat);
            endDate = reformatDate(endDate, timeFormat);
        }
        return Pair.of(startDate, endDate);
    }

    private static String reformatDate(String dateStr, String format) {
        try {
            // Assuming the input date format is "yyyy-MM-dd"
            SimpleDateFormat inputFormat = new SimpleDateFormat(DateUtils.DEFAULT_DATE_FORMAT);
            Date date = inputFormat.parse(dateStr);
            SimpleDateFormat outputFormat = new SimpleDateFormat(format);
            return outputFormat.format(date);
        } catch (ParseException e) {
            // Handle the exception, maybe log it and return the original dateStr
            return dateStr;
        }
    }

    // ② 新增判断方法
    public static boolean isNewRecent(TimeDefaultConfig timeConfig) {
        return Objects.nonNull(timeConfig)
                && TimeMode.NEWRECENT.equals(timeConfig.getTimeMode())
                && Objects.nonNull(timeConfig.getUnit()) && timeConfig.getUnit() >= 0;
    }

    // ③ 新增重载方法：NEWRECENT 时用数据集最新时间作为 currentDate
    public static Pair<String, String> calculateDateRange(Long dataSetId, String latestDataTime,
                                                          TimeDefaultConfig timeConfig, String timeFormat) {
        String currentDate = DateUtils.getBeforeDate(0);
        if (isNewRecent(timeConfig) && StringUtils.isNotBlank(latestDataTime)) {
            currentDate = latestDataTime;
        }
        return calculateDateRange(currentDate, timeConfig, timeFormat);
    }
}
