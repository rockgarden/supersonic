package com.tencent.supersonic.headless.chat.query.rule.detail;

import com.tencent.supersonic.common.pojo.DateConf;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.TimeDefaultConfig;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.corrector.S2SqlDateHelper;
import com.tencent.supersonic.headless.chat.query.rule.RuleSemanticQuery;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.tuple.Pair;

import java.util.Map;
import java.util.Objects;

@Slf4j
public abstract class DetailSemanticQuery extends RuleSemanticQuery {

    public DetailSemanticQuery() {
        super();
    }

    @Override
    public void fillParseInfo(ChatQueryContext chatQueryContext, Long dataSetId) {
        super.fillParseInfo(chatQueryContext, dataSetId);

        parseInfo.setLimit(parseInfo.getDetailLimit());
        if (!needFillDateConf(chatQueryContext)) {
            return;
        }
        Map<Long, DataSetSchema> dataSetSchemaMap =
                chatQueryContext.getSemanticSchema().getDataSetSchemaMap();
        DataSetSchema dataSetSchema = dataSetSchemaMap.get(parseInfo.getDataSetId());
        TimeDefaultConfig timeDefaultConfig = dataSetSchema.getDetailTypeTimeDefaultConfig();
        SchemaElement partitionDimension = dataSetSchema.getPartitionDimension();

        if (Objects.nonNull(partitionDimension) && Objects.nonNull(timeDefaultConfig)
                && Objects.nonNull(timeDefaultConfig.getUnit())
                && timeDefaultConfig.getUnit() != -1) {
            DateConf dateInfo = new DateConf();
            dateInfo.setDateField(partitionDimension.getName());
           /* int unit = timeDefaultConfig.getUnit();
            Pair<String, String> dateRange =
                    S2SqlDateHelper.calculateDateRange(timeDefaultConfig, null);*/
            int unit = timeDefaultConfig.getUnit();
            Pair<String, String> dateRange = S2SqlDateHelper.calculateDateRange(
                    parseInfo.getDataSetId(),
                    chatQueryContext.getLatestDataTime(parseInfo.getDataSetId()),
                    timeDefaultConfig, null);
            dateInfo.setDateMode(DateConf.DateMode.BETWEEN);
            dateInfo.setUnit(unit);
            dateInfo.setPeriod(timeDefaultConfig.getPeriod());
            dateInfo.setStartDate(dateRange.getLeft());
            dateInfo.setEndDate(dateRange.getRight());
            parseInfo.setDateInfo(dateInfo);
        }
    }
}
