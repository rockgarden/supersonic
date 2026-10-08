package com.tencent.supersonic.headless.server.utils;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.tencent.supersonic.common.pojo.Constants;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.TimeMode;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.Dimension;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.TimeDefaultConfig;
import com.tencent.supersonic.headless.api.pojo.enums.ChatWorkflowState;
import com.tencent.supersonic.headless.api.pojo.request.QuerySqlReq;
import com.tencent.supersonic.headless.api.pojo.request.SemanticQueryReq;
import com.tencent.supersonic.headless.api.pojo.response.*;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.corrector.LLMPhysicalSqlCorrector;
import com.tencent.supersonic.headless.chat.corrector.SemanticCorrector;
import com.tencent.supersonic.headless.chat.mapper.SchemaMapper;
import com.tencent.supersonic.headless.chat.parser.SemanticParser;
import com.tencent.supersonic.headless.chat.query.QueryManager;
import com.tencent.supersonic.headless.chat.query.SemanticQuery;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import com.tencent.supersonic.headless.server.service.SchemaService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.collections.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Service
@Slf4j
public class ChatWorkflowEngine {

    private final List<SchemaMapper> schemaMappers = CoreComponentFactory.getSchemaMappers();
    private final List<SemanticParser> semanticParsers = CoreComponentFactory.getSemanticParsers();
    private final List<SemanticCorrector> semanticCorrectors =
            CoreComponentFactory.getSemanticCorrectors();

    public void start(ChatWorkflowState initialState, ChatQueryContext queryCtx) {
        ParseResp parseResult = queryCtx.getParseResp();
        fillLatestDataTime(queryCtx);   // 新增
        queryCtx.setChatWorkflowState(initialState);
        while (queryCtx.getChatWorkflowState() != ChatWorkflowState.FINISHED) {
            switch (queryCtx.getChatWorkflowState()) {
                case MAPPING:
                    performMapping(queryCtx);
                    if (queryCtx.getMapInfo().isEmpty()) {
                        parseResult.setState(ParseResp.ParseState.FAILED);
                        parseResult.setErrorMsg(
                                "No semantic entities can be mapped against user question.");
                        queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                    } else {
                        queryCtx.setChatWorkflowState(ChatWorkflowState.PARSING);
                    }
                    break;
                case PARSING:
                    performParsing(queryCtx);
                    if (queryCtx.getCandidateQueries().isEmpty()) {
                        parseResult.setState(ParseResp.ParseState.FAILED);
                        parseResult.setErrorMsg("No semantic queries can be parsed out.");
                        queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                    } else {
                        List<SemanticParseInfo> parseInfos = queryCtx.getCandidateQueries().stream()
                                .map(SemanticQuery::getParseInfo).collect(Collectors.toList());
                        parseResult.setSelectedParses(parseInfos);
                        if (queryCtx.needSQL()) {
                            queryCtx.setChatWorkflowState(ChatWorkflowState.S2SQL_CORRECTING);
                        } else {
                            parseResult.setState(ParseResp.ParseState.COMPLETED);
                            queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                        }
                    }
                    break;
                case S2SQL_CORRECTING:
                    performCorrecting(queryCtx);
                    queryCtx.setChatWorkflowState(ChatWorkflowState.TRANSLATING);
                    break;
                case TRANSLATING:
                    long start = System.currentTimeMillis();
                    performTranslating(queryCtx, parseResult);
                    parseResult.getParseTimeCost().setSqlTime(System.currentTimeMillis() - start);
                    queryCtx.setChatWorkflowState(ChatWorkflowState.PHYSICAL_SQL_CORRECTING);
                    break;
                case PHYSICAL_SQL_CORRECTING:
                    performPhysicalSqlCorrecting(queryCtx);
                    queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                    break;
                default:
                    if (parseResult.getState().equals(ParseResp.ParseState.PENDING)) {
                        parseResult.setState(ParseResp.ParseState.COMPLETED);
                    }
                    queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                    break;
            }
        }
    }

    private void performMapping(ChatQueryContext queryCtx) {
        if (Objects.isNull(queryCtx.getMapInfo())
                || MapUtils.isEmpty(queryCtx.getMapInfo().getDataSetElementMatches())) {
            schemaMappers.forEach(mapper -> mapper.map(queryCtx));
        }
    }

    private void performParsing(ChatQueryContext queryCtx) {
        semanticParsers.forEach(parser -> {
            parser.parse(queryCtx);
            log.debug("{} result:{}", parser.getClass().getSimpleName(),
                    JsonUtil.toString(queryCtx));
        });
    }

    private void performCorrecting(ChatQueryContext queryCtx) {
        fillLatestDataTime(queryCtx);
        List<SemanticQuery> candidateQueries = queryCtx.getCandidateQueries();
        if (CollectionUtils.isNotEmpty(candidateQueries)) {
            for (SemanticQuery semanticQuery : candidateQueries) {
                for (SemanticCorrector corrector : semanticCorrectors) {
                    corrector.correct(queryCtx, semanticQuery.getParseInfo());
                    if (!ChatWorkflowState.S2SQL_CORRECTING
                            .equals(queryCtx.getChatWorkflowState())) {
                        break;
                    }
                }
            }
        }
    }

    private void performTranslating(ChatQueryContext queryCtx, ParseResp parseResult) {
        List<SemanticParseInfo> semanticParseInfos = queryCtx.getCandidateQueries().stream()
                .map(SemanticQuery::getParseInfo).collect(Collectors.toList());
        List<String> errorMsg = new ArrayList<>();
        if (StringUtils.isNotBlank(parseResult.getErrorMsg())) {
            errorMsg.add(parseResult.getErrorMsg());
        }
        semanticParseInfos.forEach(parseInfo -> {
            try {
                SemanticQuery semanticQuery = QueryManager.createQuery(parseInfo.getQueryMode());
                if (Objects.isNull(semanticQuery)) {
                    return;
                }
                semanticQuery.setParseInfo(parseInfo);
                SemanticQueryReq semanticQueryReq = semanticQuery.buildSemanticQueryReq();
                SemanticLayerService queryService =
                        ContextUtils.getBean(SemanticLayerService.class);
                SemanticTranslateResp explain =
                        queryService.translate(semanticQueryReq, queryCtx.getRequest().getUser());
                if (explain.isOk()) {
                    parseInfo.getSqlInfo().setQuerySQL(explain.getQuerySQL());
                    parseResult.setState(ParseResp.ParseState.COMPLETED);
                } else {
                    parseResult.setState(ParseResp.ParseState.FAILED);
                }
                if (StringUtils.isNotBlank(explain.getErrMsg())) {
                    errorMsg.add(explain.getErrMsg());
                }
                log.info(
                        "SqlInfoProcessor results:\n"
                                + "Parsed S2SQL: {}\nCorrected S2SQL: {}\nQuery SQL: {}",
                        StringUtils.normalizeSpace(parseInfo.getSqlInfo().getParsedS2SQL()),
                        StringUtils.normalizeSpace(parseInfo.getSqlInfo().getCorrectedS2SQL()),
                        StringUtils.normalizeSpace(parseInfo.getSqlInfo().getQuerySQL()));
            } catch (Exception e) {
                log.warn("get sql info failed:{}", e);
                parseResult.setState(ParseResp.ParseState.FAILED);
                errorMsg.add(String.format("S2SQL:%s %s", parseInfo.getSqlInfo().getParsedS2SQL(),
                        e.getMessage()));
            }
        });
        if (!errorMsg.isEmpty()) {
            parseResult.setErrorMsg(String.join("\n", errorMsg));
        }
    }

    private void performPhysicalSqlCorrecting(ChatQueryContext queryCtx) {
        List<SemanticQuery> candidateQueries = queryCtx.getCandidateQueries();
        if (CollectionUtils.isNotEmpty(candidateQueries)) {
            for (SemanticQuery semanticQuery : candidateQueries) {
                for (SemanticCorrector corrector : semanticCorrectors) {
                    if (corrector instanceof LLMPhysicalSqlCorrector) {
                        corrector.correct(queryCtx, semanticQuery.getParseInfo());
                        // 如果物理SQL被修正了，更新querySQL为修正后的版本
                        SemanticParseInfo parseInfo = semanticQuery.getParseInfo();
                        if (StringUtils.isNotBlank(parseInfo.getSqlInfo().getCorrectedQuerySQL())) {
                            parseInfo.getSqlInfo()
                                    .setQuerySQL(parseInfo.getSqlInfo().getCorrectedQuerySQL());
                            log.info("Physical SQL corrected and updated querySQL: {}",
                                    parseInfo.getSqlInfo().getQuerySQL());
                        }
                        break;
                    }
                }
            }
        }
    }



    public void fillLatestDataTime(ChatQueryContext queryCtx) {
        try {
            SemanticLayerService queryService = ContextUtils.getBean(SemanticLayerService.class);
            Map<Long, DataSetSchema> schemaMap =
                    queryCtx.getSemanticSchema().getDataSetSchemaMap();
            if (MapUtils.isEmpty(schemaMap)) {
                return;
            }
            for (Map.Entry<Long, DataSetSchema> entry : schemaMap.entrySet()) {
                Long dataSetId = entry.getKey();
                if (StringUtils.isNotBlank(queryCtx.getLatestDataTime(dataSetId))) {
                    continue;
                }
                DataSetSchema dataSetSchema = entry.getValue();
                if (Objects.isNull(dataSetSchema) || Objects.isNull(dataSetSchema.getPartitionDimension())) {
                    continue;
                }
                TimeDefaultConfig detailConfig = dataSetSchema.getDetailTypeTimeDefaultConfig();
                TimeDefaultConfig metricConfig = dataSetSchema.getMetricTypeTimeDefaultConfig();
                if (!isNewRecent(detailConfig) && !isNewRecent(metricConfig)) {
                    continue;
                }
                String partitionBizName = dataSetSchema.getPartitionDimension().getBizName();
                Long modelId = dataSetSchema.getPartitionDimension().getModel();
                if (modelId == null && !CollectionUtils.isEmpty(dataSetSchema.getDimensions())) {
                    modelId = dataSetSchema.getDimensions().stream()
                            .map(SchemaElement::getModel)
                            .filter(Objects::nonNull)
                            .findFirst().orElse(null);
                }
                if (modelId == null) {
                    continue;
                }
                String dataSetName = dataSetSchema.getDataSet() != null ? dataSetSchema.getDataSet().getName() : null;
                String latestDataTime = queryLatestDataTime(queryService, dataSetId, dataSetName, modelId, partitionBizName);
                log.info("fillLatestDataTime: dataSetId:{}, dataSetName:{}, partitionBizName:{}, latestDataTime:{}",
                        dataSetId, dataSetName, partitionBizName, latestDataTime);
                if (StringUtils.isNotBlank(latestDataTime)) {
                    queryCtx.setLatestDataTime(dataSetId, latestDataTime);
                }
            }
        } catch (Exception e) {
            log.info("fill latest data time failed:{}", e);
        }
    }

    private boolean isNewRecent(TimeDefaultConfig timeConfig) {
        return Objects.nonNull(timeConfig)
                && TimeMode.NEWRECENT.equals(timeConfig.getTimeMode())
                && Objects.nonNull(timeConfig.getUnit()) && timeConfig.getUnit() >= 0;
    }

    private String queryLatestDataTime(SemanticLayerService queryService, Long dataSetId,
                                       String dataSetName, Long modelId,
                                       String partitionBizName) {
        try {
            String tableName = dataSetName;
            if (StringUtils.isBlank(tableName)) {
                SchemaService schemaService = ContextUtils.getBean(SchemaService.class);
                List<ModelResp> modelResps =
                        schemaService.getModelList(Collections.singletonList(modelId));
                if (CollectionUtils.isNotEmpty(modelResps)) {
                    tableName = modelResps.get(0).getName();
                }
            }
            if (StringUtils.isBlank(tableName)) {
                return null;
            }

            // 用反引号包裹表名，防止表名含中划线、空格等特殊字符导致 JSqlParser 解析报错
            String escapedTable = String.format("`%s`", tableName.replace("`", ""));
            String sql = String.format("select max(%s) as latest_time from %s", partitionBizName,
                    escapedTable);
            QuerySqlReq querySqlReq = new QuerySqlReq();
            querySqlReq.setSql(sql);
            querySqlReq.getSqlInfo().setCorrectedS2SQL(sql);
            querySqlReq.setDataSetId(dataSetId);
            querySqlReq.setDataSetName(dataSetName);
            if (modelId != null) {
                querySqlReq.setModelIds(Collections.singleton(modelId));
            }
            querySqlReq.setNeedAuth(false);
            SemanticQueryResp response =
                    queryService.queryByReq(querySqlReq, User.getDefaultUser());
            if (Objects.nonNull(response)
                    && CollectionUtils.isNotEmpty(response.getResultList())) {
                for (Map<String, Object> line : response.getResultList()) {
                    if (Objects.isNull(line) || line.isEmpty()) {
                        continue;
                    }
                    Object value = line.values().iterator().next();
                    if (Objects.nonNull(value)) {
                        String dateStr = value.toString().trim();
                        if (dateStr.contains(" ")) {
                            dateStr = dateStr.split(" ")[0];
                        } else if (dateStr.contains("T")) {
                            dateStr = dateStr.split("T")[0];
                        }
                        return dateStr;
                    }
                }
            }
        } catch (Exception e) {
            log.info("query latest data time error, modelId:{}, partition:{}", modelId,
                    partitionBizName, e);
        }
        return null;
    }


}
