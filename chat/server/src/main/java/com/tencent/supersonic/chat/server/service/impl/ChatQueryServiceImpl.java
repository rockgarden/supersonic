package com.tencent.supersonic.chat.server.service.impl;

import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.Lists;
import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatPaseAndExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatQueryDataReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.ChatPaseAndExecuteResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.executor.ChatQueryExecutor;
import com.tencent.supersonic.chat.server.parser.ChatQueryParser;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatQueryDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.DictDO;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.processor.execute.DataInterpretProcessor;
import com.tencent.supersonic.chat.server.processor.execute.ExecuteResultProcessor;
import com.tencent.supersonic.chat.server.processor.parse.ParseResultProcessor;
import com.tencent.supersonic.chat.server.service.*;
import com.tencent.supersonic.chat.server.util.ComponentFactory;
import com.tencent.supersonic.chat.server.util.QueryReqConverter;
import com.tencent.supersonic.common.jsqlparser.FieldExpression;
import com.tencent.supersonic.common.jsqlparser.SqlAddHelper;
import com.tencent.supersonic.common.jsqlparser.SqlRemoveHelper;
import com.tencent.supersonic.common.jsqlparser.SqlReplaceHelper;
import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.FilterOperatorEnum;
import com.tencent.supersonic.common.util.DateUtils;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.api.pojo.request.DimensionValueReq;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilter;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.request.SemanticQueryReq;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.api.pojo.response.SearchResult;
import com.tencent.supersonic.headless.api.pojo.response.SemanticQueryResp;
import com.tencent.supersonic.headless.api.pojo.response.SemanticTranslateResp;
import com.tencent.supersonic.headless.chat.query.QueryManager;
import com.tencent.supersonic.headless.chat.query.SemanticQuery;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMSqlQuery;
import com.tencent.supersonic.headless.server.facade.service.ChatLayerService;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.relational.ComparisonOperator;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import org.apache.commons.beanutils.BeanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.lang.reflect.InvocationTargetException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import com.tencent.supersonic.headless.chat.utils.UnitCompletionHelper;
import com.fasterxml.jackson.core.type.TypeReference;

@Slf4j
@Service
public class ChatQueryServiceImpl implements ChatQueryService {

    @Autowired
    private ChatManageService chatManageService;
    @Autowired
    private ChatLayerService chatLayerService;
    @Autowired
    private SemanticLayerService semanticLayerService;
    @Autowired
    @Lazy
    private AgentService agentService;
    @Autowired
    private DictService dictService;

    @Autowired
    private ExportService exportService;

    @Value("${self-config.is-agent}")
    private boolean isAgentEnabled;

    private final List<ChatQueryParser> chatQueryParsers = ComponentFactory.getChatParsers();
    private final List<ChatQueryExecutor> chatQueryExecutors = ComponentFactory.getChatExecutors();
    private final List<ParseResultProcessor> parseResultProcessors =
            ComponentFactory.getParseProcessors();
    private final List<ExecuteResultProcessor> executeResultProcessors =
            ComponentFactory.getExecuteProcessors();

    @Override
    public List<SearchResult> search(ChatParseReq chatParseReq) {
        ParseContext parseContext = buildParseContext(chatParseReq, null);
        Agent agent = parseContext.getAgent();
        if (!agent.enableSearch()) {
            return Lists.newArrayList();
        }
        QueryNLReq queryNLReq = QueryReqConverter.buildQueryNLReq(parseContext);
        return chatLayerService.retrieve(queryNLReq);
    }


    @Override
    public List<SearchResult> searchAllAgent(ChatParseReq chatParseReq) {
        // 1. 获取所有启用的助手
        List<Agent> agents = agentService.getAgents();
        if (CollectionUtils.isEmpty(agents)) {
            return Collections.emptyList();
        }
        // 2. 收集所有启用助手的数据集 ID（取并集）
        Set<Long> allDataSetIds = agents.stream()
                .filter(Objects::nonNull)
                .filter(agent -> Objects.equals(agent.getStatus(), 1)) // 上线
                .filter(Agent::enableSearch)                          // 启用检索
                .map(Agent::getDataSetIds)
                .filter(Objects::nonNull)
                .flatMap(Collection::stream)
                .collect(Collectors.toSet());
        if (CollectionUtils.isEmpty(allDataSetIds)) {
            return Collections.emptyList();
        }
        // 3. 构建单次批量查询请求，只需检索 1 次！
        QueryNLReq queryNLReq = new QueryNLReq();
        queryNLReq.setQueryText(chatParseReq.getQueryText());
        queryNLReq.setDataSetIds(allDataSetIds);
        queryNLReq.setUser(chatParseReq.getUser());
        queryNLReq.setQueryFilters(chatParseReq.getQueryFilters());
        return chatLayerService.retrieve(queryNLReq);
    }


    @Override
    public ChatParseResp parse(ChatParseReq chatParseReq) {
        Long queryId = chatParseReq.getQueryId();
        if (Objects.isNull(queryId)) {
            queryId = chatManageService.createChatQuery(chatParseReq);
            chatParseReq.setQueryId(queryId);
        }

        ParseContext parseContext = buildParseContext(chatParseReq, new ChatParseResp(queryId));
        parseContext.setAgentEnabled(isAgentEnabled);
        for (ChatQueryParser parser : chatQueryParsers) {
            if (parser.accept(parseContext)) {
                parser.parse(parseContext);
            }
        }

        for (ParseResultProcessor processor : parseResultProcessors) {
            if (processor.accept(parseContext)) {
                processor.process(parseContext);
            }
        }

        if (!parseContext.needFeedback()) {
            parseContext.getResponse().getParseTimeCost().setParseTime(System.currentTimeMillis()
                    - parseContext.getResponse().getParseTimeCost().getParseStartTime());
            chatManageService.batchAddParse(chatParseReq, parseContext.getResponse());
            chatManageService.updateParseCostTime(parseContext.getResponse());
        }


        return parseContext.getResponse();
    }

    @Override
    public QueryResult execute(ChatExecuteReq chatExecuteReq) {
        QueryResult queryResult = new QueryResult();
        ExecuteContext executeContext = buildExecuteContext(chatExecuteReq);
        //根据不同的模式，选择不同的执行类
        for (ChatQueryExecutor chatQueryExecutor : chatQueryExecutors) {
            if (chatQueryExecutor.accept(executeContext)) {
                queryResult = chatQueryExecutor.execute(executeContext);
                if (queryResult != null) {
                    break;
                }
            }
        }

        executeContext.setResponse(queryResult);
        if (queryResult != null) {
            List<DataSetSchema> similarDataSets = null;
            if (executeContext.getParseInfo() != null
                    && !CollectionUtils.isEmpty(executeContext.getParseInfo().getSimilarDataSets())) {
                similarDataSets = executeContext.getParseInfo().getSimilarDataSets();
            } else if (chatExecuteReq.getQueryId() != null) {
                List<SemanticParseInfo> parseInfos = chatManageService.getParseInfos(chatExecuteReq.getQueryId());
                if (!CollectionUtils.isEmpty(parseInfos)) {
                    for (SemanticParseInfo p : parseInfos) {
                        if (!CollectionUtils.isEmpty(p.getSimilarDataSets())) {
                            similarDataSets = p.getSimilarDataSets();
                            break;
                        }
                    }
                }
            }
            if (!CollectionUtils.isEmpty(similarDataSets)) {
                List<Map<String, Object>> restructuredSimilarDataSets = new ArrayList<>();
                for (DataSetSchema schema : similarDataSets) {
                    if (schema == null) {
                        continue;
                    }
                    Map<String, Object> schemaMap = new LinkedHashMap<>();

                    // 1. dataSet
                    Long dataSetId = null;
                    String dataSetName = null;
                    if (schema.getDataSet() != null) {
                        SchemaElement ds = schema.getDataSet();
                        dataSetId = ds.getDataSetId() != null ? ds.getDataSetId() : ds.getId();
                        dataSetName = ds.getDataSetName() != null ? ds.getDataSetName() : ds.getName();
                        Map<String, Object> dsMap = new LinkedHashMap<>();
                        dsMap.put("dataSetId", dataSetId);
                        dsMap.put("dataSetName", dataSetName);
                        dsMap.put("id", ds.getId());
                        dsMap.put("name", ds.getName());
                        dsMap.put("bizName", ds.getBizName());
                        dsMap.put("type", ds.getType() != null ? ds.getType().name() : "DATASET");
                        dsMap.put("description", ds.getDescription());
                        schemaMap.put("dataSet", dsMap);
                    } else {
                        schemaMap.put("dataSet", null);
                    }

                    // 2. metrics
                    List<Map<String, Object>> metricList = new ArrayList<>();
                    if (!CollectionUtils.isEmpty(schema.getMetrics())) {
                        for (SchemaElement m : schema.getMetrics()) {
                            if (m == null) {
                                continue;
                            }
                            Map<String, Object> mMap = new LinkedHashMap<>();
                            mMap.put("dataSetId", m.getDataSetId() != null ? m.getDataSetId() : dataSetId);
                            mMap.put("dataSetName", m.getDataSetName() != null ? m.getDataSetName() : dataSetName);
                            mMap.put("id", m.getId());
                            mMap.put("name", m.getName());
                            mMap.put("bizName", m.getBizName());
                            mMap.put("type", m.getType() != null ? m.getType().name() : "METRIC");
                            mMap.put("alias", m.getAlias());
                            mMap.put("schemaValueMaps", m.getSchemaValueMaps());
                            mMap.put("description", m.getDescription());
                            mMap.put("unit", m.getUnit());
                            metricList.add(mMap);
                        }
                    }
                    schemaMap.put("metrics", metricList);

                    // 3. dimensions
                    List<Map<String, Object>> dimList = new ArrayList<>();
                    if (!CollectionUtils.isEmpty(schema.getDimensions())) {
                        for (SchemaElement d : schema.getDimensions()) {
                            if (d == null) {
                                continue;
                            }
                            Map<String, Object> dMap = new LinkedHashMap<>();
                            dMap.put("dataSetId", d.getDataSetId() != null ? d.getDataSetId() : dataSetId);
                            dMap.put("dataSetName", d.getDataSetName() != null ? d.getDataSetName() : dataSetName);
                            dMap.put("id", d.getId());
                            dMap.put("name", d.getName());
                            dMap.put("bizName", d.getBizName());
                            dMap.put("type", d.getType() != null ? d.getType().name() : "DIMENSION");
                            dMap.put("alias", d.getAlias());
                            dMap.put("schemaValueMaps", d.getSchemaValueMaps());
                            dMap.put("description", d.getDescription());
                            dMap.put("unit", d.getUnit());
                            dimList.add(dMap);
                        }
                    }
                    schemaMap.put("dimensions", dimList);

                    restructuredSimilarDataSets.add(schemaMap);
                }
                queryResult.setSimilarDataSets(restructuredSimilarDataSets);
            }
            for (ExecuteResultProcessor processor : executeResultProcessors) {
                if (processor.accept(executeContext)) {
                    processor.process(executeContext);
                }
            }
            saveQueryResult(chatExecuteReq, queryResult);
        }
        ObjectMapper mapper = new ObjectMapper();
        List<Map<String, Object>> resultList = queryResult.getQueryColumns().stream()
                .map(bean -> mapper.convertValue(bean, new TypeReference<Map<String, Object>>() {}))
                .collect(Collectors.toList());

            List<Map<String, Object>> completedFields = UnitCompletionHelper.completeFieldUnits(resultList);
            List<QueryColumn> beanList = completedFields.stream()
                    .map(map -> mapper.convertValue(map, QueryColumn.class))
                    .collect(Collectors.toList());
            // 使用补全后的字段
            queryResult.setQueryColumns(beanList);
        return queryResult;
    }

    @Override
    public QueryResult getTextSummary(ChatExecuteReq chatExecuteReq) {
        String text = DataInterpretProcessor.getTextSummary(chatExecuteReq.getQueryId());
        if (StringUtils.isNotBlank(text)) {
            QueryResult res = new QueryResult();
            res.setTextSummary(text);
            res.setQueryId(chatExecuteReq.getQueryId());
            return res;
        } else {
            ChatQueryDO chatQueryDo = chatManageService.getChatQueryDO(chatExecuteReq.getQueryId());
            QueryResult res = JSON.parseObject(chatQueryDo.getQueryResult(), QueryResult.class);
            return res;
        }
    }

    @Override
    public QueryResult parseAndExecute(ChatParseReq chatParseReq) {
        ChatParseResp parseResp = parse(chatParseReq);
        if (CollectionUtils.isEmpty(parseResp.getSelectedParses())) {
            log.debug("chatId:{}, agentId:{}, queryText:{}, parseResp.getSelectedParses() is empty",
                    chatParseReq.getChatId(), chatParseReq.getAgentId(),
                    chatParseReq.getQueryText());
            return null;
        }
        ChatExecuteReq executeReq = new ChatExecuteReq();
        executeReq.setQueryId(parseResp.getQueryId());
        executeReq.setParseId(parseResp.getSelectedParses().get(0).getId());
        executeReq.setQueryText(chatParseReq.getQueryText());
        executeReq.setChatId(chatParseReq.getChatId());
        executeReq.setUser(User.getDefaultUser());
        executeReq.setAgentId(chatParseReq.getAgentId());
        executeReq.setSaveAnswer(true);
        return execute(executeReq);
    }

    private ParseContext buildParseContext(ChatParseReq chatParseReq, ChatParseResp chatParseResp) {
        ParseContext parseContext = new ParseContext(chatParseReq, chatParseResp);
        Agent agent = agentService.getAgent(chatParseReq.getAgentId());
        parseContext.setAgent(agent);
        return parseContext;
    }

    private ExecuteContext buildExecuteContext(ChatExecuteReq chatExecuteReq) {
        ExecuteContext executeContext = new ExecuteContext(chatExecuteReq);
        SemanticParseInfo parseInfo = chatManageService.getParseInfo(chatExecuteReq.getQueryId(),
                chatExecuteReq.getParseId());
        Agent agent = agentService.getAgent(chatExecuteReq.getAgentId());
        executeContext.setAgent(agent);
        executeContext.setParseInfo(parseInfo);
        return executeContext;
    }

    @Override
    public Object queryData(ChatQueryDataReq chatQueryDataReq, User user) throws Exception {
        Integer parseId = chatQueryDataReq.getParseId();
        SemanticParseInfo parseInfo =
                chatManageService.getParseInfo(chatQueryDataReq.getQueryId(), parseId);
        mergeParseInfo(parseInfo, chatQueryDataReq);
        DataSetSchema dataSetSchema =
                semanticLayerService.getDataSetSchema(parseInfo.getDataSetId());

        SemanticQuery semanticQuery = QueryManager.createQuery(parseInfo.getQueryMode());
        semanticQuery.setParseInfo(parseInfo);

        if (LLMSqlQuery.QUERY_MODE.equalsIgnoreCase(parseInfo.getQueryMode())) {
            handleLLMQueryMode(chatQueryDataReq, semanticQuery, dataSetSchema, user);
        } else {
            handleRuleQueryMode(semanticQuery, dataSetSchema, user);
        }

        return executeQuery(semanticQuery, user);
    }

    private List<String> getFieldsFromSql(SemanticParseInfo parseInfo) {
        SqlInfo sqlInfo = parseInfo.getSqlInfo();
        if (Objects.isNull(sqlInfo) || StringUtils.isNotBlank(sqlInfo.getCorrectedS2SQL())) {
            return new ArrayList<>();
        }
        return SqlSelectHelper.getAllSelectFields(sqlInfo.getCorrectedS2SQL());
    }

    private void handleLLMQueryMode(ChatQueryDataReq chatQueryDataReq, SemanticQuery semanticQuery,
            DataSetSchema dataSetSchema, User user) throws Exception {
        SemanticParseInfo parseInfo = semanticQuery.getParseInfo();
        String rebuiltS2SQL;
        if (checkMetricReplace(chatQueryDataReq, parseInfo)) {
            log.info("rebuild S2SQL with adjusted metrics!");
            SchemaElement metricToReplace = chatQueryDataReq.getMetrics().iterator().next();
            rebuiltS2SQL = replaceMetrics(parseInfo, metricToReplace);
        } else {
            log.info("rebuild S2SQL with adjusted filters!");
            rebuiltS2SQL = replaceFilters(chatQueryDataReq, parseInfo, dataSetSchema);
        }
        // reset SqlInfo and request re-translation
        parseInfo.getSqlInfo().setCorrectedS2SQL(rebuiltS2SQL);
        parseInfo.getSqlInfo().setParsedS2SQL(rebuiltS2SQL);
        parseInfo.getSqlInfo().setQuerySQL(null);
        SemanticQueryReq semanticQueryReq = semanticQuery.buildSemanticQueryReq();
        SemanticTranslateResp explain = semanticLayerService.translate(semanticQueryReq, user);
        parseInfo.getSqlInfo().setQuerySQL(explain.getQuerySQL());
    }

    private void handleRuleQueryMode(SemanticQuery semanticQuery, DataSetSchema dataSetSchema,
            User user) {
        log.info("rule begin replace metrics and revise filters!");
        validFilter(semanticQuery.getParseInfo().getDimensionFilters());
        validFilter(semanticQuery.getParseInfo().getMetricFilters());
        semanticQuery.buildS2Sql(dataSetSchema);
    }

    private QueryResult executeQuery(SemanticQuery semanticQuery, User user) throws Exception {
        SemanticQueryReq semanticQueryReq = semanticQuery.buildSemanticQueryReq();
        SemanticParseInfo parseInfo = semanticQuery.getParseInfo();
        QueryResult queryResult = doExecution(semanticQueryReq, parseInfo.getQueryMode(), user);
        queryResult.setChatContext(semanticQuery.getParseInfo());
        parseInfo.getSqlInfo().setQuerySQL(queryResult.getQuerySql());
        return queryResult;
    }

    private boolean checkMetricReplace(ChatQueryDataReq chatQueryDataReq,
            SemanticParseInfo parseInfo) {
        List<String> oriFields = getFieldsFromSql(parseInfo);
        Set<SchemaElement> metrics = chatQueryDataReq.getMetrics();
        if (CollectionUtils.isEmpty(oriFields) || CollectionUtils.isEmpty(metrics)) {
            return false;
        }
        List<String> metricNames =
                metrics.stream().map(SchemaElement::getName).collect(Collectors.toList());
        return !oriFields.containsAll(metricNames);
    }

    private String replaceFilters(ChatQueryDataReq queryData, SemanticParseInfo parseInfo,
            DataSetSchema dataSetSchema) {
        String correctorSql = parseInfo.getSqlInfo().getCorrectedS2SQL();
        log.info("correctorSql before replacing:{}", correctorSql);
        // get where filter and having filter
        List<FieldExpression> whereExpressionList =
                SqlSelectHelper.getWhereExpressions(correctorSql);

        // replace where filter
        List<Expression> addWhereConditions = new ArrayList<>();
        Set<String> removeWhereFieldNames =
                updateFilters(whereExpressionList, queryData.getDimensionFilters(),
                        parseInfo.getDimensionFilters(), addWhereConditions);

        Map<String, Map<String, String>> filedNameToValueMap = new HashMap<>();
        Set<String> removeDataFieldNames = updateDateInfo(queryData, parseInfo, dataSetSchema,
                filedNameToValueMap, whereExpressionList, addWhereConditions);
        removeWhereFieldNames.addAll(removeDataFieldNames);

        correctorSql = SqlReplaceHelper.replaceValue(correctorSql, filedNameToValueMap);
        correctorSql = SqlRemoveHelper.removeWhereCondition(correctorSql, removeWhereFieldNames);

        // replace having filter
        List<FieldExpression> havingExpressionList =
                SqlSelectHelper.getHavingExpressions(correctorSql);
        List<Expression> addHavingConditions = new ArrayList<>();
        Set<String> removeHavingFieldNames =
                updateFilters(havingExpressionList, queryData.getDimensionFilters(),
                        parseInfo.getDimensionFilters(), addHavingConditions);
        correctorSql = SqlReplaceHelper.replaceHavingValue(correctorSql, new HashMap<>());
        correctorSql = SqlRemoveHelper.removeHavingCondition(correctorSql, removeHavingFieldNames);

        correctorSql = SqlAddHelper.addWhere(correctorSql, addWhereConditions);
        correctorSql = SqlAddHelper.addHaving(correctorSql, addHavingConditions);
        log.info("correctorSql after replacing:{}", correctorSql);
        return correctorSql;
    }

    private String replaceMetrics(SemanticParseInfo parseInfo, SchemaElement metric) {
        List<String> oriMetrics = parseInfo.getMetrics().stream().map(SchemaElement::getName)
                .collect(Collectors.toList());
        String correctorSql = parseInfo.getSqlInfo().getCorrectedS2SQL();
        log.info("before replaceMetrics:{}", correctorSql);
        log.info("filteredMetrics:{},metrics:{}", oriMetrics, metric);
        Map<String, Pair<String, String>> fieldMap = new HashMap<>();
        if (!CollectionUtils.isEmpty(oriMetrics) && !oriMetrics.contains(metric.getName())) {
            fieldMap.put(oriMetrics.get(0), Pair.of(metric.getName(), metric.getDefaultAgg()));
            correctorSql = SqlReplaceHelper.replaceAggFields(correctorSql, fieldMap);
        }
        log.info("after replaceMetrics:{}", correctorSql);
        return correctorSql;
    }

    private QueryResult doExecution(SemanticQueryReq semanticQueryReq, String queryMode, User user)
            throws Exception {
        SemanticQueryResp queryResp = semanticLayerService.queryByReq(semanticQueryReq, user);
        QueryResult queryResult = new QueryResult();

        if (queryResp != null) {
            queryResult.setQueryAuthorization(queryResp.getQueryAuthorization());
            queryResult.setQuerySql(queryResp.getSql());
            queryResult.setQueryResults(queryResp.getResultList());
            queryResult.setQueryColumns(queryResp.getColumns());
        } else {
            queryResult.setQueryResults(new ArrayList<>());
            queryResult.setQueryColumns(new ArrayList<>());
        }

        queryResult.setQueryMode(queryMode);
        queryResult.setQueryState(QueryState.SUCCESS);
        return queryResult;
    }

    private Set<String> updateDateInfo(ChatQueryDataReq queryData, SemanticParseInfo parseInfo,
            DataSetSchema dataSetSchema, Map<String, Map<String, String>> filedNameToValueMap,
            List<FieldExpression> fieldExpressionList, List<Expression> addConditions) {
        Set<String> removeFieldNames = new HashSet<>();
        if (Objects.isNull(queryData.getDateInfo())) {
            return removeFieldNames;
        }
        if (queryData.getDateInfo().getUnit() > 1) {
            queryData.getDateInfo()
                    .setStartDate(DateUtils.getBeforeDate(queryData.getDateInfo().getUnit() + 1));
            queryData.getDateInfo().setEndDate(DateUtils.getBeforeDate(0));
        }
        SchemaElement partitionDimension = dataSetSchema.getPartitionDimension();
        // startDate equals to endDate
        for (FieldExpression fieldExpression : fieldExpressionList) {
            if (partitionDimension.getName().equals(fieldExpression.getFieldName())) {
                // first remove,then add
                removeFieldNames.add(partitionDimension.getName());
                GreaterThanEquals greaterThanEquals = new GreaterThanEquals();
                addTimeFilters(queryData.getDateInfo().getStartDate(), greaterThanEquals,
                        addConditions, partitionDimension);
                MinorThanEquals minorThanEquals = new MinorThanEquals();
                addTimeFilters(queryData.getDateInfo().getEndDate(), minorThanEquals, addConditions,
                        partitionDimension);
                break;
            }
        }
        for (FieldExpression fieldExpression : fieldExpressionList) {
            for (QueryFilter queryFilter : queryData.getDimensionFilters()) {
                if (queryFilter.getOperator().equals(FilterOperatorEnum.LIKE)
                        && FilterOperatorEnum.LIKE.getValue()
                                .equalsIgnoreCase(fieldExpression.getOperator())) {
                    Map<String, String> replaceMap = new HashMap<>();
                    String preValue = fieldExpression.getFieldValue().toString();
                    String curValue = queryFilter.getValue().toString();
                    if (preValue.startsWith("%")) {
                        curValue = "%" + curValue;
                    }
                    if (preValue.endsWith("%")) {
                        curValue = curValue + "%";
                    }
                    replaceMap.put(preValue, curValue);
                    filedNameToValueMap.put(fieldExpression.getFieldName(), replaceMap);
                    break;
                }
            }
        }
        parseInfo.setDateInfo(queryData.getDateInfo());
        return removeFieldNames;
    }

    private <T extends ComparisonOperator> void addTimeFilters(String date, T comparisonExpression,
            List<Expression> addConditions, SchemaElement partitionDimension) {
        Column column = new Column(partitionDimension.getName());
        StringValue stringValue = new StringValue(date);
        comparisonExpression.setLeftExpression(column);
        comparisonExpression.setRightExpression(stringValue);
        addConditions.add(comparisonExpression);
    }

    private Set<String> updateFilters(List<FieldExpression> fieldExpressionList,
            Set<QueryFilter> metricFilters, Set<QueryFilter> contextMetricFilters,
            List<Expression> addConditions) {
        Set<String> removeFieldNames = new HashSet<>();
        if (CollectionUtils.isEmpty(metricFilters)) {
            return removeFieldNames;
        }

        for (QueryFilter dslQueryFilter : metricFilters) {
            for (FieldExpression fieldExpression : fieldExpressionList) {
                if (fieldExpression.getFieldName() != null
                        && fieldExpression.getFieldName().contains(dslQueryFilter.getName())) {
                    removeFieldNames.add(dslQueryFilter.getName());
                    handleFilter(dslQueryFilter, contextMetricFilters, addConditions);
                    break;
                }
            }
        }
        return removeFieldNames;
    }

    private void handleFilter(QueryFilter dslQueryFilter, Set<QueryFilter> contextMetricFilters,
            List<Expression> addConditions) {
        FilterOperatorEnum operator = dslQueryFilter.getOperator();

        if (operator == FilterOperatorEnum.IN) {
            addWhereInFilters(dslQueryFilter, new InExpression(), contextMetricFilters,
                    addConditions);
        } else {
            ComparisonOperator expression = FilterOperatorEnum.createExpression(operator);
            if (Objects.nonNull(expression)) {
                addWhereFilters(dslQueryFilter, expression, contextMetricFilters, addConditions);
            }
        }
    }

    // add in condition to sql where condition
    private void addWhereInFilters(QueryFilter dslQueryFilter, InExpression inExpression,
            Set<QueryFilter> contextMetricFilters, List<Expression> addConditions) {
        Column column = new Column(dslQueryFilter.getName());
        ParenthesedExpressionList parenthesedExpressionList = new ParenthesedExpressionList<>();
        List<String> valueList =
                JsonUtil.toList(JsonUtil.toString(dslQueryFilter.getValue()), String.class);
        if (CollectionUtils.isEmpty(valueList)) {
            return;
        }
        valueList.forEach(o -> {
            StringValue stringValue = new StringValue(o);
            parenthesedExpressionList.add(stringValue);
        });
        inExpression.setLeftExpression(column);
        inExpression.setRightExpression(parenthesedExpressionList);
        addConditions.add(inExpression);
        contextMetricFilters.forEach(o -> {
            if (o.getName().equals(dslQueryFilter.getName())) {
                o.setValue(dslQueryFilter.getValue());
                o.setOperator(dslQueryFilter.getOperator());
            }
        });
    }

    // add where filter
    private void addWhereFilters(QueryFilter dslQueryFilter,
            ComparisonOperator comparisonExpression, Set<QueryFilter> contextMetricFilters,
            List<Expression> addConditions) {
        String columnName = dslQueryFilter.getName();
        if (StringUtils.isNotBlank(dslQueryFilter.getFunction())) {
            columnName = dslQueryFilter.getFunction() + "(" + dslQueryFilter.getName() + ")";
        }
        if (Objects.isNull(dslQueryFilter.getValue())) {
            return;
        }
        Column column = new Column(columnName);
        comparisonExpression.setLeftExpression(column);
        if (StringUtils.isNumeric(dslQueryFilter.getValue().toString())) {
            LongValue longValue =
                    new LongValue(Long.parseLong(dslQueryFilter.getValue().toString()));
            comparisonExpression.setRightExpression(longValue);
        } else {
            StringValue stringValue = new StringValue(dslQueryFilter.getValue().toString());
            comparisonExpression.setRightExpression(stringValue);
        }
        addConditions.add(comparisonExpression);
        contextMetricFilters.forEach(o -> {
            if (o.getName().equals(dslQueryFilter.getName())) {
                o.setValue(dslQueryFilter.getValue());
                o.setOperator(dslQueryFilter.getOperator());
            }
        });
    }

    private void mergeParseInfo(SemanticParseInfo parseInfo, ChatQueryDataReq queryData) {
        if (Objects.nonNull(queryData.getDateInfo())) {
            parseInfo.setDateInfo(queryData.getDateInfo());
        }
        if (LLMSqlQuery.QUERY_MODE.equals(parseInfo.getQueryMode())) {
            return;
        }
        if (!CollectionUtils.isEmpty(queryData.getDimensions())) {
            parseInfo.setDimensions(queryData.getDimensions());
        }
        if (!CollectionUtils.isEmpty(queryData.getMetrics())) {
            parseInfo.setMetrics(queryData.getMetrics());
        }
        if (!CollectionUtils.isEmpty(queryData.getDimensionFilters())) {
            parseInfo.setDimensionFilters(queryData.getDimensionFilters());
        }
        if (!CollectionUtils.isEmpty(queryData.getMetricFilters())) {
            parseInfo.setMetricFilters(queryData.getMetricFilters());
        }

        parseInfo.setSqlInfo(new SqlInfo());
    }

    private void validFilter(Set<QueryFilter> filters) {
        Iterator<QueryFilter> iterator = filters.iterator();
        while (iterator.hasNext()) {
            QueryFilter queryFilter = iterator.next();
            Object queryFilterValue = queryFilter.getValue();
            if (Objects.isNull(queryFilterValue)) {
                iterator.remove();
                continue;
            }
            List<String> collection = new ArrayList<>();
            if (queryFilterValue instanceof List) {
                collection.addAll((List) queryFilterValue);
            } else if (queryFilterValue instanceof String) {
                collection.add((String) queryFilterValue);
            }
            if (FilterOperatorEnum.IN.equals(queryFilter.getOperator())
                    && CollectionUtils.isEmpty(collection)) {
                iterator.remove();
            }
        }
    }

    @Override
    public Object queryDimensionValue(DimensionValueReq dimensionValueReq, User user) {
        Integer agentId = dimensionValueReq.getAgentId();
        Agent agent = agentService.getAgent(agentId);
        dimensionValueReq.setDataSetIds(agent.getDataSetIds());
        return semanticLayerService.queryDimensionValue(dimensionValueReq, user);
    }

   /* @Override
    public List<ChatPaseAndExecuteResp> parseAndExecuteEncapsulation(
            List<ChatPaseAndExecuteReq> chatPaseAndExecuteReqList, User user) {

        // List<ChatPaseAndExecuteResp> chatPaseAndExecuteRespList = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(7);
        List<CompletableFuture<ChatPaseAndExecuteResp>> futures = new ArrayList<>();
        List<DictDO> dictDOS = dictService.getDictDOList();
        dictDOS = dictDOS.stream()
                .filter(dictDO -> dictDO.getType().equalsIgnoreCase("queyChatAgent"))
                .collect(Collectors.toList());
        for (ChatPaseAndExecuteReq chatPaseAndExecuteReq : chatPaseAndExecuteReqList) {
            List<DictDO> finalDictDOS = dictDOS;
            CompletableFuture<ChatPaseAndExecuteResp> future = CompletableFuture.supplyAsync(() -> {
                ChatPaseAndExecuteResp chatPaseAndExecuteResp = new ChatPaseAndExecuteResp();
                chatPaseAndExecuteResp.setTheme(chatPaseAndExecuteReq.getTheme());
                chatPaseAndExecuteResp.setQuery(chatPaseAndExecuteReq.getQuery());
                ChatParseReq chatParseReq = new ChatParseReq();
                chatParseReq.setUser(user);
                chatParseReq.setQueryText(chatPaseAndExecuteReq.getQuery());
                Optional<DictDO> dictDOOption = finalDictDOS.stream().filter(
                        e -> e.getLabel().equalsIgnoreCase(chatPaseAndExecuteReq.getTheme()))
                        .findFirst();
                if (!dictDOOption.isPresent()) {
                    chatPaseAndExecuteResp.setQueryState(QueryState.INVALID);
                    chatPaseAndExecuteResp.setErrorMsg("未找到该主题的助理配置");
                    // chatPaseAndExecuteRespList.add(chatPaseAndExecuteResp);
                    return chatPaseAndExecuteResp;
                }
                chatParseReq.setAgentId(Integer.parseInt(dictDOOption.get().getValue()));
                List<ChatDO> chaDos = chatManageService.getAll(user.getName(),
                        Integer.parseInt(dictDOOption.get().getValue()));
                if (!CollectionUtils.isEmpty(chaDos)) {
                    Long chatId = chaDos.get(0).getChatId();
                    chatParseReq.setChatId(Integer.parseInt(chatId.toString()));
                } else {
                    Long chatId = chatManageService.addChat(user, "新问答对话",
                            Integer.parseInt(dictDOOption.get().getValue()));
                    chatParseReq.setChatId(Integer.parseInt(chatId.toString()));
                }
                List<SearchResult> searchResults = search(chatParseReq);
               if(searchResults!=null&&searchResults.size()==1&&searchResults.get(0).isComplete()){
                   chatParseReq.setDataSetId(searchResults.get(0).getDataSetId());
               }
                QueryResult queryResult = parseAndExecute(chatParseReq);
                if (Objects.nonNull(queryResult)) {
                    try {
                        BeanUtils.copyProperties(chatPaseAndExecuteResp, queryResult);
                    } catch (IllegalAccessException e) {
                        chatPaseAndExecuteResp.setQueryState(QueryState.INVALID);
                        chatPaseAndExecuteResp.setErrorMsg("查询失败");
                        e.printStackTrace();
                    } catch (InvocationTargetException e) {
                        chatPaseAndExecuteResp.setQueryState(QueryState.INVALID);
                        chatPaseAndExecuteResp.setErrorMsg("查询失败");
                        e.printStackTrace();
                    }
                }
                return chatPaseAndExecuteResp;
            }, executor);
            futures.add(future);
        }


        CompletableFuture<Void> allFutures =
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        // 阻塞等待所有任务结束
        allFutures.join();
        List<ChatPaseAndExecuteResp> results = futures.stream().map(CompletableFuture::join) // 直接
                                                                                             // join
                                                                                             // 获取结果
                .collect(Collectors.toList());
        // chatPaseAndExecuteRespList.addAll(results);
        return results;
    }*/


    @Override
    public List<ChatPaseAndExecuteResp> parseAndExecuteEncapsulation(
            List<ChatPaseAndExecuteReq> chatPaseAndExecuteReqList, User user) {

        List<DictDO> dictDOS = dictService.getDictDOList();
        dictDOS = dictDOS.stream()
                .filter(dictDO -> dictDO.getType().equalsIgnoreCase("queyChatAgent"))
                .collect(Collectors.toList());
       ExecutorService executor = Executors.newFixedThreadPool(
                Math.min(chatPaseAndExecuteReqList.size(), 7));
        try {
            List<DictDO> finalDictDOS = dictDOS;
            return chatPaseAndExecuteReqList.stream().map(req ->
                            CompletableFuture.supplyAsync(() -> processSingleRequest(req, finalDictDOS, user), executor))
                    .collect(Collectors.collectingAndThen(Collectors.toList(), futures -> {
                        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
                        return futures.stream().map(CompletableFuture::join)
                                .collect(Collectors.toList());
                    }));
        } finally {
            executor.shutdown();
        }
       /* List<ChatPaseAndExecuteResp> respList = new ArrayList<>();
        for (ChatPaseAndExecuteReq req : chatPaseAndExecuteReqList){
            ChatPaseAndExecuteResp resp = processSingleRequest(req, dictDOS, user);
            respList.add(resp);
         }
        return respList;*/
    }

    private ChatPaseAndExecuteResp processSingleRequest(
            ChatPaseAndExecuteReq req, List<DictDO> dictDOS, User user) {
        ChatPaseAndExecuteResp resp = new ChatPaseAndExecuteResp();
        resp.setTheme(req.getTheme());
        resp.setQuery(req.getQuery());

        ChatParseReq chatParseReq = new ChatParseReq();
        chatParseReq.setUser(user);
        chatParseReq.setQueryText(req.getQuery());

        Optional<DictDO> dictDOOption = dictDOS.stream()
                .filter(e -> e.getLabel().equalsIgnoreCase(req.getTheme()))
                .findFirst();
        if (!dictDOOption.isPresent()) {
            resp.setQueryState(QueryState.INVALID);
            resp.setErrorMsg("未找到该主题的助理配置");
            return resp;
        }

        Integer agentId = Integer.parseInt(dictDOOption.get().getValue());
        chatParseReq.setAgentId(agentId);
        Long chatId = chatManageService.addChat(user, req.getTheme() != null ? req.getTheme() : "问答对话", agentId);
        chatParseReq.setChatId(Integer.parseInt(chatId.toString()));

        List<SearchResult> searchResults = search(chatParseReq);
        if (searchResults != null && searchResults.size() == 1 && searchResults.get(0).isComplete()) {
            chatParseReq.setDataSetId(searchResults.get(0).getDataSetId());
        }

        QueryResult queryResult = parseAndExecute(chatParseReq);
        if (Objects.nonNull(queryResult)) {
            try {
                BeanUtils.copyProperties(resp, queryResult);
            } catch (IllegalAccessException | InvocationTargetException e) {
                resp.setQueryState(QueryState.INVALID);
                resp.setErrorMsg("查询失败");
                log.error("parseAndExecuteEncapsulation copyProperties error, query={}", req.getQuery(), e);
            }
        }
        return resp;
    }

    private synchronized Integer getOrCreateChatId(User user, Integer agentId) {
        List<ChatDO> chaDos = chatManageService.getAll(user.getName(), agentId);
        if (!CollectionUtils.isEmpty(chaDos)) {
            return Integer.parseInt(chaDos.get(0).getChatId().toString());
        }
        Long chatId = chatManageService.addChat(user, "新问答对话", agentId);
        return Integer.parseInt(chatId.toString());
    }

    public void saveQueryResult(ChatExecuteReq chatExecuteReq, QueryResult queryResult) {
        // The history record only retains the query result of the first parse
        if (chatExecuteReq.getParseId() > 1) {
            return;
        }
        chatManageService.saveQueryResult(chatExecuteReq, queryResult);
    }


    @Override
    public QueryResult executeNoLimit(Long queryId) {
        ChatQueryDO chatQueryDO = chatManageService.getChatQueryDO(queryId);
        if(chatQueryDO==null){
            return null;
        }
        ChatExecuteReq chatExecuteReq = new ChatExecuteReq();
        chatExecuteReq.setChatId(Integer.parseInt(String.valueOf(chatQueryDO.getChatId())));
        chatExecuteReq.setQueryId(queryId);
        chatExecuteReq.setQueryText(chatQueryDO.getQueryText());
        chatExecuteReq.setAgentId(chatQueryDO.getAgentId());
        chatExecuteReq.setParseId(1);
        chatExecuteReq.setUser(User.getDefaultUser());
        QueryResult queryResult = new QueryResult();
        ExecuteContext executeContext = buildExecuteContext(chatExecuteReq);
        executeContext.setIsLimit(false);
        //根据不同的模式，选择不同的执行类
        for (ChatQueryExecutor chatQueryExecutor : chatQueryExecutors) {
            if (chatQueryExecutor.accept(executeContext)) {
                queryResult = chatQueryExecutor.execute(executeContext);
                if (queryResult != null) {
                    break;
                }
            }
        }

        executeContext.setResponse(queryResult);
        if (queryResult != null) {
            for (ExecuteResultProcessor processor : executeResultProcessors) {
                if (processor.accept(executeContext)) {
                    processor.process(executeContext);
                }
            }
           // saveQueryResult(chatExecuteReq, queryResult);
        }
        ObjectMapper mapper = new ObjectMapper();
        List<Map<String, Object>> resultList = queryResult.getQueryColumns().stream()
                .map(bean -> mapper.convertValue(bean, new TypeReference<Map<String, Object>>() {}))
                .collect(Collectors.toList());

        List<Map<String, Object>> completedFields = UnitCompletionHelper.completeFieldUnits(resultList);
        List<QueryColumn> beanList = completedFields.stream()
                .map(map -> mapper.convertValue(map, QueryColumn.class))
                .collect(Collectors.toList());
        // 使用补全后的字段
        queryResult.setQueryColumns(beanList);

       return  queryResult;

    }

    @Override
    public void exportExcel(Long queryId,QueryResult queryResult, HttpServletResponse response){
        if (queryResult == null) {
            try {
                response.setContentType("text/plain;charset=UTF-8");
                response.getWriter().write("查询结果不存在，queryId: " + queryId);
            } catch (Exception e) {
                log.error("写入错误信息失败", e);
            }
            return;
        }
        // 2. 执行导出
        exportService.exportQueryResult(queryResult, response);
    }
}
