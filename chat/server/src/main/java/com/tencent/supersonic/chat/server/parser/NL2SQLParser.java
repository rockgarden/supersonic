package com.tencent.supersonic.chat.server.parser;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONException;
import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.agent.AgentToolType;
import com.tencent.supersonic.chat.server.agent.DatasetTool;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.util.QueryReqConverter;
import com.tencent.supersonic.common.config.EmbeddingConfig;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.common.pojo.enums.FilterOperatorEnum;
import com.tencent.supersonic.common.service.impl.ExemplarServiceImpl;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.enums.MapModeEnum;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilter;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import com.tencent.supersonic.headless.api.pojo.response.MapResp;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.api.pojo.response.DataSetResp;
import com.tencent.supersonic.headless.api.pojo.response.SubQuestionGroup;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.server.facade.service.ChatLayerService;
import com.tencent.supersonic.headless.server.service.DataSetService;
import com.tencent.supersonic.headless.server.utils.ModelConfigHelper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.Response;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import org.springframework.beans.BeanUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_SHOW_COUNT;

@Slf4j
public class NL2SQLParser implements ChatQueryParser {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY_MULTI_TURN = "REWRITE_MULTI_TURN";
    public static final String APP_KEY_QUERY_DECOMPOSE = QueryNLReq.APP_KEY_QUERY_DECOMPOSE;
    /** 拆解必要性前置判定场景：拆解计划前先判定问题是否真的需要多数据集 / 多步拆解 */
    public static final String APP_KEY_DECOMPOSE_NECESSITY = "QUERY_DECOMPOSE_NECESSITY";
    /** 意图识别与需求分析前置场景：区分非数据查询、提取原子需求、按需求做数据集覆盖三态判定 */
    public static final String APP_KEY_INTENT_ANALYSIS = "INTENT_ANALYSIS";
    private static final int MAX_DECOMPOSE_DATASETS = 8;
    private static final int MAX_DECOMPOSE_SUBQUESTIONS = 8;
    private static final int MAX_DECOMPOSE_QUESTION_LENGTH = 2000;
    private static final int MAX_DECOMPOSE_PROMPT_LENGTH = 12000;
    private static final long MAX_DECOMPOSE_TIMEOUT_SECONDS = 30L;
    private static final int MAX_INTENT_ANALYSIS_PROMPT_LENGTH = 4000;
    private static final long MAX_INTENT_ANALYSIS_TIMEOUT_SECONDS = 15L;
    /** 意图/需求模型相关阈值：低于该分数（且非 fallback）的候选不作为 SUPPORTED 依据，归入 UNCERTAIN。 */
    private static final double INTENT_LOW_SCORE_THRESHOLD = 60.0;

    /**
     * 无明确匹配证据的分数上限（对应数据集匹配 prompt 的 0~19 档"没有明确相关依据"）。
     * 需求判定：候选最高分不高于该值时，视为在已检查的授权范围内无可用数据集 → UNSUPPORTED。
     */
    private static final double INTENT_NO_MATCH_SCORE_THRESHOLD = 20.0;
    private static final String QUERY_DECOMPOSE_INSTRUCTION = ""
            + "将用户问题拆解成可独立查询的子问题。只返回 JSON 数组，每项包含从 1 开始连续编号的 id、dataSetId、"
            + "rewrittenQuestion；依赖项可包含 dependsOn（前序子问题 id）和 dependencySlot，"
            + "dependsOn 必须是整数或 null，禁止使用数组；不能输出 []；"
            + "rewrittenQuestion 中依赖占位符必须且只能使用 {{slot}}，禁止使用 {{1}}、{{2}} 等编号占位符；"
            + "dependencySlot 必须填写上游查询结果中真实存在的列名，例如 page、页面；"
            + "仅当后续问题确实需要上游结果且对应相同业务字段时才设置依赖；互不相关的问题必须独立查询。"
            + "完整覆盖用户提出的每一个独立问题，不得只拆解其中一部分。"
            + "只能使用候选数据集，"
            + "保留用户的指标、过滤、时间、粒度和语言，不补造条件或字段。"
            + "\n用户问题：{{question}}\n候选数据集：\n{{candidate_datasets}}\nJSON：";
    private static final int MAX_DECOMPOSE_NECESSITY_PROMPT_LENGTH = 4000;
    private static final long MAX_DECOMPOSE_NECESSITY_TIMEOUT_SECONDS = 15L;
    private static final Pattern URL_PATTERN =
            Pattern.compile("(?i)\\bhttps?://[a-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+");
    private static final String DECOMPOSE_NECESSITY_INSTRUCTION = ""
            + "#任务：判断完整用户请求是否需要拆成多个查询步骤。逐项检查用户要求，不得忽略任何部分。"
            + "\n#规则："
            + "\n1. 多个需要分别查询的独立问题，即使不合并结果，或后续查询依赖前一查询结果，返回 true。"
            + "\n2. 仅当可以确认现有普通解析能用一个数据集的一次查询覆盖全部要求时，返回 false。"
            + "同一数据集的多个指标、筛选条件或时间范围若可在一次查询中完成，不应仅因项目数量而拆解。"
            + "\n3. 无法确认完整覆盖、候选缺失或字段是否支持时返回 true。"
            + "候选分数仅表示相关性，不代表低分数据集无关或候选已完整。"
            + "\n4. 不得虚构数据集、字段或跨数据集 JOIN；判断需要拆解不代表系统能够合并或完成该请求。"
            + "\n5. 只返回 JSON：{\"needs_decompose\": true或false, \"reason\": \"简述覆盖的要求和判断依据\"}。"
            + "\n用户问题：{{question}}\n候选数据集：\n{{candidate_datasets}}\nJSON：";
    private static final String INTENT_ANALYSIS_INSTRUCTION = ""
            + "#任务：判断用户输入是否为数据查询类问题，若是则将其拆解为可独立满足的原子需求清单。"
            + "\n#规则："
            + "\n1. 数据查询指需要基于现有数据集指标、维度、字段计算或筛选得到答案的问题；普通闲聊、问候、无关内容归为 NON_DATA_QUERY。"
            + "\n2. 无法确认是否为数据查询（如措辞含糊、缺少主体）时返回 intent=UNCERTAIN，不要猜测。"
            + "\n3. 数据查询必须拆成原子需求，每项需求包含：id（从 1 开始连续编号）、source（原文中非重复连续子串，禁止拼凑或编造）、description（该需求的完整描述）。"
            + "\n4. 只返回 JSON：{\"intent\": \"DATA_QUERY\"或\"NON_DATA_QUERY\"或\"UNCERTAIN\","
            + " \"requirements\": [{\"id\": 1, \"source\": \"原文子串\", \"description\": \"需求描述\"}], \"reason\": \"简述判断依据\"}。"
            + "\n用户输入：{{question}}\nJSON：";
    private static final String REWRITE_MULTI_TURN_INSTRUCTION = ""
            + "#Role: You are a data product manager experienced in data requirements."
            + "#Task: Your will be provided with current and history questions asked by a user,"
            + "along with their mapped schema elements(metric, dimension and value),"
            + "please try understanding the semantics and rewrite a question." + "#Rules: "
            + "1.ALWAYS keep relevant entities, metrics, dimensions, values and date ranges."
            + "2.ONLY respond with the rewritten question."
            + "#Current Question: {{current_question}}"
            + "#Current Mapped Schema: {{current_schema}}"
            + "#History Question: {{history_question}}"
            + "#History Mapped Schema: {{history_schema}}" + "#History SQL: {{history_sql}}"
            + "#Rewritten Question: ";

    public NL2SQLParser() {
        ChatAppManager.register(APP_KEY_MULTI_TURN,
                ChatApp.builder().prompt(REWRITE_MULTI_TURN_INSTRUCTION).name("多轮对话改写")
                        .appModule(AppModule.CHAT).description("通过大模型根据历史对话来改写本轮对话").enable(false)
                        .build());
        ChatAppManager.register(APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().prompt(QUERY_DECOMPOSE_INSTRUCTION).name("多数据集问题拆解")
                        .appModule(AppModule.CHAT)
                        .description("将问题拆解为绑定数据集的独立语义子问题").enable(false).build());
        ChatAppManager.register(APP_KEY_DECOMPOSE_NECESSITY,
                ChatApp.builder().prompt(DECOMPOSE_NECESSITY_INSTRUCTION).name("拆解必要性判定")
                        .appModule(AppModule.CHAT)
                        .description("拆解计划前先用LLM判断问题是否真的需要多数据集/多步拆解").enable(false).build());
        ChatAppManager.register(APP_KEY_INTENT_ANALYSIS,
                ChatApp.builder().prompt(INTENT_ANALYSIS_INSTRUCTION).name("意图与需求分析")
                        .appModule(AppModule.CHAT)
                        .description("前置识别非数据查询、提取原子需求并按需求判定数据集覆盖")
                        .enable(false).build());
    }

    public boolean accept(ParseContext parseContext) {
        return parseContext.enableNL2SQL();
    }

    public void parseOriginal(ParseContext parseContext) {
        if (tryDecompose(parseContext)) {
            return;
        }
        List<SemanticParseInfo> allParses = Lists.newArrayList();
        // first go with rule-based parsers unless the user has already selected one parse.
        if (Objects.isNull(parseContext.getRequest().getSelectedParse())) {
            QueryNLReq queryNLReq = QueryReqConverter.buildQueryNLReq(parseContext);
            queryNLReq.setText2SQLType(Text2SQLType.ONLY_RULE);
            if (parseContext.enableLLM()) {
                queryNLReq.setText2SQLType(Text2SQLType.NONE);
            }

            // for every requested dataSet, recursively invoke rule-based parser with different
            // mapModes
            Set<Long> requestedDatasets = queryNLReq.getDataSetIds();
            List<SemanticParseInfo> candidateParses = Lists.newArrayList();
            StringBuilder errMsg = new StringBuilder();
            for (Long datasetId : requestedDatasets) {
                queryNLReq.setDataSetIds(Collections.singleton(datasetId));
                ChatParseResp parseResp = new ChatParseResp(parseContext.getRequest().getQueryId());
                for (MapModeEnum mode : Lists.newArrayList(MapModeEnum.STRICT,
                        MapModeEnum.MODERATE)) {
                    queryNLReq.setMapModeEnum(mode);
                    doParse(queryNLReq, parseResp);
                }

                if (parseResp.getSelectedParses().isEmpty() && candidateParses.isEmpty()) {
                    queryNLReq.setMapModeEnum(MapModeEnum.LOOSE);
                    doParse(queryNLReq, parseResp);
                }

                if (parseResp.getSelectedParses().isEmpty()) {
                    errMsg.append(parseResp.getErrorMsg());
                    continue;
                }
                // for one dataset select the top 1 parse after sorting
                SemanticParseInfo.sort(parseResp.getSelectedParses());
                candidateParses.add(parseResp.getSelectedParses().get(0));
            }
            ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
            int parserShowCount =
                    Integer.parseInt(parserConfig.getParameterValue(PARSER_SHOW_COUNT));
            SemanticParseInfo.sort(candidateParses);
            candidateParses.sort(Comparator.comparingDouble(SemanticParseInfo::getScore).reversed());
            parseContext.getResponse().setSelectedParses(
                    candidateParses.subList(0, Math.min(parserShowCount, candidateParses.size())));
            allParses.addAll(candidateParses);
            if (parseContext.getResponse().getSelectedParses().isEmpty()) {
                parseContext.getResponse().setState(ParseResp.ParseState.FAILED);
                parseContext.getResponse().setErrorMsg(errMsg.toString());
            }
        }

        List<DataSetSchema> originalSimilarDataSets = null;
        for (SemanticParseInfo p : allParses) {
            if (!CollectionUtils.isEmpty(p.getSimilarDataSets())) {
                originalSimilarDataSets = p.getSimilarDataSets();
                break;
            }
        }
        if (CollectionUtils.isEmpty(originalSimilarDataSets)
                && CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses())) {
            for (SemanticParseInfo p : parseContext.getResponse().getSelectedParses()) {
                if (!CollectionUtils.isEmpty(p.getSimilarDataSets())) {
                    originalSimilarDataSets = p.getSimilarDataSets();
                    break;
                }
            }
        }

        // next go with llm-based parsers unless LLM is disabled or use feedback is needed.
        if (parseContext.needLLMParse() && !parseContext.needFeedback()) {
            // either the user or the system selects one parse from the candidate parses.
            /*if (Objects.isNull(parseContext.getRequest().getSelectedParse())
                    && parseContext.getResponse().getSelectedParses().isEmpty()) {
                return;
            }*/

            QueryNLReq queryNLReq = QueryReqConverter.buildQueryNLReq(parseContext);
            queryNLReq.setText2SQLType(Text2SQLType.LLM_OR_RULE);
            SemanticParseInfo userSelectParse = parseContext.getRequest().getSelectedParse();
            queryNLReq.setSelectedParseInfo(Objects.nonNull(userSelectParse) ? userSelectParse
                    : (CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses())
                            ? parseContext.getResponse().getSelectedParses().get(0) : null));
            parseContext.setResponse(newRespPreservingIntent(parseContext.getResponse()));

            rewriteMultiTurn(parseContext, queryNLReq);
            addDynamicExemplars(parseContext, queryNLReq);
            doParse(queryNLReq, parseContext.getResponse());

            // try again with all semantic fields passed to LLM
            if (parseContext.getResponse().getState().equals(ParseResp.ParseState.FAILED)) {
                queryNLReq.setSelectedParseInfo(null);
                queryNLReq.setMapModeEnum(MapModeEnum.ALL);
                doParse(queryNLReq, parseContext.getResponse());
            }
        }

        if (CollectionUtils.isNotEmpty(originalSimilarDataSets)) {
            if (CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses())) {
                for (SemanticParseInfo parse : parseContext.getResponse().getSelectedParses()) {
                    if (CollectionUtils.isEmpty(parse.getSimilarDataSets())) {
                        parse.setSimilarDataSets(originalSimilarDataSets);
                    }
                }
            }
            parseContext.getResponse().setSimilarDataSets(originalSimilarDataSets);
        } else if (CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses())
                && CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses().get(0).getSimilarDataSets())) {
            parseContext.getResponse().setSimilarDataSets(
                    parseContext.getResponse().getSelectedParses().get(0).getSimilarDataSets());
        }

        parseContext.getResponse().setAllParses(allParses);

    }


    @Override
    public void parse(ParseContext parseContext) {
      if (tryIntentAnalysis(parseContext)) {
          // INTENT_ANALYSIS 拦截至此：非数据查询或完全超出数据范围，不再进入解析流程
          return;
      }
      if(parseContext.isAgentEnabled()) {
         parseAgent(parseContext);
      }else{
          parseOriginal(parseContext);
      }
      attachPendingSubQuestions(parseContext);
      if (StringUtils.isNotBlank(parseContext.getDecompositionWarning())) {
          parseContext.getResponse().setDecompositionWarning(parseContext.getDecompositionWarning());
      }
      IntentDecision.BizStatus responseBizStatus = parseContext.getResponse().getBizStatus();
      boolean hasBizStatus = responseBizStatus != null
              && responseBizStatus != IntentDecision.BizStatus.NONE;
      if (StringUtils.isNotBlank(parseContext.getDecompositionWarning()) || hasBizStatus) {
          for (SemanticParseInfo parse : parseContext.getResponse().getSelectedParses()) {
              if (parse.getProperties() == null) {
                  parse.setProperties(new HashMap<>());
              }
              if (StringUtils.isNotBlank(parseContext.getDecompositionWarning())) {
                  parse.getProperties().put("decompositionWarning",
                          parseContext.getDecompositionWarning());
              }
              if (parseContext.getResponse().isDecompositionUncertain()) {
                  parse.getProperties().put("decompositionUncertain", true);
              }
              if (hasBizStatus) {
                  parse.getProperties().put("bizStatus", responseBizStatus.name());
              }
          }
      }
    }

    public void parseAgent(ParseContext parseContext) {
        if (tryDecompose(parseContext)) {
            return;
        }
        // 前置拆解映射已确认真实无匹配但拒答关闭（旁路）：直接以 FAILED 结束，
        // 避免在阶段 1 和阶段 2 重复执行 EmbeddingMapper + AgentDataSetMapper。
        if (parseContext.isNoMatchingDataSet()
                && parseContext.getResponse().getBizStatus() != IntentDecision.BizStatus.PARTIAL) {
            parseContext.setDecompositionWarning(null);
            parseContext.getResponse().setState(ParseResp.ParseState.FAILED);
            parseContext.getResponse().setErrorMsg("未找到与问题相关的数据集，已超出本助手的数据查询范围。");
            return;
        }
        List<SemanticParseInfo> allParses = Lists.newArrayList();
        if (Objects.isNull(parseContext.getRequest().getSelectedParse())) {
            SemanticParseInfo decomposeMatchedParse = parseContext.getDecomposeMatchedParse();
            if (parseContext.enableLLM() && decomposeMatchedParse != null
                    && CollectionUtils.isNotEmpty(decomposeMatchedParse.getElementMatches())) {
                log.info("Reusing QUERY_DECOMPOSE single-dataset mapping (dataSetId={}) "
                        + "in parseAgent Stage 1", decomposeMatchedParse.getDataSetId());
                parseContext.getResponse().setSelectedParses(
                        Lists.newArrayList(decomposeMatchedParse));
                allParses.add(decomposeMatchedParse);
            } else {
                QueryNLReq queryNLReq = QueryReqConverter.buildQueryNLReq(parseContext);
                queryNLReq.setText2SQLType(Text2SQLType.ONLY_RULE);
                if (parseContext.enableLLM()) {
                    queryNLReq.setText2SQLType(Text2SQLType.NONE);
                }
                Set<Long> requestedDatasets = queryNLReq.getDataSetIds();
                List<SemanticParseInfo> candidateParses = Lists.newArrayList();
                queryNLReq.setDataSetIds(requestedDatasets);
                ChatParseResp parseResp = new ChatParseResp(parseContext.getRequest().getQueryId());

                ParseResp initialParseResp = doParse(queryNLReq, parseResp);
                if (initialParseResp != null && initialParseResp.isNoMatchingDataSet()
                        && !hasPendingMultiTurnRewrite(parseContext)) {
                    if (shouldRejectNoMatchingDataset(parseContext.getAgent())
                            && applyOutOfScopeRejection(parseContext)) {
                        return;
                    }
                    if (parseContext.getResponse().getBizStatus() != IntentDecision.BizStatus.PARTIAL) {
                        parseContext.getResponse().setState(ParseResp.ParseState.FAILED);
                        parseContext.getResponse().setErrorMsg(StringUtils.defaultIfBlank(
                                initialParseResp.getErrorMsg(),
                                "未找到与问题相关的数据集，已超出本助手的数据查询范围。"));
                        return;
                    }
                }
                // for one dataset select the top 1 parse after sorting
                SemanticParseInfo.sort(parseResp.getSelectedParses());
                if(!parseResp.getSelectedParses().isEmpty()) {
                    candidateParses.add(parseResp.getSelectedParses().get(0));
                }
               // candidateParses.add(parseResp.getSelectedParses().get(0));
                ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
                int parserShowCount =
                        Integer.parseInt(parserConfig.getParameterValue(PARSER_SHOW_COUNT));
                SemanticParseInfo.sort(candidateParses);
                candidateParses.sort(Comparator.comparingDouble(SemanticParseInfo::getScore).reversed());
                parseContext.getResponse().setSelectedParses(
                        candidateParses.subList(0, Math.min(parserShowCount, candidateParses.size())));
                allParses.addAll(candidateParses);
                if (parseContext.getResponse().getSelectedParses().isEmpty()) {
                    parseContext.getResponse().setState(ParseResp.ParseState.FAILED);
                    parseContext.getResponse().setErrorMsg(parseResp.getErrorMsg());
                }
            }
        }

        List<DataSetSchema> agentSimilarDataSets = null;
        for (SemanticParseInfo p : allParses) {
            if (CollectionUtils.isNotEmpty(p.getSimilarDataSets())) {
                agentSimilarDataSets = p.getSimilarDataSets();
                break;
            }
        }
        if (CollectionUtils.isEmpty(agentSimilarDataSets)
                && CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses())) {
            for (SemanticParseInfo p : parseContext.getResponse().getSelectedParses()) {
                if (CollectionUtils.isNotEmpty(p.getSimilarDataSets())) {
                    agentSimilarDataSets = p.getSimilarDataSets();
                    break;
                }
            }
        }

        // next go with llm-based parsers unless LLM is disabled or use feedback is needed.
        if (parseContext.enableLLM() && !parseContext.needFeedback()) {
            // either the user or the system selects one parse from the candidate parses.
            /*if (Objects.isNull(parseContext.getRequest().getSelectedParse())
                    && parseContext.getResponse().getSelectedParses().isEmpty()) {
                return;
            }*/

            QueryNLReq queryNLReq = QueryReqConverter.buildQueryNLReq(parseContext);
            queryNLReq.setText2SQLType(Text2SQLType.LLM_OR_RULE);
            SemanticParseInfo userSelectParse = parseContext.getRequest().getSelectedParse();
            queryNLReq.setSelectedParseInfo(Objects.nonNull(userSelectParse) ? userSelectParse
                    : (CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses())
                            ? parseContext.getResponse().getSelectedParses().get(0) : null));
            if (Objects.isNull(userSelectParse)
                    && parseContext.getDecomposeMatchedParse() != null
                    && parseContext.getDecomposeMatchedParse().getDataSetId() != null) {
                queryNLReq.setDataSetIds(Collections.singleton(
                        parseContext.getDecomposeMatchedParse().getDataSetId()));
            }
            parseContext.setResponse(newRespPreservingIntent(parseContext.getResponse()));

            if (!parseContext.isSkipRewriteMultiTurn()) {
                rewriteMultiTurn(parseContext, queryNLReq);
            }
            addDynamicExemplars(parseContext, queryNLReq);
            ParseResp llmParseResp = doParse(queryNLReq, parseContext.getResponse());

            // Agent 路由确认真实无匹配数据集时，严禁触发 MapModeEnum.ALL 变相全量兜底
            if (llmParseResp != null && llmParseResp.isNoMatchingDataSet()) {
                if (parseContext.getDecomposeMatchedParse() == null
                        && shouldRejectNoMatchingDataset(parseContext.getAgent())) {
                    applyOutOfScopeRejection(parseContext);
                }
                return;
            }

            // try again with all semantic fields passed to LLM
            if (parseContext.getResponse().getState().equals(ParseResp.ParseState.FAILED)) {
                queryNLReq.setSelectedParseInfo(null);
                queryNLReq.setMapModeEnum(MapModeEnum.ALL);
                doParse(queryNLReq, parseContext.getResponse());
            }
        }

        if (CollectionUtils.isNotEmpty(agentSimilarDataSets)) {
            if (CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses())) {
                for (SemanticParseInfo parse : parseContext.getResponse().getSelectedParses()) {
                    if (CollectionUtils.isEmpty(parse.getSimilarDataSets())) {
                        parse.setSimilarDataSets(agentSimilarDataSets);
                    }
                }
            }
            parseContext.getResponse().setSimilarDataSets(agentSimilarDataSets);
        } else if (CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses())
                && CollectionUtils.isNotEmpty(parseContext.getResponse().getSelectedParses().get(0).getSimilarDataSets())) {
            parseContext.getResponse().setSimilarDataSets(
                    parseContext.getResponse().getSelectedParses().get(0).getSimilarDataSets());
        }

        parseContext.getResponse().setAllParses(allParses);

    }

    private ParseResp doParse(QueryNLReq req, ChatParseResp resp) {
        ChatLayerService chatLayerService = ContextUtils.getBean(ChatLayerService.class);
        ParseResp parseResp = chatLayerService.parse(req);
        if (parseResp.getState().equals(ParseResp.ParseState.COMPLETED)) {
            resp.getSelectedParses().addAll(parseResp.getSelectedParses());
        }
        resp.setState(parseResp.getState());
        resp.setParseTimeCost(parseResp.getParseTimeCost());
        resp.setErrorMsg(parseResp.getErrorMsg());
        return parseResp;
    }

    private boolean hasPendingMultiTurnRewrite(ParseContext parseContext) {
        if (!parseContext.enableLLM() || parseContext.isSkipRewriteMultiTurn()
                || parseContext.getAgent() == null
                || parseContext.getAgent().getChatAppConfig() == null) {
            return false;
        }
        ChatApp multiTurnApp = parseContext.getAgent().getChatAppConfig().get(APP_KEY_MULTI_TURN);
        return multiTurnApp != null && multiTurnApp.isEnable();
    }

    private ChatParseResp newRespPreservingIntent(ChatParseResp previous) {
        ChatParseResp next = new ChatParseResp(previous == null ? null : previous.getQueryId());
        if (previous != null) {
            next.setBizStatus(previous.getBizStatus());
            next.setAgentIntro(previous.getAgentIntro());
            next.setDataScopeIntro(previous.getDataScopeIntro());
            next.setRequirementCoverages(previous.getRequirementCoverages());
        }
        return next;
    }

    private void rewriteMultiTurn(ParseContext parseContext, QueryNLReq queryNLReq) {
        ChatApp chatApp = parseContext.getAgent().getChatAppConfig().get(APP_KEY_MULTI_TURN);
        if (Objects.isNull(chatApp) || !chatApp.isEnable()) {
            return;
        }

        List<QueryResp> historyQueries =
                getHistoryQueries(parseContext.getRequest().getChatId(), 1);
        if (historyQueries.isEmpty()) {
            return;
        }
        QueryResp lastQuery = historyQueries.get(0);
        SemanticParseInfo lastParseInfo = lastQuery.getParseInfos().get(0);
        String histSQL = lastParseInfo.getSqlInfo().getCorrectedS2SQL();
        if (StringUtils.isBlank(histSQL)) // 优化性能,如果问答不是chat bi 则无需重写，因为数据都不全
            return;

        ChatModelConfig modelConfig = chatApp.getChatModelId() == null ? null
                : ModelConfigHelper.getChatModelConfig(chatApp);
        if (chatApp.getChatModelId() == null || modelConfig == null
                || StringUtils.isBlank(modelConfig.getProvider())
                || StringUtils.isBlank(modelConfig.getBaseUrl())
                || StringUtils.isBlank(modelConfig.getModelName())
                || StringUtils.isBlank(chatApp.getPrompt())) {
            log.warn("REWRITE_MULTI_TURN skipped: enabled app has incomplete model configuration");
            return;
        }

        // derive mapping result of current question and parsing result of last question.
        ChatLayerService chatLayerService = ContextUtils.getBean(ChatLayerService.class);
        MapResp currentMapResult = chatLayerService.map(queryNLReq); // 优化性能 ,只有满足条件才mapping

        Long dataId = lastParseInfo.getDataSetId();
        String curtMapStr =
                generateSchemaPrompt(currentMapResult.getMapInfo().getMatchedElements(dataId));
        String histMapStr = generateSchemaPrompt(lastParseInfo.getElementMatches());

        Map<String, Object> variables = new HashMap<>();
        variables.put("current_question", currentMapResult.getQueryText());
        variables.put("current_schema", curtMapStr);
        variables.put("history_question", lastQuery.getQueryText());
        variables.put("history_schema", histMapStr);
        variables.put("history_sql", histSQL);

        Prompt prompt = PromptTemplate.from(chatApp.getPrompt()).apply(variables);
        ChatLanguageModel chatLanguageModel = ModelProvider.getChatModel(modelConfig);
        Response<AiMessage> response = chatLanguageModel.generate(prompt.toUserMessage());
        String rewrittenQuery = response.content().text();
        KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "QueryRewrite",
                currentMapResult.getQueryText(), prompt.text(), response, System.currentTimeMillis());
        queryNLReq.setQueryText(rewrittenQuery);
        log.info("Last Query: {} Current Query: {}, Rewritten Query: {}", lastQuery.getQueryText(),
                currentMapResult.getQueryText(), rewrittenQuery);
    }

    private boolean tryDecompose(ParseContext parseContext) {
        String skipReason = decomposeSkipReason(parseContext);
        if (skipReason != null) {
            log.info("QUERY_DECOMPOSE skipped: {}", skipReason);
            return false;
        }
        parseContext.setDecompositionWarning(
                "多数据集拆解未完成，已使用原有解析；请确认结果是否覆盖完整问题。");

        ChatApp decomposeApp = parseContext.getAgent().getChatAppConfig()
                .get(APP_KEY_QUERY_DECOMPOSE);
        ChatModelConfig modelConfig = decomposeApp.getChatModelConfig();
        if (decomposeApp.getChatModelId() == null || modelConfig == null
                || StringUtils.isBlank(modelConfig.getProvider())
                || StringUtils.isBlank(modelConfig.getBaseUrl())
                || StringUtils.isBlank(modelConfig.getModelName())) {
            log.warn("QUERY_DECOMPOSE skipped: enabled app has incomplete model configuration");
            return false;
        }

        QueryNLReq queryNLReq = QueryReqConverter.buildDecomposeQueryNLReq(parseContext);
        Set<Long> allowedDataSetIds = queryNLReq.getDataSetIds();
        if (!CollectionUtils.isEmpty(allowedDataSetIds) && allowedDataSetIds.size() < 2) {
            parseContext.setDecompositionWarning(null);
            log.info("QUERY_DECOMPOSE skipped: agent has fewer than two allowed datasets");
            return false;
        }

        try {
            if (!parseContext.isSkipRewriteMultiTurn()) {
                rewriteMultiTurn(parseContext, queryNLReq);
            }
            if (StringUtils.isBlank(queryNLReq.getQueryText())
                    || queryNLReq.getQueryText().length() > MAX_DECOMPOSE_QUESTION_LENGTH) {
                log.warn("QUERY_DECOMPOSE skipped: question is empty or exceeds the input limit");
                return false;
            }

            ChatLayerService chatLayerService = ContextUtils.getBean(ChatLayerService.class);
            MapResp mapResp;
            if (parseContext.getIntentMapResp() != null
                    && StringUtils.equals(parseContext.getIntentMapQueryText(),
                            queryNLReq.getQueryText())) {
                mapResp = parseContext.getIntentMapResp();
                log.info("QUERY_DECOMPOSE reusing INTENT_ANALYSIS mapping result");
            } else {
                mapResp = chatLayerService.map(queryNLReq);
            }
            List<DataSetCandidateInfo> rawCandidates = mapResp.getDataSetCandidates() == null
                    ? Collections.emptyList() : mapResp.getDataSetCandidates();
            boolean genuinelyNoMatch = !mapResp.isDataSetRecallFailed()
                    && (mapResp.isNoMatchingDataSet() || rawCandidates.isEmpty());
            if (genuinelyNoMatch) {
                log.info("QUERY_DECOMPOSE skipped: genuine no-matching-dataset "
                                + "(noMatchingDataSet={}, rawCandidatesEmpty={})",
                        mapResp.isNoMatchingDataSet(), rawCandidates.isEmpty());
                if (shouldRejectNoMatchingDataset(parseContext.getAgent())) {
                    return applyOutOfScopeRejection(parseContext);
                }
                log.warn("QUERY_DECOMPOSE found no matching dataset but rejection is "
                        + "disabled; skipping redundant legacy dataset routing");
                parseContext.setNoMatchingDataSet(true);
                return false;
            }
            List<DataSetCandidateInfo> candidates = rawCandidates.stream()
                    .filter(candidate -> candidate != null && candidate.getDataSetId() != null
                            && (CollectionUtils.isEmpty(allowedDataSetIds)
                            || allowedDataSetIds.contains(candidate.getDataSetId()))
                            && candidate.getDataSetSchema() != null
                            && candidate.getDataSetSchema().getDataSet() != null)
                    .sorted(Comparator.comparingDouble(DataSetCandidateInfo::getScore).reversed()
                            .thenComparing(DataSetCandidateInfo::getDataSetId))
                    .collect(Collectors.toList());
            log.info("QUERY_DECOMPOSE mapping result: dataSetIds={}, allowedDataSetIds={}",
                    candidates.stream().map(DataSetCandidateInfo::getDataSetId)
                            .collect(Collectors.toList()),
                    allowedDataSetIds);
            boolean partialUnsupportedIntent = hasPartialUnsupportedIntent(parseContext);
            if (candidates.size() < 2) {
                if (candidates.size() == 1 && !candidates.get(0).isFallback()
                        && partialUnsupportedIntent) {
                    log.info("QUERY_DECOMPOSE proceeding with single-dataset partial intent "
                            + "decomposition (dataSetId={})", candidates.get(0).getDataSetId());
                    if (decomposePartialSingleCandidate(parseContext, queryNLReq,
                            candidates.get(0), chatLayerService)) {
                        return true;
                    }
                }
                log.info("QUERY_DECOMPOSE skipped: candidate count {} is outside supported range",
                        candidates.size());
                if (!candidates.isEmpty() && !candidates.get(0).isFallback()) {
                    DataSetCandidateInfo singleCandidate = candidates.get(0);
                    List<SchemaElementMatch> matchedElements = mapResp.getMapInfo() != null
                            ? mapResp.getMapInfo().getMatchedElements(singleCandidate.getDataSetId())
                            : null;
                    if (CollectionUtils.isEmpty(matchedElements)) {
                        matchedElements = singleCandidate.getElementMatches();
                    }
                    if (CollectionUtils.isNotEmpty(matchedElements)) {
                        SemanticParseInfo matchedParse = new SemanticParseInfo();
                        matchedParse.setDataSet(singleCandidate.getDataSetSchema().getDataSet());
                        matchedParse.setElementMatches(new ArrayList<>(matchedElements));
                        matchedParse.setScore(singleCandidate.getScore());
                        parseContext.setDecomposeMatchedParse(matchedParse);
                    }
                    if (!checkDecomposeNecessity(parseContext, decomposeApp,
                            modelConfig, queryNLReq.getQueryText(), candidates)) {
                        parseContext.setDecompositionWarning(null);
                    }
                }
                return false;
            }
            if (candidates.size() > MAX_DECOMPOSE_DATASETS) {
                log.info("QUERY_DECOMPOSE skipped: candidate count {} is outside supported range",
                        candidates.size());
                return false;
            }

            // 第一步：判断必要性。仅在确实跨数据集 / 多步推理时才放行进入拆解计划，避免简单问题白走一轮 LLM。
            if (!partialUnsupportedIntent
                    && !checkDecomposeNecessity(parseContext, decomposeApp, modelConfig,
                            queryNLReq.getQueryText(), candidates)) {
                // 必要性判定明确“无需拆解”，属干净回退，清除“拆解未完成”提示以免误导用户
                parseContext.setDecompositionWarning(null);
                return false;
            }
            // 第二步：计划。生成拆解 Prompt 并让 LLM 产出子问题方案。
            String candidateSummary = buildCandidateSummary(candidates);
            String requirementCoverageSummary = buildRequirementCoverageSummary(
                    parseContext.getIntentResult());
            String unsupportedRequirementSummary = buildUnsupportedRequirementSummary(
                    parseContext.getIntentResult());
            Prompt prompt = buildDecomposePrompt(decomposeApp.getPrompt(),
                    queryNLReq.getQueryText(), candidateSummary,
                    requirementCoverageSummary, unsupportedRequirementSummary);
            if (prompt.text().length() > MAX_DECOMPOSE_PROMPT_LENGTH) {
                log.warn("QUERY_DECOMPOSE skipped: prompt exceeds the input limit");
                return false;
            }
            ChatModelConfig boundedModelConfig = new ChatModelConfig();
            BeanUtils.copyProperties(modelConfig, boundedModelConfig);
            Long timeout = boundedModelConfig.getTimeOut();
            if (timeout == null || timeout <= 0) {
                log.warn("QUERY_DECOMPOSE skipped: model timeout is missing or invalid");
                return false;
            }
            boundedModelConfig.setTimeOut(Math.min(timeout, MAX_DECOMPOSE_TIMEOUT_SECONDS));
            ChatLanguageModel model = ModelProvider.getChatModel(boundedModelConfig);
            Response<AiMessage> response = model.generate(prompt.toUserMessage());
            String output = response == null || response.content() == null
                    ? null : response.content().text();
            KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "QUERY_DECOMPOSE",
                    queryNLReq.getQueryText(), prompt.text(), output, System.currentTimeMillis());
            if (output == null || output.length() > MAX_DECOMPOSE_PROMPT_LENGTH) {
                log.warn("QUERY_DECOMPOSE rejected model output because it is empty or oversized");
                return false;
            }
            List<SubQuestion> subQuestions = JSON.parseArray(output, SubQuestion.class);
            normalizeSubQuestions(subQuestions);
            log.info("QUERY_DECOMPOSE model result count={}",
                    subQuestions == null ? 0 : subQuestions.size());
            String validationError = validateSubQuestions(subQuestions, candidates);
            if (validationError != null) {
                log.warn("QUERY_DECOMPOSE rejected model output: {}", validationError);
                return false;
            }
            for (SubQuestion subQuestion : subQuestions) {
                subQuestion.setPendingSubQuestions(new ArrayList<>());
                subQuestion.setQueryFilters(queryNLReq.getQueryFilters());
                DataSetSchema schema = candidates.stream()
                        .filter(candidate -> candidate.getDataSetId().equals(subQuestion.getDataSetId()))
                        .map(DataSetCandidateInfo::getDataSetSchema).findFirst().orElse(null);
                String filterError = validateChildFilters(queryNLReq.getQueryFilters(), schema);
                if (filterError != null) {
                    subQuestion.setCannotAnswerReason(filterError);
                }
            }
            linkDependentSubQuestions(subQuestions);
            boolean appendedUnsupported = partialUnsupportedIntent
                    && appendUnsupportedSubQuestions(subQuestions, parseContext.getIntentResult());

            boolean parsed = parseSubQuestions(parseContext, queryNLReq, subQuestions, chatLayerService);
            if (parsed) {
                if (appendedUnsupported) {
                    boolean uncertain = parseContext.getIntentResult() != null
                            && parseContext.getIntentResult().isUncertain();
                    parseContext.getResponse().setDecompositionUncertain(uncertain);
                    parseContext.setDecompositionWarning(
                            "部分需求超出当前数据范围，已拆解并仅查询可覆盖部分，未覆盖需求见下方说明。");
                } else {
                    boolean uncertain = subQuestions.size() == 1;
                    parseContext.getResponse().setDecompositionUncertain(uncertain);
                    parseContext.setDecompositionWarning(uncertain
                            ? "仅识别出一个子问题，无法确认是否覆盖完整问题，请核对结果。"
                            : null);
                }
            }
            return parsed;
        } catch (Exception e) {
            log.warn("QUERY_DECOMPOSE failed; falling back to the existing parser path", e);
            return false;
        }
    }

    /**
     * 意图与需求分析前置节点：判断用户输入是否为数据查询，若是则提取原子需求并按需求做数据集覆盖三态判定。
     *
     * <p>仅在满足以下条件时运行：agent 模式、LLM 启用、非拆解子请求、未显式指定数据集或选中 parse、
     * 且该 agent 的 chatAppConfig 中启用了 INTENT_ANALYSIS。默认旁路（只记录日志并写入 bizStatus，
     * 不拦截）；当拦截判定通过（INTENT_ANALYSIS ChatApp 的 intercept=true，或未设置时
     * 全局参数 INTENT_ANALYSIS_INTERCEPT=true）且模型判定为拒答意图时返回 true 短路后续解析。
     *
     * @return true 表示已拦截（响应已写入拒答状态），调用方应立即返回
     */
    boolean tryIntentAnalysis(ParseContext parseContext) {
        String skipReason = intentSkipReason(parseContext);
        if (skipReason != null) {
            log.info("INTENT_ANALYSIS skipped: {}", skipReason);
            return false;
        }
        ChatApp intentApp = parseContext.getAgent().getChatAppConfig()
                .get(APP_KEY_INTENT_ANALYSIS);
        ChatModelConfig modelConfig = intentApp.getChatModelConfig();
        if (intentApp.getChatModelId() == null || modelConfig == null
                || StringUtils.isBlank(modelConfig.getProvider())
                || StringUtils.isBlank(modelConfig.getBaseUrl())
                || StringUtils.isBlank(modelConfig.getModelName())) {
            log.warn("INTENT_ANALYSIS skipped: enabled app has incomplete model configuration");
            return false;
        }
        QueryNLReq queryNLReq = QueryReqConverter.buildDecomposeQueryNLReq(parseContext);
        Set<Long> allowedDataSetIds = queryNLReq.getDataSetIds();
        String question = StringUtils.defaultIfBlank(
                parseContext.getRequest().getQueryText(), "");

        try {
            if (!parseContext.isSkipRewriteMultiTurn()) {
                String rewritten =
                        rewriteMultiTurnIfNeeded(parseContext, queryNLReq);
                if (StringUtils.isNotBlank(rewritten)
                        && !StringUtils.equals(rewritten, question)) {
                    parseContext.getRequest().setQueryText(rewritten);
                    parseContext.setSkipRewriteMultiTurn(true);
                    question = rewritten;
                }
            }
            if (StringUtils.isBlank(question)
                    || question.length() > MAX_INTENT_ANALYSIS_PROMPT_LENGTH) {
                log.warn("INTENT_ANALYSIS skipped: question is empty or exceeds the input limit");
                return false;
            }

            ChatApp intentAppForPrompt = parseContext.getAgent().getChatAppConfig()
                    .get(APP_KEY_INTENT_ANALYSIS);
            String instruction = StringUtils.defaultIfBlank(intentAppForPrompt.getPrompt(),
                    INTENT_ANALYSIS_INSTRUCTION);
            Map<String, Object> variables = new HashMap<>();
            variables.put("question", question);
            Prompt prompt = PromptTemplate.from(instruction).apply(variables);
            if (prompt.text().length() > MAX_INTENT_ANALYSIS_PROMPT_LENGTH) {
                log.warn("INTENT_ANALYSIS skipped: prompt exceeds the input limit");
                return false;
            }
            ChatModelConfig boundedModelConfig = new ChatModelConfig();
            BeanUtils.copyProperties(modelConfig, boundedModelConfig);
            Long timeout = boundedModelConfig.getTimeOut();
            if (timeout == null || timeout <= 0) {
                log.warn("INTENT_ANALYSIS skipped: model timeout is missing or invalid");
                return false;
            }
            boundedModelConfig.setTimeOut(
                    Math.min(timeout, MAX_INTENT_ANALYSIS_TIMEOUT_SECONDS));
            ChatLanguageModel model = ModelProvider.getChatModel(boundedModelConfig);
            Response<AiMessage> response = model.generate(prompt.toUserMessage());
            String output = response == null || response.content() == null
                    ? null : response.content().text();
            KeyPipelineLogUtils.logModelCall(keyPipelineLog, "INTENT_ANALYSIS",
                    question, prompt.text(), output);
            IntentDecision.IntentAnalysisResult result = parseIntentOutput(
                    parseContext.getRequest().getQueryText(), output);
            if (result.getIntent() != IntentDecision.IntentType.NON_DATA_QUERY) {
                ChatLayerService chatLayerService = ContextUtils.getBean(ChatLayerService.class);
                List<IntentDecision.Requirement> requirements = result.getRequirements();
                if (requirements.size() > 1 && requirements.size() <= MAX_DECOMPOSE_SUBQUESTIONS) {
                    evaluateMultiRequirementCoverage(parseContext, queryNLReq,
                            allowedDataSetIds, result, chatLayerService);
                } else {
                    if (requirements.size() > MAX_DECOMPOSE_SUBQUESTIONS) {
                        result.setUncertain(true);
                    }
                    MapResp mapResp = chatLayerService.map(queryNLReq);
                    parseContext.setIntentMapResp(mapResp);
                    parseContext.setIntentMapQueryText(queryNLReq.getQueryText());
                    List<DataSetCandidateInfo> candidates =
                            filterCoverageCandidates(mapResp.getDataSetCandidates(),
                                    allowedDataSetIds, mapResp.isDataSetRecallFailed(), result);
                    result.setCoverages(judgeCoverage(requirements,
                            candidates, mapResp.isDataSetRecallFailed(), allowedDataSetIds));
                }
                result.setUncertain(result.isUncertain()
                        || result.getCoverages().stream()
                                .anyMatch(coverage -> coverage.getState()
                                        == IntentDecision.CoverageState.UNCERTAIN));
            }
            parseContext.setIntentResult(result);
            IntentDecision.BizStatus bizStatus = toBizStatus(result);
            parseContext.getResponse().setBizStatus(bizStatus);
            parseContext.getResponse().setAgentIntro(buildAgentIntro(parseContext.getAgent()));
            if (bizStatus == IntentDecision.BizStatus.OUT_OF_SCOPE) {
                parseContext.getResponse()
                        .setDataScopeIntro(buildDataScopeIntro(parseContext.getAgent()));
            }
            parseContext.getResponse()
                    .setRequirementCoverages(result.getCoverages());
            if (result.isUncertain()
                    || bizStatus == IntentDecision.BizStatus.PARTIAL
                    || bizStatus == IntentDecision.BizStatus.NEED_CLARIFICATION) {
                parseContext.setDecompositionWarning(
                        "意图与需求分析提示：部分需求可能未被现有数据集覆盖，请核对结果是否完整。");
            }
            log.info("INTENT_ANALYSIS result: intent={}, bizStatus={}, uncertain={}, "
                    + "requirements={}, coverages={}, blocked={}",
                    result.getIntent(), bizStatus, result.isUncertain(),
                    result.getRequirements().size(), result.getCoverages().size(),
                    result.isBlocked());
            boolean intercept = isIntentIntercept(intentApp);
            if (!result.isBlocked()) {
                return false;
            }
            if (!intercept) {
                log.warn("INTENT_ANALYSIS would block (bizStatus={}) but interception is "
                        + "disabled (s2.parser.intent-analysis.intercept=false); continuing "
                        + "with the existing parser path", bizStatus);
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("INTENT_ANALYSIS failed; leaving the existing parser path unchanged", e);
            return false;
        }
    }

    /** 意图节点执行多轮改写。仅在重写结果与原文本确实不同时返回新文本，否则返回 null。 */
    private String rewriteMultiTurnIfNeeded(ParseContext parseContext, QueryNLReq queryNLReq) {
        String original = parseContext.getRequest().getQueryText();
        ChatApp chatApp = parseContext.getAgent().getChatAppConfig()
                .get(APP_KEY_MULTI_TURN);
        if (chatApp == null || !chatApp.isEnable()) {
            return null;
        }
        List<QueryResp> historyQueries =
                getHistoryQueries(parseContext.getRequest().getChatId(), 1);
        if (historyQueries.isEmpty()) {
            return null;
        }
        QueryResp lastQuery = historyQueries.get(0);
        if (lastQuery.getParseInfos() == null || lastQuery.getParseInfos().isEmpty()) {
            return null;
        }
        SemanticParseInfo lastParseInfo = lastQuery.getParseInfos().get(0);
        if (lastParseInfo == null || lastParseInfo.getSqlInfo() == null
                || StringUtils.isBlank(lastParseInfo.getSqlInfo().getCorrectedS2SQL())) {
            return null;
        }
        ChatModelConfig modelConfig = chatApp.getChatModelId() == null ? null
                : ModelConfigHelper.getChatModelConfig(chatApp);
        if (chatApp.getChatModelId() == null || modelConfig == null
                || StringUtils.isBlank(modelConfig.getProvider())
                || StringUtils.isBlank(modelConfig.getBaseUrl())
                || StringUtils.isBlank(modelConfig.getModelName())
                || StringUtils.isBlank(chatApp.getPrompt())) {
            log.warn("REWRITE_MULTI_TURN skipped: enabled app has incomplete model configuration");
            return null;
        }
        try {
            ChatLayerService chatLayerService = ContextUtils.getBean(ChatLayerService.class);
            MapResp currentMapResult = chatLayerService.map(queryNLReq);
            Long dataId = lastParseInfo.getDataSetId();
            String currMapStr = generateSchemaPrompt(
                    currentMapResult.getMapInfo().getMatchedElements(dataId));
            String histMapStr = generateSchemaPrompt(lastParseInfo.getElementMatches());
            Map<String, Object> variables = new HashMap<>();
            variables.put("current_question", currentMapResult.getQueryText());
            variables.put("current_schema", currMapStr);
            variables.put("history_question", lastQuery.getQueryText());
            variables.put("history_schema", histMapStr);
            variables.put("history_sql",
                    lastParseInfo.getSqlInfo().getCorrectedS2SQL());
            Prompt prompt = PromptTemplate.from(chatApp.getPrompt()).apply(variables);
            ChatLanguageModel chatLanguageModel = ModelProvider.getChatModel(modelConfig);
            Response<AiMessage> response =
                    chatLanguageModel.generate(prompt.toUserMessage());
            String rewrittenQuery = response.content().text();
            KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "QueryRewrite",
                    currentMapResult.getQueryText(), prompt.text(), response,
                    System.currentTimeMillis());
            if (StringUtils.isNotBlank(rewrittenQuery)
                    && !StringUtils.equals(rewrittenQuery, original)) {
                log.info("Last Query: {} Current Query: {}, Rewritten Query: {}",
                        lastQuery.getQueryText(), currentMapResult.getQueryText(),
                        rewrittenQuery);
                return rewrittenQuery;
            }
            return null;
        } catch (Exception e) {
            log.warn("REWRITE_MULTI_TURN failed during INTENT_ANALYSIS; "
                    + "continuing with the original question", e);
            return null;
        }
    }

    /** 与 decomposeSkipReason 对齐的跳过判断：条件不满足时不调用模型。 */
    String intentSkipReason(ParseContext parseContext) {
        if (!parseContext.isAgentEnabled()) {
            return "agent mode is disabled";
        }
        if (!parseContext.enableLLM()) {
            return "LLM is disabled for this request";
        }
        if (parseContext.getRequest().isDecompositionChild()) {
            return "request is a decomposition child";
        }
        if (parseContext.getRequest().getDataSetId() != null) {
            return "request specifies a dataset";
        }
        if (parseContext.getRequest().getSelectedParse() != null) {
            return "request specifies a selected parse";
        }
        Map<String, ChatApp> config = parseContext.getAgent().getChatAppConfig();
        ChatApp app = config == null ? null : config.get(APP_KEY_INTENT_ANALYSIS);
        return app == null || !app.isEnable() ? "app is not enabled for this agent" : null;
    }

    /**
     * 解析意图模型输出为结构化结果。模型失败、输出非法、source 非原文连续子串或重复等不可靠
     * 情况一律置 uncertain=true（放行原路径并带警告），不静默拒答。
     */
    IntentDecision.IntentAnalysisResult parseIntentOutput(String question, String output) {
        IntentDecision.IntentAnalysisResult result =
                new IntentDecision.IntentAnalysisResult();
        if (StringUtils.isBlank(output)) {
            result.setIntent(IntentDecision.IntentType.UNCERTAIN);
            result.setReason("model returned no output");
            result.setUncertain(true);
            return result;
        }
        String text;
        try {
            text = output.trim();
            if (text.startsWith("```")) {
                int firstNewline = text.indexOf('\n');
                if (firstNewline > 0 && text.contains("```")) {
                    text = text.substring(firstNewline + 1,
                            text.lastIndexOf("```"));
                } else {
                    text = text.replace("```json", "").replace("```", "");
                }
            }
            JSONObject json = JSON.parseObject(text);
            if (json == null) {
                throw new JSONException("not a JSON object");
            }
            String intentValue = json.getString("intent");
            if (StringUtils.isBlank(intentValue)) {
                result.setIntent(IntentDecision.IntentType.UNCERTAIN);
                result.setReason("intent field is missing");
                result.setUncertain(true);
                return result;
            }
            IntentDecision.IntentType intent =
                    parseIntentType(intentValue);
            result.setIntent(intent);
            result.setReason(json.getString("reason"));
            JSONArray array = json.getJSONArray("requirements");
            if (array != null) {
                for (int i = 0; i < array.size(); i++) {
                    Object item = array.get(i);
                    if (item == null) {
                        continue;
                    }
                    IntentDecision.Requirement requirement = JSON.parseObject(
                            item.toString(), IntentDecision.Requirement.class);
                    if (requirement == null || requirement.getId() == null
                            || StringUtils.isBlank(requirement.getDescription())) {
                        result.setUncertain(true);
                        continue;
                    }
                    String source = StringUtils.defaultIfBlank(requirement.getSource(), "");
                    if (StringUtils.isBlank(source)
                            || !question.contains(source)
                            || StringUtils.countMatches(question, source) != 1) {
                        // source 必须是原文中唯一出现的一次连续子串，防止模型拼凑或重复锚点
                        result.setUncertain(true);
                    }
                    result.getRequirements().add(requirement);
                }
            }
            result.getRequirements()
                    .sort(Comparator.comparing(IntentDecision.Requirement::getId,
                            Comparator.nullsLast(Comparator.naturalOrder())));
            if (intent == IntentDecision.IntentType.NON_DATA_QUERY) {
                // 非数据查询允许空需求清单；有需求也不影响拒答
                return result;
            }
            if (CollectionUtils.isEmpty(result.getRequirements())) {
                result.setUncertain(true);
                result.setReason("DATA_QUERY but model returned no requirements");
            }
            return result;
        } catch (Exception e) {
            log.warn("INTENT_ANALYSIS output is not valid JSON: {}", e.getMessage());
            result.setIntent(IntentDecision.IntentType.UNCERTAIN);
            result.setReason("invalid model output: " + e.getMessage());
            result.setUncertain(true);
            return result;
        }
    }

    private IntentDecision.IntentType parseIntentType(String value) {
        try {
            return IntentDecision.IntentType.valueOf(
                    StringUtils.trim(value).toUpperCase(Locale.ROOT));
        } catch (Exception e) {
            return IntentDecision.IntentType.UNCERTAIN;
        }
    }

    /**
     * 按授权范围过滤召回候选，保留含 fallback/分数信息的完整快照用于三态判定。
     * 被 LLM 召回但不在 allowedDataSetIds 内的候选直接过滤且不产生 UNCERTAIN（避免越权泄漏）；
     * 仅当授权范围内也拿不到候选时才置 uncertain。
     */
    List<DataSetCandidateInfo> filterCoverageCandidates(
            List<DataSetCandidateInfo> candidates, Set<Long> allowedDataSetIds,
            boolean recallFailed, IntentDecision.IntentAnalysisResult result) {
        if (CollectionUtils.isEmpty(candidates)) {
            // 只有"召回真的失败"才标记不确定；LLM 明确返回 [] 时为真实无匹配，交给覆盖判定判 UNSUPPORTED。
            result.setUncertain(recallFailed);
            return Collections.emptyList();
        }
        List<DataSetCandidateInfo> filtered = candidates.stream()
                .filter(candidate -> candidate != null && candidate.getDataSetId() != null
                        && (CollectionUtils.isEmpty(allowedDataSetIds)
                                || allowedDataSetIds.contains(candidate.getDataSetId()))
                        && candidate.getDataSetSchema() != null
                        && candidate.getDataSetSchema().getDataSet() != null)
                .sorted(Comparator.comparingDouble(DataSetCandidateInfo::getScore).reversed()
                        .thenComparing(DataSetCandidateInfo::getDataSetId))
                .collect(Collectors.toList());
        if (filtered.isEmpty()) {
            result.setUncertain(true);
        }
        return filtered;
    }

    /**
     * 逐需求做三态覆盖判定。规则：
     * <ul>
     * <li>无候选且召回失败 → UNCERTAIN（召回失败 ≠ 数据不存在）</li>
     * <li>无候选且真实无匹配（LLM 明确返回 []）→ UNSUPPORTED：授权范围内无可用数据集，可触发 OUT_OF_SCOPE</li>
     * <li>正常候选最高分 ≤ {@link #INTENT_NO_MATCH_SCORE_THRESHOLD}（prompt 0~19 档"没有明确相关依据"）
     * → UNSUPPORTED：在已检查的授权范围内有足够依据确认无可用数据集（可触发 OUT_OF_SCOPE）</li>
     * <li>有候选但全部为 fallback 兜底或最高分低于 {@link #INTENT_LOW_SCORE_THRESHOLD} → UNCERTAIN，
     * 附兜底/低分证据（可能是部分支撑或模型分数不可靠）</li>
     * <li>多个候选且需求描述命中跨数据集关联计算正则（对比/比例/JOIN/之比等）→ UNSUPPORTED，
     * 因为执行层不支持跨数据集聚合</li>
     * <li>其余 → SUPPORTED，附命中候选 ID 与分数</li>
     * </ul>
     */
    List<IntentDecision.RequirementCoverage> judgeCoverage(
            List<IntentDecision.Requirement> requirements,
            List<DataSetCandidateInfo> candidates, boolean recallFailed,
            Set<Long> allowedDataSetIds) {
        List<IntentDecision.RequirementCoverage> coverages = new ArrayList<>();
        if (CollectionUtils.isEmpty(requirements)) {
            return coverages;
        }
        boolean multiDataSetScope = candidates != null && candidates.size() > 1;
        for (IntentDecision.Requirement requirement : requirements) {
            coverages.add(judgeSingleRequirementCoverage(
                    requirement, candidates, recallFailed, multiDataSetScope));
        }
        return coverages;
    }

    /** 对单条原子需求做三态覆盖判定（SUPPORTED / UNSUPPORTED / UNCERTAIN）。 */
    IntentDecision.RequirementCoverage judgeSingleRequirementCoverage(
            IntentDecision.Requirement requirement,
            List<DataSetCandidateInfo> candidates, boolean recallFailed,
            boolean multiDataSetScope) {
        IntentDecision.RequirementCoverage coverage =
                new IntentDecision.RequirementCoverage();
        coverage.setRequirementId(requirement.getId());
        coverage.setSource(requirement.getSource());
        coverage.setDescription(requirement.getDescription());
        if (CollectionUtils.isEmpty(candidates)) {
            boolean genuinelyNoMatch = !recallFailed;
            coverage.setState(genuinelyNoMatch
                    ? IntentDecision.CoverageState.UNSUPPORTED
                    : IntentDecision.CoverageState.UNCERTAIN);
            coverage.setEvidence(genuinelyNoMatch
                    ? "数据集召回无任何匹配结果，判定为数据范围外"
                    : "数据集召回失败（无候选），无法确认覆盖");
            return coverage;
        }
        boolean crossDataSet = multiDataSetScope
                && hasCrossDataSetRequirement(requirement.getDescription());
        if (crossDataSet) {
            coverage.setState(IntentDecision.CoverageState.UNSUPPORTED);
            coverage.setEvidence("需求需要跨数据集关联计算，当前执行器不支持，无法在一次请求内完成");
            return coverage;
        }
        boolean anyFallback = candidates.stream()
                .anyMatch(DataSetCandidateInfo::isFallback);
        List<DataSetCandidateInfo> normalCandidates = candidates.stream()
                .filter(candidate -> !candidate.isFallback())
                .collect(Collectors.toList());
        // 无明确匹配依据带：所有真实候选（非 fallback）都低于"没有明确相关依据"上限时，
        // 判定为授权范围内无可用数据集；伪造的兜底候选不能算作匹配证据。
        if (CollectionUtils.isNotEmpty(normalCandidates)
                && normalCandidates.stream()
                        .mapToDouble(DataSetCandidateInfo::getScore)
                        .max().orElse(0.0) <= INTENT_NO_MATCH_SCORE_THRESHOLD) {
            coverage.setState(IntentDecision.CoverageState.UNSUPPORTED);
            coverage.setEvidence("候选数据集最高分不高于"
                    + INTENT_NO_MATCH_SCORE_THRESHOLD + "，无明确匹配依据，判定为数据范围外");
            return coverage;
        }
        List<DataSetCandidateInfo> strongCandidates = normalCandidates.stream()
                .filter(candidate -> candidate.getScore()
                        >= INTENT_LOW_SCORE_THRESHOLD)
                .collect(Collectors.toList());
        if (!strongCandidates.isEmpty()) {
            coverage.setState(IntentDecision.CoverageState.SUPPORTED);
            coverage.setSupportedDataSetIds(strongCandidates.stream()
                    .map(DataSetCandidateInfo::getDataSetId)
                    .collect(Collectors.toList()));
            coverage.setEvidence("候选数据集满足需求（score="
                    + strongCandidates.get(0).getScore() + "）");
        } else if (anyFallback) {
            coverage.setState(IntentDecision.CoverageState.UNCERTAIN);
            coverage.setFallback(true);
            coverage.setEvidence(CollectionUtils.isEmpty(normalCandidates)
                    ? "仅命中代码层兜底候选（fallback），无法确认真实覆盖"
                    : "包含代码层兜底候选（fallback）或低分候选，无法确认真实覆盖");
        } else {
            coverage.setState(IntentDecision.CoverageState.UNCERTAIN);
            coverage.setEvidence("候选分数低于阈值，无法确认覆盖");
        }
        return coverage;
    }

    /**
     * 多原子需求逐项召回与覆盖判定：避免用整句召回的单一命中数据集误把缺失指标的其他需求也判为 SUPPORTED，
     * 同时将各需求召回候选合并缓存到 ParseContext 供后续 tryDecompose 直接复用。
     */
    private void evaluateMultiRequirementCoverage(ParseContext parseContext, QueryNLReq queryNLReq,
            Set<Long> allowedDataSetIds, IntentDecision.IntentAnalysisResult result,
            ChatLayerService chatLayerService) {
        List<IntentDecision.Requirement> requirements = result.getRequirements();
        List<List<DataSetCandidateInfo>> perReqCandidates = new ArrayList<>(requirements.size());
        List<Boolean> perReqRecallFailed = new ArrayList<>(requirements.size());
        Map<Long, DataSetCandidateInfo> mergedCandidatesById = new LinkedHashMap<>();
        SchemaMapInfo mergedMapInfo = new SchemaMapInfo();
        boolean anyRecallFailed = false;
        boolean allNoMatch = true;

        for (IntentDecision.Requirement requirement : requirements) {
            String reqQueryText = resolveRequirementQueryText(requirement);
            QueryNLReq reqQuery = copyQueryRequest(queryNLReq);
            reqQuery.setQueryText(reqQueryText);
            MapResp reqMapResp = chatLayerService.map(reqQuery);
            List<DataSetCandidateInfo> rawCandidates =
                    reqMapResp == null || reqMapResp.getDataSetCandidates() == null
                            ? Collections.emptyList()
                            : reqMapResp.getDataSetCandidates();
            boolean reqRecallFailed = reqMapResp == null || reqMapResp.isDataSetRecallFailed();
            boolean reqNoMatch = !reqRecallFailed
                    && (reqMapResp.isNoMatchingDataSet() || rawCandidates.isEmpty());
            List<DataSetCandidateInfo> filtered = rawCandidates.stream()
                    .filter(candidate -> candidate != null && candidate.getDataSetId() != null
                            && (CollectionUtils.isEmpty(allowedDataSetIds)
                                    || allowedDataSetIds.contains(candidate.getDataSetId()))
                            && candidate.getDataSetSchema() != null
                            && candidate.getDataSetSchema().getDataSet() != null)
                    .sorted(Comparator.comparingDouble(DataSetCandidateInfo::getScore).reversed()
                            .thenComparing(DataSetCandidateInfo::getDataSetId))
                    .collect(Collectors.toList());
            if (!rawCandidates.isEmpty() && filtered.isEmpty()) {
                // 召回结果全部位于授权范围外：不得据此判为 OUT_OF_SCOPE，按不确定处理
                reqRecallFailed = true;
                reqNoMatch = false;
            }
            perReqCandidates.add(filtered);
            perReqRecallFailed.add(reqRecallFailed);
            anyRecallFailed |= reqRecallFailed;
            allNoMatch &= reqNoMatch;

            for (DataSetCandidateInfo candidate : filtered) {
                mergeCandidateSnapshot(mergedCandidatesById, candidate);
                if (reqMapResp != null && reqMapResp.getMapInfo() != null) {
                    List<SchemaElementMatch> mapped = reqMapResp.getMapInfo()
                            .getMatchedElements(candidate.getDataSetId());
                    if (CollectionUtils.isNotEmpty(mapped)) {
                        mergeMatchedElements(mergedMapInfo, candidate.getDataSetId(), mapped);
                    }
                }
            }
        }

        List<DataSetCandidateInfo> mergedCandidates = mergedCandidatesById.values().stream()
                .sorted(Comparator.comparingDouble(DataSetCandidateInfo::getScore).reversed()
                        .thenComparing(DataSetCandidateInfo::getDataSetId))
                .collect(Collectors.toList());
        MapResp mergedMapResp = new MapResp(
                queryNLReq.getQueryText(), mergedMapInfo, mergedCandidates);
        mergedMapResp.setDataSetRecallFailed(mergedCandidates.isEmpty() && anyRecallFailed);
        mergedMapResp.setNoMatchingDataSet(
                mergedCandidates.isEmpty() && !anyRecallFailed && allNoMatch);
        parseContext.setIntentMapResp(mergedMapResp);
        parseContext.setIntentMapQueryText(queryNLReq.getQueryText());

        boolean multiDataSetScope = mergedCandidates.size() > 1;
        List<IntentDecision.RequirementCoverage> coverages = new ArrayList<>(requirements.size());
        for (int i = 0; i < requirements.size(); i++) {
            coverages.add(judgeSingleRequirementCoverage(
                    requirements.get(i), perReqCandidates.get(i),
                    perReqRecallFailed.get(i), multiDataSetScope));
        }
        result.setCoverages(coverages);
    }

    private void mergeCandidateSnapshot(Map<Long, DataSetCandidateInfo> target,
            DataSetCandidateInfo incoming) {
        DataSetCandidateInfo existing = target.get(incoming.getDataSetId());
        if (existing == null) {
            DataSetCandidateInfo copy = new DataSetCandidateInfo();
            copy.setDataSetId(incoming.getDataSetId());
            copy.setDataSetName(incoming.getDataSetName());
            copy.setScore(incoming.getScore());
            copy.setFallback(incoming.isFallback());
            copy.setDataSetSchema(incoming.getDataSetSchema());
            if (CollectionUtils.isNotEmpty(incoming.getElementMatches())) {
                copy.setElementMatches(new ArrayList<>(incoming.getElementMatches()));
            }
            target.put(incoming.getDataSetId(), copy);
            return;
        }
        boolean incomingBetter = (existing.isFallback() && !incoming.isFallback())
                || (existing.isFallback() == incoming.isFallback()
                        && incoming.getScore() > existing.getScore());
        if (incomingBetter) {
            existing.setScore(incoming.getScore());
            existing.setFallback(incoming.isFallback());
            if (StringUtils.isNotBlank(incoming.getDataSetName())) {
                existing.setDataSetName(incoming.getDataSetName());
            }
            if (incoming.getDataSetSchema() != null) {
                existing.setDataSetSchema(incoming.getDataSetSchema());
            }
        }
        if (CollectionUtils.isNotEmpty(incoming.getElementMatches())) {
            List<SchemaElementMatch> merged = new ArrayList<>(existing.getElementMatches());
            appendUniqueMatches(merged, incoming.getElementMatches());
            existing.setElementMatches(merged);
        }
    }

    private void mergeMatchedElements(SchemaMapInfo target, Long dataSetId,
            List<SchemaElementMatch> incoming) {
        List<SchemaElementMatch> current = target.getMatchedElements(dataSetId);
        List<SchemaElementMatch> merged = CollectionUtils.isEmpty(current)
                ? new ArrayList<>() : new ArrayList<>(current);
        appendUniqueMatches(merged, incoming);
        target.setMatchedElements(dataSetId, merged);
    }

    private void appendUniqueMatches(List<SchemaElementMatch> target,
            List<SchemaElementMatch> incoming) {
        Set<String> seen = target.stream()
                .map(this::matchKey)
                .collect(Collectors.toSet());
        for (SchemaElementMatch match : incoming) {
            if (match != null && seen.add(matchKey(match))) {
                target.add(match);
            }
        }
    }

    private String matchKey(SchemaElementMatch match) {
        if (match == null || match.getElement() == null) {
            return String.valueOf(match);
        }
        return match.getElement().getType() + ":" + match.getElement().getId()
                + ":" + StringUtils.defaultString(match.getWord());
    }

    /** 意图分析已确认“部分需求可支持 + 部分需求明确不支持（超范围或不支持跨库计算）”。 */
    private boolean hasPartialUnsupportedIntent(ParseContext parseContext) {
        IntentDecision.IntentAnalysisResult intentResult = parseContext.getIntentResult();
        if (intentResult == null || CollectionUtils.isEmpty(intentResult.getRequirements())
                || CollectionUtils.isEmpty(intentResult.getCoverages())) {
            return false;
        }
        boolean hasSupported = intentResult.getCoverages().stream()
                .anyMatch(c -> c.getState() == IntentDecision.CoverageState.SUPPORTED);
        boolean hasUnsupported = intentResult.getCoverages().stream()
                .anyMatch(c -> c.getState() == IntentDecision.CoverageState.UNSUPPORTED);
        return hasSupported && hasUnsupported;
    }

    /**
     * 单数据集命中但意图分析存在明确超出范围需求时，将原问题按原子需求拆解为：
     * - 可支持需求：绑定该数据集独立解析；
     * - 不支持需求：生成显式不可回答子问题分组，供前端逐项展示。
     */
    private boolean decomposePartialSingleCandidate(ParseContext parseContext,
            QueryNLReq queryNLReq, DataSetCandidateInfo singleCandidate,
            ChatLayerService chatLayerService) {
        IntentDecision.IntentAnalysisResult intentResult = parseContext.getIntentResult();
        if (intentResult == null || singleCandidate == null) {
            return false;
        }
        Map<Integer, IntentDecision.RequirementCoverage> coverageById = new HashMap<>();
        for (IntentDecision.RequirementCoverage coverage : intentResult.getCoverages()) {
            coverageById.put(coverage.getRequirementId(), coverage);
        }
        List<SubQuestion> subQuestions = new ArrayList<>();
        int nextId = 1;
        boolean hasExecutable = false;
        for (IntentDecision.Requirement requirement : intentResult.getRequirements()) {
            String reqQuestion = resolveRequirementQueryText(requirement);
            if (StringUtils.isBlank(reqQuestion)
                    || reqQuestion.length() > MAX_DECOMPOSE_QUESTION_LENGTH) {
                return false;
            }
            IntentDecision.RequirementCoverage coverage = coverageById.get(requirement.getId());
            SubQuestion subQuestion = new SubQuestion();
            subQuestion.setId(nextId++);
            subQuestion.setRewrittenQuestion(reqQuestion);
            subQuestion.setPendingSubQuestions(new ArrayList<>());
            subQuestion.setQueryFilters(queryNLReq.getQueryFilters());
            if (coverage != null
                    && coverage.getState() == IntentDecision.CoverageState.SUPPORTED
                    && coverage.getSupportedDataSetIds() != null
                    && coverage.getSupportedDataSetIds().contains(singleCandidate.getDataSetId())) {
                subQuestion.setDataSetId(singleCandidate.getDataSetId());
                String filterError = validateChildFilters(
                        queryNLReq.getQueryFilters(), singleCandidate.getDataSetSchema());
                if (filterError != null) {
                    subQuestion.setCannotAnswerReason(filterError);
                } else {
                    hasExecutable = true;
                }
            } else {
                subQuestion.setDataSetId(null);
                subQuestion.setCannotAnswerReason(buildUnsupportedReason(requirement, coverage));
            }
            subQuestions.add(subQuestion);
        }
        if (!hasExecutable || subQuestions.size() < 2
                || subQuestions.size() > MAX_DECOMPOSE_SUBQUESTIONS) {
            return false;
        }
        boolean parsed = parseSubQuestions(
                parseContext, queryNLReq, subQuestions, chatLayerService);
        if (parsed) {
            parseContext.getResponse().setDecompositionUncertain(intentResult.isUncertain());
            parseContext.setDecompositionWarning(
                    "部分需求超出当前数据范围，已拆解并仅查询可覆盖部分，未覆盖需求见下方说明。");
        }
        return parsed;
    }

    /** 将意图分析确认不支持（UNSUPPORTED）的需求追加为显式不可回答子问题。 */
    private boolean appendUnsupportedSubQuestions(List<SubQuestion> subQuestions,
            IntentDecision.IntentAnalysisResult intentResult) {
        if (subQuestions == null || intentResult == null
                || CollectionUtils.isEmpty(intentResult.getCoverages())) {
            return false;
        }
        Map<Integer, IntentDecision.Requirement> reqById = new HashMap<>();
        for (IntentDecision.Requirement req : intentResult.getRequirements()) {
            reqById.put(req.getId(), req);
        }
        boolean appended = false;
        int nextId = subQuestions.size() + 1;
        for (IntentDecision.RequirementCoverage coverage : intentResult.getCoverages()) {
            if (coverage.getState() != IntentDecision.CoverageState.UNSUPPORTED) {
                continue;
            }
            if (subQuestions.size() >= MAX_DECOMPOSE_SUBQUESTIONS) {
                break;
            }
            IntentDecision.Requirement req = reqById.get(coverage.getRequirementId());
            String reqQuestion = req != null ? resolveRequirementQueryText(req)
                    : StringUtils.defaultIfBlank(coverage.getDescription(),
                            StringUtils.defaultString(coverage.getSource()));
            if (StringUtils.isBlank(reqQuestion)) {
                continue;
            }
            SubQuestion unsupported = new SubQuestion();
            unsupported.setId(nextId++);
            unsupported.setDataSetId(null);
            unsupported.setRewrittenQuestion(reqQuestion);
            unsupported.setPendingSubQuestions(new ArrayList<>());
            unsupported.setCannotAnswerReason(buildUnsupportedReason(req, coverage));
            subQuestions.add(unsupported);
            appended = true;
        }
        return appended;
    }

    private String resolveRequirementQueryText(IntentDecision.Requirement requirement) {
        if (requirement == null) {
            return "";
        }
        return StringUtils.defaultIfBlank(requirement.getDescription(),
                StringUtils.defaultString(requirement.getSource())).trim();
    }

    private String buildUnsupportedReason(IntentDecision.Requirement requirement,
            IntentDecision.RequirementCoverage coverage) {
        if (coverage != null && StringUtils.isNotBlank(coverage.getEvidence())
                && coverage.getEvidence().contains("跨数据集关联计算")) {
            return coverage.getEvidence();
        }
        String label = requirement == null ? ""
                : StringUtils.defaultIfBlank(requirement.getSource(),
                        StringUtils.defaultString(requirement.getDescription()));
        if (coverage != null && coverage.getState() == IntentDecision.CoverageState.UNCERTAIN) {
            return StringUtils.defaultIfBlank(coverage.getEvidence(),
                    "无法确认当前数据集是否支持「" + label + "」");
        }
        if (StringUtils.isNotBlank(label)) {
            return "超出数据范围：当前助手的数据集中未找到与「" + label + "」相关的数据，无法查询该部分。";
        }
        return "超出数据范围：当前助手的数据集中未找到相关数据，无法查询该部分。";
    }

    /** 命中跨数据集关联计算模式（对比/比例/交叉/关联/JOIN 等）时，视为执行能力不支持。 */
    private boolean hasCrossDataSetRequirement(String description) {
        if (StringUtils.isBlank(description)) {
            return false;
        }
        String text = description.trim().toLowerCase(Locale.ROOT);
        if (text.contains("对比") || text.contains("比例") || text.contains("交叉")
                || text.contains("关联计算") || text.contains("join")
                || text.contains("之比") || text.contains("对比分析")) {
            return true;
        }
        return Pattern.compile("(每一个|每个).{0,8}(和|与).{0,8}之比").matcher(text).find()
                || Pattern.compile("(和|与).{0,8}之比").matcher(text).find();
    }

    /**
     * 无匹配数据集时的拒答开关解析：
     * 1. 若 agent 的 INTENT_ANALYSIS 显式设置了 intercept，则采用该值；
     * 2. 否则若 QUERY_DECOMPOSE 显式设置了 intercept，则采用该值；
     * 3. 否则优先读全局参数 s2.parser.no-match-dataset.reject.enable（默认 true）；
     *    若该参数未配置，回退读 s2.parser.intent-analysis.intercept；均不可用时默认 true。
     */
    boolean shouldRejectNoMatchingDataset(Agent agent) {
        Map<String, ChatApp> config = agent == null ? null : agent.getChatAppConfig();
        ChatApp intentApp = config == null ? null : config.get(APP_KEY_INTENT_ANALYSIS);
        if (intentApp != null && intentApp.getIntercept() != null) {
            return intentApp.getIntercept();
        }
        ChatApp decomposeApp = config == null ? null : config.get(APP_KEY_QUERY_DECOMPOSE);
        if (decomposeApp != null && decomposeApp.getIntercept() != null) {
            return decomposeApp.getIntercept();
        }
        try {
            ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
            if (parserConfig != null) {
                String noMatchReject = parserConfig.getParameterValue(
                        ParserConfig.NO_MATCH_DATASET_REJECT_ENABLE);
                if (noMatchReject != null) {
                    return noMatchReject.equalsIgnoreCase("true");
                }
                String intentIntercept = parserConfig.getParameterValue(
                        ParserConfig.INTENT_ANALYSIS_INTERCEPT);
                if (intentIntercept != null) {
                    return intentIntercept.equalsIgnoreCase("true");
                }
            }
        } catch (Exception e) {
            log.warn("No-matching-dataset rejection flag resolution failed; "
                    + "falling back to default rejection enabled", e);
        }
        return true;
    }

    /**
     * 将真实无匹配数据集分流到 OUT_OF_SCOPE 拒答通道。
     * 仅当当前 bizStatus 尚未形成更强状态（NONE/NEED_CLARIFICATION）时写入 OUT_OF_SCOPE；
     * 对已有 PARTIAL 不覆盖且返回 false，避免短路产生空 selectedParses。
     *
     * @return true 表示响应已处于拒答态（OUT_OF_SCOPE / NON_DATA_QUERY），调用方应立即短路返回
     */
    private boolean applyOutOfScopeRejection(ParseContext parseContext) {
        IntentDecision.BizStatus current = parseContext.getResponse().getBizStatus();
        if (current == null || current == IntentDecision.BizStatus.NONE
                || current == IntentDecision.BizStatus.NEED_CLARIFICATION) {
            parseContext.setDecompositionWarning(null);
            parseContext.getResponse().setBizStatus(IntentDecision.BizStatus.OUT_OF_SCOPE);
            parseContext.getResponse().setAgentIntro(buildAgentIntro(parseContext.getAgent()));
            parseContext.getResponse()
                    .setDataScopeIntro(buildDataScopeIntro(parseContext.getAgent()));
            parseContext.getResponse()
                    .setErrorMsg("未找到与问题相关的数据集，已超出本助手的数据查询范围。");
        }
        IntentDecision.BizStatus effective = parseContext.getResponse().getBizStatus();
        return effective == IntentDecision.BizStatus.OUT_OF_SCOPE
                || effective == IntentDecision.BizStatus.NON_DATA_QUERY;
    }

    /** 拦截开关：优先取 INTENT_ANALYSIS ChatApp 的显式 intercept（agent 级），
     *  未设置时回退到全局参数 s2.parser.intent-analysis.intercept（默认 false=旁路）。 */
    boolean isIntentIntercept(ChatApp intentApp) {
        try {
            if (intentApp != null && intentApp.getIntercept() != null) {
                return intentApp.getIntercept();
            }
            ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
            String value = parserConfig.getParameterValue(
                    ParserConfig.INTENT_ANALYSIS_INTERCEPT);
            return value != null && value.equalsIgnoreCase("true");
        } catch (Exception e) {
            log.warn("INTENT_ANALYSIS intercept resolution failed; "
                    + "falling back to bypass mode", e);
            return false;
        }
    }

    /** Agent 自我简介：名称 + 描述（无数据集细节，避免在拒答时暴露内部信息）。 */
    String buildAgentIntro(Agent agent) {
        StringBuilder intro = new StringBuilder();
        if (agent != null) {
            if (StringUtils.isNotBlank(agent.getName())) {
                intro.append(agent.getName());
            }
            if (StringUtils.isNotBlank(agent.getDescription())) {
                if (intro.length() > 0) {
                    intro.append("：");
                }
                intro.append(agent.getDescription());
            }
        }
        if (intro.length() > 0) {
            return intro.toString();
        }
        return "我是数据查询助手，专注于基于现有数据集的指标、维度与筛选条件回答数据问题。";
    }

    /**
     * 数据范围简介：基于当前用户可见（agent 绑定的 DATASET 工具）的数据集元数据生成；
     * agent 绑定"全部模型"（-1L）时只给通用说明，不枚举任何数据集。
     * 每项以"数据集名：描述"呈现；描述缺失时仅显示名称；元数据拉取失败/缺失时
     * 回退为"数据集 &lt;id&gt;"占位，保证简介在任何情况下都能生成。
     */
    String buildDataScopeIntro(Agent agent) {
        if (agent == null) {
            return "";
        }
        List<DatasetTool> tools = agent.getParserTools(AgentToolType.DATASET);
        Set<Long> ids = agent.getDataSetIds();
        if (Agent.containsAllModel(agent.getDataSetIds(AgentToolType.DATASET))) {
            return "本助手支持模型内全部数据集的数据查询，可基于指标、维度与时间范围进行筛选统计。";
        }
        if (CollectionUtils.isEmpty(ids)) {
            return "当前数据范围内暂无可用数据集。";
        }
        List<String> names = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (DatasetTool tool : tools) {
            if (tool == null || CollectionUtils.isEmpty(tool.getDataSetIds())) {
                continue;
            }
            for (Long dataSetId : tool.getDataSetIds()) {
                if (dataSetId != null && seen.add(dataSetId)) {
                    names.add(describeDataset(dataSetId));
                }
            }
        }
        if (names.isEmpty()) {
            names = ids.stream().map(id -> "数据集 " + id)
                    .collect(Collectors.toList());
        }
        return "本助手支持的数据集：" + String.join("、", names)
                + "。可基于这些数据集的指标与维度进行查询。";
    }

    /** 依据数据集 ID 生成为"名称：描述"的描述片段；元数据不可用时回退占位。 */
    private String describeDataset(Long dataSetId) {
        String name = null;
        String description = null;
        try {
            DataSetService dataSetService = ContextUtils.getBean(DataSetService.class);
            if (dataSetService != null) {
                DataSetResp resp = dataSetService.getDataSet(dataSetId);
                if (resp != null) {
                    name = resp.getName();
                    description = resp.getDescription();
                }
            }
        } catch (Exception e) {
            log.warn("Failed to load dataset metadata for data scope intro, "
                    + "falling back to id placeholder, dataSetId={}", dataSetId, e);
        }
        if (StringUtils.isBlank(name)) {
            return "数据集 " + dataSetId;
        }
        if (StringUtils.isBlank(description)) {
            return name;
        }
        return name + "：" + description;
    }

    /** 由意图分析结果推导业务拒答状态。 */
    IntentDecision.BizStatus toBizStatus(
            IntentDecision.IntentAnalysisResult result) {
        if (result.getIntent() == IntentDecision.IntentType.NON_DATA_QUERY) {
            result.setBlocked(true);
            return IntentDecision.BizStatus.NON_DATA_QUERY;
        }
        if (result.getIntent() == IntentDecision.IntentType.UNCERTAIN) {
            result.setBlocked(false);
            return IntentDecision.BizStatus.NEED_CLARIFICATION;
        }
        List<IntentDecision.RequirementCoverage> coverages =
                result.getCoverages();
        if (CollectionUtils.isEmpty(coverages)) {
            result.setBlocked(false);
            return IntentDecision.BizStatus.NEED_CLARIFICATION;
        }
        long supported = coverages.stream().filter(coverage ->
                coverage.getState() == IntentDecision.CoverageState.SUPPORTED).count();
        long unsupported = coverages.stream().filter(coverage ->
                coverage.getState() == IntentDecision.CoverageState.UNSUPPORTED).count();
        long uncertain = coverages.stream().filter(coverage ->
                coverage.getState() == IntentDecision.CoverageState.UNCERTAIN).count();
        if (unsupported == coverages.size()) {
            result.setBlocked(true);
            return IntentDecision.BizStatus.OUT_OF_SCOPE;
        }
        if (supported == coverages.size()) {
            result.setBlocked(false);
            return IntentDecision.BizStatus.NONE;
        }
        result.setBlocked(false);
        if (uncertain > 0) {
            return IntentDecision.BizStatus.NEED_CLARIFICATION;
        }
        return IntentDecision.BizStatus.PARTIAL;
    }

    /**
     * 拆解必要性前置判定（第一步：判断必要性）。
     * 在生成拆解计划前，先用 LLM 判断问题是否真的需要多数据集 / 多步推理，避免简单问题为了得到答案而白走一次完整拆解。
     *
     * @return true 表示需要拆解（或无法确定，为保险继续进入计划）；false 表示无需拆解，回退普通解析。
     */
    private boolean checkDecomposeNecessity(ParseContext parseContext, ChatApp decomposeApp,
            ChatModelConfig modelConfig, String question, List<DataSetCandidateInfo> candidates) {
        String necessityPrompt = null;
        Map<String, ChatApp> appConfig = parseContext.getAgent().getChatAppConfig();
        if (appConfig != null) {
            ChatApp necessityApp = appConfig.get(APP_KEY_DECOMPOSE_NECESSITY);
            if (necessityApp != null && necessityApp.isEnable()
                    && StringUtils.isNotBlank(necessityApp.getPrompt())) {
                necessityPrompt = necessityApp.getPrompt();
            }
        }
        String instruction =
                StringUtils.defaultIfBlank(necessityPrompt, DECOMPOSE_NECESSITY_INSTRUCTION);
        Map<String, Object> variables = new HashMap<>();
        variables.put("question", question);
        variables.put("candidate_datasets", buildCandidateSummary(candidates));
        Prompt prompt = PromptTemplate.from(instruction).apply(variables);
        if (prompt.text().length() > MAX_DECOMPOSE_NECESSITY_PROMPT_LENGTH) {
            log.warn("QUERY_DECOMPOSE necessity prompt too long ({}), proceed to plan",
                    prompt.text().length());
            return true;
        }
        ChatModelConfig boundedModelConfig = new ChatModelConfig();
        BeanUtils.copyProperties(modelConfig, boundedModelConfig);
        Long timeout = boundedModelConfig.getTimeOut();
        if (timeout == null || timeout <= 0) {
            log.warn("QUERY_DECOMPOSE necessity model timeout is missing, proceed to plan");
            return true;
        }
        boundedModelConfig.setTimeOut(Math.min(timeout, MAX_DECOMPOSE_NECESSITY_TIMEOUT_SECONDS));
        ChatLanguageModel model = ModelProvider.getChatModel(boundedModelConfig);
        Response<AiMessage> response = model.generate(prompt.toUserMessage());
        String output = response == null || response.content() == null
                ? null : response.content().text();
        KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "QUERY_DECOMPOSE_NECESSITY",
                question, prompt.text(), output, System.currentTimeMillis());
        Boolean need = parseNecessityDecision(output);
        if (Boolean.FALSE.equals(need)) {
            if (hasMultipleQuestions(question)) {
                log.info("QUERY_DECOMPOSE necessity decision ignored: multiple question segments");
                return true;
            }
            log.info("QUERY_DECOMPOSE skipped by necessity decision: {}", output);
            return false;
        }
        if (need == null) {
            log.warn("QUERY_DECOMPOSE necessity output unparsable, proceed to plan: {}", output);
        }
        return true;
    }

    private boolean hasMultipleQuestions(String question) {
        int segments = 0;
        String withoutUrls = URL_PATTERN.matcher(question).replaceAll(" ");
        for (String segment : withoutUrls.split("[?？]+")) {
            if (segment.codePoints().anyMatch(Character::isLetterOrDigit) && ++segments > 1) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析必要性判定输出。仅明确的 false 跳过拆解；true 放行；无法解析返回 null（由调用方决定是否放行）。
     * 只接受明确的 JSON 布尔值或裸布尔值，其他输出交由调用方保守处理。
     */
    Boolean parseNecessityDecision(String output) {
        if (StringUtils.isBlank(output)) {
            return null;
        }
        String text = output.trim();
        if ("true".equalsIgnoreCase(text)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(text)) {
            return Boolean.FALSE;
        }
        try {
            Object value = JSON.parse(text);
            if (value instanceof JSONArray) {
                JSONArray array = (JSONArray) value;
                value = array.size() == 1 ? array.get(0) : null;
            }
            if (value instanceof JSONObject) {
                Object decision = ((JSONObject) value).get("needs_decompose");
                return decision instanceof Boolean ? (Boolean) decision : null;
            }
        } catch (JSONException e) {
            log.warn("QUERY_DECOMPOSE necessity output is not valid JSON: {}", e.getMessage());
        }
        return null;
    }

    String decomposeSkipReason(ParseContext parseContext) {
        if (!parseContext.isAgentEnabled()) {
            return "agent mode is disabled";
        }
        if (!parseContext.enableLLM()) {
            return "LLM is disabled for this request";
        }
        if (parseContext.getRequest().isDecompositionChild()) {
            return "request is a decomposition child";
        }
        if (parseContext.getRequest().getDataSetId() != null) {
            return "request specifies a dataset";
        }
        if (parseContext.getRequest().getSelectedParse() != null) {
            return "request specifies a selected parse";
        }
        Map<String, ChatApp> config = parseContext.getAgent().getChatAppConfig();
        ChatApp app = config == null ? null : config.get(APP_KEY_QUERY_DECOMPOSE);
        return app == null || !app.isEnable() ? "app is not enabled for this agent" : null;
    }

    Prompt buildDecomposePrompt(String instruction, String question, String candidateSummary) {
        return buildDecomposePrompt(instruction, question, candidateSummary, null);
    }

    /**
     * 带覆盖清单的拆解 Prompt 构造：在 instruction 后动态附加已确认可覆盖的需求清单，
     * 要求拆解结果必须完整覆盖这些需求。requirementCoverageSummary 为空时退化为 3 参行为，
     * 不改动既有 QUERY_DECOMPOSE_INSTRUCTION 常量。
     */
    Prompt buildDecomposePrompt(String instruction, String question,
            String candidateSummary, String requirementCoverageSummary) {
        return buildDecomposePrompt(instruction, question, candidateSummary,
                requirementCoverageSummary, null);
    }

    Prompt buildDecomposePrompt(String instruction, String question,
            String candidateSummary, String requirementCoverageSummary,
            String unsupportedRequirementSummary) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("question", question);
        variables.put("candidate_datasets", candidateSummary);
        variables.put("slot", "{{slot}}");
        // Keep the numbered examples in existing prompts as literal text.
        variables.put("1", "{{1}}");
        variables.put("2", "{{2}}");
        String effectiveInstruction = StringUtils.defaultIfBlank(
                instruction, QUERY_DECOMPOSE_INSTRUCTION);
        if (StringUtils.isNotBlank(requirementCoverageSummary)) {
            effectiveInstruction = effectiveInstruction
                    + "\n以下为已确认可覆盖的需求清单，拆解结果必须完整覆盖这些需求：\n"
                    + requirementCoverageSummary;
        }
        if (StringUtils.isNotBlank(unsupportedRequirementSummary)) {
            effectiveInstruction = effectiveInstruction
                    + "\n以下需求已确认超出当前数据范围，无需为其生成子问题，系统将单独向用户说明：\n"
                    + unsupportedRequirementSummary;
        }
        return PromptTemplate.from(effectiveInstruction).apply(variables);
    }

    /** 汇总意图分析中 UNSUPPORTED 的需求清单文本，避免拆解模型把超范围需求强行塞进现有数据集。 */
    String buildUnsupportedRequirementSummary(
            IntentDecision.IntentAnalysisResult intentResult) {
        if (intentResult == null || CollectionUtils.isEmpty(intentResult.getCoverages())) {
            return "";
        }
        Map<Integer, IntentDecision.Requirement> byId = new HashMap<>();
        for (IntentDecision.Requirement requirement : intentResult.getRequirements()) {
            byId.put(requirement.getId(), requirement);
        }
        StringBuilder summary = new StringBuilder();
        for (IntentDecision.RequirementCoverage coverage : intentResult.getCoverages()) {
            if (coverage.getState() != IntentDecision.CoverageState.UNSUPPORTED) {
                continue;
            }
            IntentDecision.Requirement requirement = byId.get(coverage.getRequirementId());
            String description = requirement == null
                    ? String.valueOf(coverage.getRequirementId())
                    : resolveRequirementQueryText(requirement);
            summary.append("- ").append(coverage.getRequirementId())
                    .append(": ").append(description).append("\n");
        }
        return summary.toString();
    }

    /** 汇总意图分析中 SUPPORTED 的需求为覆盖清单文本，供拆解 prompt 校验需求覆盖率。 */
    String buildRequirementCoverageSummary(
            IntentDecision.IntentAnalysisResult intentResult) {
        if (intentResult == null || CollectionUtils.isEmpty(intentResult.getCoverages())) {
            return "";
        }
        Map<Integer, IntentDecision.Requirement> byId = new HashMap<>();
        for (IntentDecision.Requirement requirement : intentResult.getRequirements()) {
            byId.put(requirement.getId(), requirement);
        }
        StringBuilder summary = new StringBuilder();
        for (IntentDecision.RequirementCoverage coverage : intentResult.getCoverages()) {
            if (coverage.getState() != IntentDecision.CoverageState.SUPPORTED) {
                continue;
            }
            IntentDecision.Requirement requirement = byId.get(coverage.getRequirementId());
            String description = requirement == null
                    ? String.valueOf(coverage.getRequirementId())
                    : requirement.getDescription();
            summary.append("- ").append(coverage.getRequirementId())
                    .append(": ").append(description)
                    .append("（候选数据集 ").append(coverage.getSupportedDataSetIds())
                    .append("）\n");
        }
        return summary.toString();
    }

    String buildCandidateSummary(List<DataSetCandidateInfo> candidates) {
        StringBuilder summary = new StringBuilder();
        for (DataSetCandidateInfo candidate : candidates) {
            DataSetSchema schema = candidate.getDataSetSchema();
            String dataSetName = StringUtils.defaultIfBlank(candidate.getDataSetName(),
                    schema.getDataSet().getName());
            summary.append("dataSetId=").append(candidate.getDataSetId())
                    .append(", name=").append(dataSetName)
                    .append(", score=").append(candidate.getScore());
            if (StringUtils.isNotBlank(schema.getDataSet().getDescription())) {
                summary.append(", description=").append(schema.getDataSet().getDescription());
            }
            summary.append("\nMetrics:");
            schema.getMetrics().stream().sorted(Comparator.comparing(SchemaElement::getName))
                    .forEach(element -> appendElement(summary, element));
            summary.append("\nDimensions:");
            schema.getDimensions().stream().sorted(Comparator.comparing(SchemaElement::getName))
                    .forEach(element -> appendElement(summary, element));
            summary.append("\n");
        }
        return summary.toString();
    }

    private void appendElement(StringBuilder summary, SchemaElement element) {
        summary.append(" [").append(element.getName()).append("]");
        if (StringUtils.isNotBlank(element.getBizName())) {
            summary.append(" (").append(element.getBizName()).append(")");
        }
        if (!CollectionUtils.isEmpty(element.getAlias())) {
            summary.append(" alias=").append(String.join(",", element.getAlias()));
        }
        if (StringUtils.isNotBlank(element.getDescription())) {
            summary.append(" - ").append(element.getDescription());
        }
    }

    void normalizeSubQuestions(List<SubQuestion> subQuestions) {
        if (CollectionUtils.isEmpty(subQuestions)) {
            return;
        }
        for (SubQuestion subQuestion : subQuestions) {
            if (subQuestion == null) {
                continue;
            }
            if (subQuestion.getDependsOn() != null
                    && StringUtils.isNotBlank(subQuestion.getRewrittenQuestion())) {
                subQuestion.setRewrittenQuestion(
                        subQuestion.getRewrittenQuestion()
                                .replace("{{" + subQuestion.getDependsOn() + "}}", "{{slot}}"));
            }
            if (subQuestion.getDependsOn() == null) {
                continue;
            }
            String slot = subQuestion.getDependencySlot();
            if (StringUtils.isBlank(slot)
                    || slot.matches("\\{\\{.*\\}\\}")
                    || slot.matches("\\d+")) {
                SubQuestion upstream = subQuestions.stream()
                        .filter(candidate -> candidate != null
                                && Objects.equals(candidate.getId(),
                                        subQuestion.getDependsOn()))
                        .findFirst()
                        .orElse(null);
                slot = inferDependencySlot(upstream);
            }
            subQuestion.setDependencySlot(slot);
        }
    }

    private String inferDependencySlot(SubQuestion upstream) {
        if (upstream == null || StringUtils.isBlank(upstream.getRewrittenQuestion())) {
            return null;
        }
        String upstreamQuestion = upstream.getRewrittenQuestion().toLowerCase(Locale.ROOT);
        if (upstreamQuestion.contains("页面") || upstreamQuestion.contains("page")) {
            return "页面";
        }
        if (upstreamQuestion.contains("部门") || upstreamQuestion.contains("department")) {
            return "部门";
        }
        if (upstreamQuestion.contains("用户名") || upstreamQuestion.contains("user_name")
                || upstreamQuestion.contains("username")) {
            return "用户名";
        }
        if (upstreamQuestion.contains("日期") || upstreamQuestion.contains("date")) {
            return "数据日期";
        }
        return null;
    }

    String validateSubQuestions(List<SubQuestion> subQuestions,
            List<DataSetCandidateInfo> candidates) {
        if (CollectionUtils.isEmpty(subQuestions)
                || subQuestions.size() > MAX_DECOMPOSE_SUBQUESTIONS) {
            return "empty or oversized subquestion list";
        }
        Set<Long> allowedDataSetIds = candidates.stream().map(DataSetCandidateInfo::getDataSetId)
                .collect(Collectors.toSet());
        Set<String> uniqueQuestions = new HashSet<>();
        for (int i = 0; i < subQuestions.size(); i++) {
            SubQuestion subQuestion = subQuestions.get(i);
            if (subQuestion == null || !Objects.equals(subQuestion.getId(), i + 1)
                    || subQuestion.getDataSetId() == null
                    || !allowedDataSetIds.contains(subQuestion.getDataSetId())
                    || StringUtils.isBlank(subQuestion.getRewrittenQuestion())
                    || subQuestion.getRewrittenQuestion().length()
                            > MAX_DECOMPOSE_QUESTION_LENGTH) {
                return "missing, invalid, or unauthorized subquestion fields";
            }
            String deduplicationKey = subQuestion.getDataSetId() + "\n"
                    + subQuestion.getRewrittenQuestion().trim();
            if (!uniqueQuestions.add(deduplicationKey)) {
                return "duplicate subquestion";
            }
            String questionWithoutSlot = subQuestion.getRewrittenQuestion().replace("{{slot}}", "");
            if (questionWithoutSlot.contains("{{") || questionWithoutSlot.contains("}}")) {
                return "invalid dependency placeholder";
            }
            if (subQuestion.getDependsOn() != null) {
                if (subQuestion.getDependsOn() < 1
                        || subQuestion.getDependsOn() >= subQuestion.getId()
                        || StringUtils.isBlank(subQuestion.getDependencySlot())
                        || !subQuestion.getRewrittenQuestion().contains("{{slot}}")) {
                    return "invalid dependency or slot reference";
                }
                SubQuestion upstream = subQuestions.get(subQuestion.getDependsOn() - 1);
                DataSetSchema upstreamSchema = candidates.stream()
                        .filter(candidate -> Objects.equals(candidate.getDataSetId(),
                                upstream.getDataSetId()) && candidate.getDataSetSchema() != null)
                        .map(DataSetCandidateInfo::getDataSetSchema).findFirst().orElse(null);
                DataSetSchema dependentSchema = candidates.stream()
                        .filter(candidate -> Objects.equals(candidate.getDataSetId(),
                                subQuestion.getDataSetId()) && candidate.getDataSetSchema() != null)
                        .map(DataSetCandidateInfo::getDataSetSchema).findFirst().orElse(null);
                if (!hasCompatibleDependency(upstream, upstreamSchema, subQuestion,
                        dependentSchema)) {
                    return "dependency slot does not match the upstream and dependent fields";
                }
            } else if (StringUtils.isNotBlank(subQuestion.getDependencySlot())
                    || subQuestion.getRewrittenQuestion().contains("{{slot}}")) {
                return "slot specified without a dependency";
            }
        }
        return null;
    }

    private boolean hasCompatibleDependency(SubQuestion upstream, DataSetSchema upstreamSchema,
            SubQuestion dependent, DataSetSchema dependentSchema) {
        List<SchemaElement> upstreamElements = dependencyElements(upstreamSchema);
        List<SchemaElement> dependentElements = dependencyElements(dependentSchema);
        String slot = dependent.getDependencySlot().toLowerCase(Locale.ROOT);
        String upstreamQuestion = upstream.getRewrittenQuestion().toLowerCase(Locale.ROOT);
        String dependentQuestion = dependent.getRewrittenQuestion().toLowerCase(Locale.ROOT);
        for (SchemaElement upstreamElement : upstreamElements) {
            Set<String> upstreamNames = dependencyNames(upstreamElement);
            if (!upstreamNames.contains(slot)
                    || upstreamNames.stream().noneMatch(upstreamQuestion::contains)) {
                continue;
            }
            for (SchemaElement dependentElement : dependentElements) {
                Set<String> dependentNames = dependencyNames(dependentElement);
                if (dependentNames.stream().anyMatch(upstreamNames::contains)
                        && dependentNames.stream().anyMatch(dependentQuestion::contains)) {
                    return true;
                }
            }
        }
        return false;
    }

    private List<SchemaElement> dependencyElements(DataSetSchema schema) {
        List<SchemaElement> elements = new ArrayList<>();
        if (schema != null) {
            if (schema.getDimensions() != null) {
                elements.addAll(schema.getDimensions());
            }
            if (schema.getMetrics() != null) {
                elements.addAll(schema.getMetrics());
            }
        }
        elements.removeIf(Objects::isNull);
        return elements;
    }

    private Set<String> dependencyNames(SchemaElement element) {
        Set<String> names = new HashSet<>();
        if (StringUtils.isNotBlank(element.getName())) {
            names.add(element.getName().toLowerCase(Locale.ROOT));
        }
        if (StringUtils.isNotBlank(element.getBizName())) {
            names.add(element.getBizName().toLowerCase(Locale.ROOT));
        }
        if (element.getAlias() != null) {
            element.getAlias().stream().filter(StringUtils::isNotBlank)
                    .map(name -> name.toLowerCase(Locale.ROOT)).forEach(names::add);
        }
        return names;
    }

    String validateChildFilters(QueryFilters filters, DataSetSchema schema) {
        if (filters == null || CollectionUtils.isEmpty(filters.getFilters())) {
            return null;
        }
        List<SchemaElement> elements = new ArrayList<>();
        if (schema != null) {
            if (schema.getMetrics() != null) {
                elements.addAll(schema.getMetrics());
            }
            if (schema.getDimensions() != null) {
                elements.addAll(schema.getDimensions());
            }
        }
        for (QueryFilter filter : filters.getFilters()) {
            if (filter == null || StringUtils.isBlank(filter.getName())
                    || filter.getOperator() == FilterOperatorEnum.SQL_PART
                    || filter.getOperator() == FilterOperatorEnum.EXISTS) {
                return "无法确定筛选条件是否适用于该数据集";
            }
            boolean matched = elements.stream().filter(Objects::nonNull).anyMatch(element ->
                    (filter.getElementID() == null
                            || filter.getElementID().equals(element.getId()))
                    && (StringUtils.equalsIgnoreCase(filter.getName(), element.getName())
                            || StringUtils.equalsIgnoreCase(filter.getName(), element.getBizName())
                            || (element.getAlias() != null && element.getAlias().stream()
                                    .anyMatch(alias -> StringUtils.equalsIgnoreCase(
                                            filter.getName(), alias)))));
            if (!matched) {
                return "筛选条件无法应用于该数据集: " + filter.getName();
            }
        }
        return null;
    }

    private boolean parseSubQuestions(ParseContext parseContext, QueryNLReq originalRequest,
            List<SubQuestion> subQuestions, ChatLayerService chatLayerService) {
        List<SubQuestionGroup> groups = new ArrayList<>();
        List<SemanticParseInfo> allParses = new ArrayList<>();
        long startTime = System.currentTimeMillis();
        for (SubQuestion subQuestion : subQuestions) {
            SubQuestionGroup group = new SubQuestionGroup();
            group.setSubQuestionId(subQuestion.getId());
            group.setRewrittenQuestion(subQuestion.getRewrittenQuestion());
            group.setDataSetId(subQuestion.getDataSetId());
            group.setDependsOn(subQuestion.getDependsOn());
            group.setDependencySlot(subQuestion.getDependencySlot());
            groups.add(group);
            if (StringUtils.isNotBlank(subQuestion.getCannotAnswerReason())) {
                group.setStatus(SubQuestionGroup.GroupStatus.FAILED);
                group.setErrorMsg(subQuestion.getCannotAnswerReason());
                continue;
            }
            if (subQuestion.getDependsOn() != null) {
                group.setStatus(SubQuestionGroup.GroupStatus.PENDING);
                continue;
            }
            try {
                QueryNLReq childRequest = copyQueryRequest(originalRequest);
                childRequest.setQueryText(subQuestion.getRewrittenQuestion());
                childRequest.setDataSetId(subQuestion.getDataSetId());
                childRequest.setDataSetIds(Collections.singleton(subQuestion.getDataSetId()));
                childRequest.setSelectedParseInfo(null);
                childRequest.setContextParseInfo(null);
                childRequest.setDecompositionChild(true);
                childRequest.setPreserveDataSetCandidates(false);
                addDynamicExemplars(parseContext, childRequest);
                ParseResp childResponse = chatLayerService.parse(childRequest);
                List<SemanticParseInfo> candidatesForQuestion = childResponse.getSelectedParses()
                        .stream()
                        .filter(parse -> Objects.equals(parse.getDataSetId(),
                                subQuestion.getDataSetId())
                                && parse.getSqlInfo() != null
                                && StringUtils.isNotBlank(parse.getSqlInfo().getQuerySQL()))
                        .collect(Collectors.toList());
                if (CollectionUtils.isEmpty(candidatesForQuestion)) {
                    group.setStatus(SubQuestionGroup.GroupStatus.FAILED);
                    group.setErrorMsg(StringUtils.defaultIfBlank(childResponse.getErrorMsg(),
                            "No executable parse candidates"));
                    continue;
                }
                int showCount = Integer.parseInt(ContextUtils.getBean(ParserConfig.class)
                        .getParameterValue(PARSER_SHOW_COUNT));
                if (showCount <= 0) {
                    group.setStatus(SubQuestionGroup.GroupStatus.FAILED);
                    group.setErrorMsg("Parser show count must be positive");
                    continue;
                }
                List<SemanticParseInfo> topParses = candidatesForQuestion.subList(0,
                        Math.min(showCount, candidatesForQuestion.size()));
                for (SemanticParseInfo parse : topParses) {
                    Map<String, Object> properties = parse.getProperties();
                    if (properties == null) {
                        properties = new HashMap<>();
                        parse.setProperties(properties);
                    }
                    properties.put("subQuestionId", subQuestion.getId());
                    properties.put("subQuestionText", subQuestion.getRewrittenQuestion());
                    properties.put("originalQuestion", parseContext.getRequest().getQueryText());
                    allParses.add(parse);
                }
                group.setCandidateParses(topParses);
                group.setStatus(SubQuestionGroup.GroupStatus.SUCCEEDED);
            } catch (Exception e) {
                group.setStatus(SubQuestionGroup.GroupStatus.FAILED);
                group.setErrorMsg("Subquestion parsing failed");
                log.warn("QUERY_DECOMPOSE subquestion {} failed", subQuestion.getId(), e);
            }
        }

        if (CollectionUtils.isEmpty(allParses)) {
            if (originalRequest.getQueryFilters() != null
                    && CollectionUtils.isNotEmpty(originalRequest.getQueryFilters().getFilters())) {
                String errors = groups.stream()
                        .filter(group -> StringUtils.isNotBlank(group.getErrorMsg()))
                        .map(group -> "子问题 " + group.getSubQuestionId() + ": " + group.getErrorMsg())
                        .collect(Collectors.joining("; "));
                ChatParseResp response = parseContext.getResponse();
                response.setState(ParseResp.ParseState.FAILED);
                response.setDecompositionStatus("FAILED");
                response.setErrorMsg(StringUtils.defaultIfBlank(errors,
                        "无法在子问题中安全应用筛选条件"));
                return true;
            }
            log.warn("QUERY_DECOMPOSE produced no executable candidates; falling back to the "
                    + "existing parser path");
            return false;
        }

        for (SubQuestion dependent : subQuestions) {
            if (dependent.getDependsOn() == null) {
                continue;
            }
            SubQuestionGroup upstream = groups.get(dependent.getDependsOn() - 1);
            SubQuestionGroup group = groups.get(dependent.getId() - 1);
            if (group.getStatus() == SubQuestionGroup.GroupStatus.FAILED) {
                continue;
            }
            if (upstream.getStatus() == SubQuestionGroup.GroupStatus.PENDING) {
                continue;
            }
            if (upstream.getStatus() != SubQuestionGroup.GroupStatus.SUCCEEDED) {
                group.setStatus(SubQuestionGroup.GroupStatus.FAILED);
                group.setErrorMsg("Upstream subquestion has no parse candidate");
                continue;
            }
            for (SemanticParseInfo parse : upstream.getCandidateParses()) {
                Map<String, Object> properties = parse.getProperties();
                if (properties == null) {
                    properties = new HashMap<>();
                    parse.setProperties(properties);
                }
                Object existing = properties.get("pendingSubQuestions");
                List<SubQuestion> pending = new ArrayList<>();
                if (existing instanceof List<?>) {
                    for (Object item : (List<?>) existing) {
                        if (item instanceof SubQuestion) {
                            pending.add((SubQuestion) item);
                        }
                    }
                }
                pending.add(dependent);
                properties.put("pendingSubQuestions", pending);
            }
        }

        SemanticParseInfo.sort(allParses);
        ChatParseResp response = parseContext.getResponse();
        response.setSelectedParses(allParses);
        response.setAllParses(new ArrayList<>(allParses));
        response.setSubQuestionGroups(groups);
        boolean incomplete = groups.stream().anyMatch(group ->
                group.getStatus() != SubQuestionGroup.GroupStatus.SUCCEEDED);
        List<SubQuestionGroup> groupSummaries = groups.stream().map(group -> {
            SubQuestionGroup summary = new SubQuestionGroup();
            summary.setSubQuestionId(group.getSubQuestionId());
            summary.setRewrittenQuestion(group.getRewrittenQuestion());
            summary.setDataSetId(group.getDataSetId());
            summary.setDependsOn(group.getDependsOn());
            summary.setDependencySlot(group.getDependencySlot());
            summary.setStatus(group.getStatus());
            summary.setErrorMsg(group.getErrorMsg());
            return summary;
        }).collect(Collectors.toList());
        for (SemanticParseInfo parse : allParses) {
            Map<String, Object> properties = parse.getProperties();
            if (properties == null) {
                properties = new HashMap<>();
                parse.setProperties(properties);
            }
            properties.put("subQuestionGroups", groupSummaries);
        }
        response.setDecompositionStatus(incomplete ? "PARTIAL" : "SUCCEEDED");
        response.setState(ParseResp.ParseState.COMPLETED);
        response.getParseTimeCost().setParseTime(System.currentTimeMillis() - startTime);
        return true;
    }

    void linkDependentSubQuestions(List<SubQuestion> subQuestions) {
        for (SubQuestion subQuestion : subQuestions) {
            if (subQuestion.getDependsOn() == null
                    || StringUtils.isNotBlank(subQuestion.getCannotAnswerReason())) {
                continue;
            }
            SubQuestion upstream = subQuestions.get(subQuestion.getDependsOn() - 1);
            if (upstream.getPendingSubQuestions() == null) {
                upstream.setPendingSubQuestions(new ArrayList<>());
            }
            upstream.getPendingSubQuestions().add(subQuestion);
        }
    }

    private void attachPendingSubQuestions(ParseContext parseContext) {
        if (!parseContext.getRequest().isDecompositionChild()
                || CollectionUtils.isEmpty(parseContext.getRequest().getPendingSubQuestions())) {
            return;
        }
        Long requestedDataSetId = parseContext.getRequest().getDataSetId();
        for (SemanticParseInfo parse : parseContext.getResponse().getSelectedParses()) {
            if (!Objects.equals(requestedDataSetId, parse.getDataSetId())) {
                log.warn("Pending subquestions were not attached because the parse dataset differs "
                        + "from the requested dataset");
                continue;
            }
            Map<String, Object> properties = parse.getProperties();
            if (properties == null) {
                properties = new HashMap<>();
                parse.setProperties(properties);
            }
            properties.put("pendingSubQuestions",
                    new ArrayList<>(parseContext.getRequest().getPendingSubQuestions()));
        }
    }

    private QueryNLReq copyQueryRequest(QueryNLReq source) {
        QueryNLReq copy = new QueryNLReq();
        BeanUtils.copyProperties(source, copy);
        copy.setDataSetIds(source.getDataSetIds() == null
                ? Collections.emptySet() : new HashSet<>(source.getDataSetIds()));
        copy.setDynamicExemplars(source.getDynamicExemplars() == null
                ? new ArrayList<>() : new ArrayList<>(source.getDynamicExemplars()));
        copy.setChatAppConfig(copyChatAppConfig(source.getChatAppConfig()));
        return copy;
    }

    private Map<String, ChatApp> copyChatAppConfig(Map<String, ChatApp> source) {
        if (source == null) {
            return Collections.emptyMap();
        }
        Map<String, ChatApp> copy = new HashMap<>();
        source.forEach((key, app) -> {
            if (app == null) {
                return;
            }
            ChatApp appCopy = new ChatApp();
            BeanUtils.copyProperties(app, appCopy);
            if (app.getChatModelConfig() != null) {
                ChatModelConfig modelConfig = new ChatModelConfig();
                BeanUtils.copyProperties(app.getChatModelConfig(), modelConfig);
                appCopy.setChatModelConfig(modelConfig);
            }
            copy.put(key, appCopy);
        });
        return copy;
    }

    private String generateSchemaPrompt(List<SchemaElementMatch> elementMatches) {
        List<String> metrics = new ArrayList<>();
        List<String> dimensions = new ArrayList<>();
        List<String> values = new ArrayList<>();

        for (SchemaElementMatch match : elementMatches) {
            if (match.getElement().getType().equals(SchemaElementType.METRIC)) {
                metrics.add(match.getWord());
            } else if (match.getElement().getType().equals(SchemaElementType.DIMENSION)) {
                dimensions.add(match.getWord());
            } else if (match.getElement().getType().equals(SchemaElementType.VALUE)) {
                values.add(match.getWord());
            }
        }

        StringBuilder prompt = new StringBuilder();
        prompt.append(String.format("'metrics:':[%s]", String.join(",", metrics)));
        prompt.append(",");
        prompt.append(String.format("'dimensions:':[%s]", String.join(",", dimensions)));
        prompt.append(",");
        prompt.append(String.format("'values:':[%s]", String.join(",", values)));

        return prompt.toString();
    }

    private List<QueryResp> getHistoryQueries(int chatId, int multiNum) {
        ChatManageService chatManageService = ContextUtils.getBean(ChatManageService.class);
        List<QueryResp> contextualParseInfoList = chatManageService.getChatQueries(chatId).stream()
                .filter(q -> Objects.nonNull(q.getQueryResult())
                        && q.getQueryResult().getQueryState() == QueryState.SUCCESS)
                .collect(Collectors.toList());

        List<QueryResp> contextualList = contextualParseInfoList.subList(0,
                Math.min(multiNum, contextualParseInfoList.size()));
        Collections.reverse(contextualList);
        return contextualList;
    }

    private void addDynamicExemplars(ParseContext parseContext, QueryNLReq queryNLReq) {
        ExemplarServiceImpl exemplarManager = ContextUtils.getBean(ExemplarServiceImpl.class);
        EmbeddingConfig embeddingConfig = ContextUtils.getBean(EmbeddingConfig.class);
        String memoryCollectionName =
                embeddingConfig.getMemoryCollectionName(parseContext.getAgent().getId());
        ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
        int exemplarRecallNumber =
                Integer.parseInt(parserConfig.getParameterValue(PARSER_EXEMPLAR_RECALL_NUMBER));
        List<Text2SQLExemplar> exemplars = exemplarManager.recallExemplars(memoryCollectionName,
                queryNLReq.getQueryText(), exemplarRecallNumber);
        queryNLReq.getDynamicExemplars().addAll(exemplars);
        parseContext.getResponse().setUsedExemplars(exemplars);
    }
}
