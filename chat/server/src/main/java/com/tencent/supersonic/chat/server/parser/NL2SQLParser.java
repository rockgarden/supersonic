package com.tencent.supersonic.chat.server.parser;

import com.google.common.collect.Lists;
import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.QueryPlan;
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
import com.tencent.supersonic.common.service.impl.ExemplarServiceImpl;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.enums.MapModeEnum;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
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
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_SHOW_COUNT;

@Slf4j
public class NL2SQLParser implements ChatQueryParser {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY_MULTI_TURN = "REWRITE_MULTI_TURN";
    public static final String APP_KEY_QUERY_DECOMPOSE = QueryNLReq.APP_KEY_QUERY_DECOMPOSE;
    public static final String APP_KEY_QUERY_PLANNER = QueryNLReq.APP_KEY_QUERY_PLANNER;
    /** 拆解必要性前置判定场景：拆解计划前先判定问题是否真的需要多数据集 / 多步拆解 */
    public static final String APP_KEY_DECOMPOSE_NECESSITY = "QUERY_DECOMPOSE_NECESSITY";
    /** 意图识别与需求分析前置场景：区分非数据查询、提取原子需求、按需求做数据集覆盖三态判定 */
    public static final String APP_KEY_INTENT_ANALYSIS = QueryNLReq.APP_KEY_INTENT_ANALYSIS;
    static final int MAX_DECOMPOSE_DATASETS = 8;
    static final int MAX_DECOMPOSE_SUBQUESTIONS = 8;
    static final int MAX_DECOMPOSE_QUESTION_LENGTH = 2000;
    static final int MAX_DECOMPOSE_PROMPT_LENGTH = 12000;
    static final long MAX_DECOMPOSE_TIMEOUT_SECONDS = 30L;
    static final int MAX_INTENT_ANALYSIS_PROMPT_LENGTH = 4000;
    static final long MAX_INTENT_ANALYSIS_TIMEOUT_SECONDS = 30L;
    static final int MAX_PLANNER_ATTEMPTS = 2;
    static final String QUERY_DECOMPOSE_INSTRUCTION = ""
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
    static final int MAX_DECOMPOSE_NECESSITY_PROMPT_LENGTH = 4000;
    static final long MAX_DECOMPOSE_NECESSITY_TIMEOUT_SECONDS = 30L;
    static final String DECOMPOSE_NECESSITY_INSTRUCTION = ""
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
    static final String INTENT_ANALYSIS_INSTRUCTION = ""
            + "#任务：判断用户输入是否包含需要执行实际数据查询的需求，若包含则将其中的所有独立诉求拆解为原子需求清单。"
            + "\n#规则："
            + "\n1. 严格区分“执行实际数据查询”与“询问能力/元信息”："
            + "\n   - DATA_QUERY：用户要求实际查询、统计或筛选出具体数据结果（例如“查昨天各部门访问次数”“利润最高的品牌 Top 3”）。"
            + "\n   - NON_DATA_QUERY：整个用户输入完全不包含实际查数需求，包括：①纯闲聊、问候、写作、代码等无关内容；"
            + "②询问助理能力、功能边界、是否支持某类计算/操作/外部能力，或询问支持哪些数据集/指标/维度/时间字段/提问示例等元信息咨询"
            + "（例如“你能做什么”“你能查哪些数据”“某数据集有哪些指标”“支持跨表关联计算吗”“支持查实时天气吗”）。"
            + "凡是询问“能不能/支不支持某能力或功能”而非请求返回具体数据结果的，一律归为 NON_DATA_QUERY，且 requirements 必须为 []。"
            + "\n2. 只要用户输入中包含至少一个数据查询需求，即使同时夹杂其他非数据查询或外部信息诉求（如查天气、查新闻等可能超出当前数据范围的问题），整体仍必须返回 intent=DATA_QUERY，切勿因为包含其他诉求而整体判为 NON_DATA_QUERY。"
            + "\n3. 无法确认是否为数据查询（如措辞含糊、缺少主体或追问指代，"
            + "例如‘按部门呢？’‘去年呢？’）时返回 intent=UNCERTAIN，不要猜测。"
            + "\n4. 当 intent=DATA_QUERY 时，必须将用户输入中所有独立的查询/信息诉求拆成原子需求（包括疑似外部或超出数据范围的诉求，例如‘顺便查一下杭州的天气’，交由后续步骤判断数据覆盖；纯礼貌寒暄如‘你好’无需作为需求），每项需求包含：id（从 1 开始连续编号）、source（原文中非重复连续子串，禁止拼凑或编造）、description（该需求的完整描述）。"
            + "\n5. 只返回合法 JSON 对象，禁止输出思考推演或重复键；reason 必须为一句简述（不超过 30 字）："
            + "{\"intent\": \"DATA_QUERY\"或\"NON_DATA_QUERY\"或\"UNCERTAIN\","
            + " \"requirements\": [{\"id\": 1, \"source\": \"原文子串\", \"description\": \"需求描述\"}], \"reason\": \"简短判断依据\"}。"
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
        ChatAppManager.register(APP_KEY_QUERY_PLANNER,
                ChatApp.builder().name("意图与问题规划").appModule(AppModule.CHAT)
                        .description("识别意图、判断数据范围并规划查询步骤")
                        .enable(false).build());
    }

    public boolean accept(ParseContext parseContext) {
        return parseContext.enableNL2SQL();
    }

    private boolean isPlannerEnabled(Agent agent) {
        return QueryPlanner.isPlannerEnabled(agent);
    }

    private ChatApp resolveStepApp(Agent agent, String key) {
        return QueryPlanner.resolveStepApp(agent, key);
    }

    boolean isIntentInterceptForAgent(Agent agent, ChatApp effectiveIntent) {
        if (isPlannerEnabled(agent)) {
            ChatApp planner = agent.getChatAppConfig().get(APP_KEY_QUERY_PLANNER);
            if (planner.getIntercept() != null) {
                return planner.getIntercept();
            }
            return isIntentIntercept(agent.getChatAppConfig().get(APP_KEY_INTENT_ANALYSIS));
        }
        return isIntentIntercept(effectiveIntent);
    }

    public void parseOriginal(ParseContext parseContext) {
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
      long planningStart = System.currentTimeMillis();
      if (parseContext.isAgentEnabled() && parseContext.getAgent() != null) {
          QueryReqConverter.validateRequestDataSetId(parseContext.getRequest(),
                  parseContext.getAgent(), true);
          if (CollectionUtils.isEmpty(parseContext.getAgent().getDataSetIds(AgentToolType.DATASET))) {
              boolean intercepted = isIntentInterceptForAgent(parseContext.getAgent(),
                      resolveStepApp(parseContext.getAgent(), APP_KEY_INTENT_ANALYSIS));
              if (intercepted) {
                  applyOutOfScopeRejection(parseContext);
              } else {
                  parseContext.setNoMatchingDataSet(true);
                  parseContext.getResponse().setState(ParseResp.ParseState.FAILED);
                  parseContext.getResponse().setErrorMsg("未配置可查询的数据集。");
              }
              keyPipelineLog.info("[QUERY_PLANNER] type={}, detectedBizStatus={}, intercepted={}, "
                              + "subQuestionCount=0, costMs={}",
                      intercepted ? QueryPlan.PlanType.OUT_OF_SCOPE : QueryPlan.PlanType.FALLBACK,
                      IntentDecision.BizStatus.OUT_OF_SCOPE, intercepted,
                      System.currentTimeMillis() - planningStart);
              return;
          }
      }
      QueryPlan plan = new QueryPlanner(this::tryIntentAnalysis, this::tryDecompose)
              .plan(parseContext);
      keyPipelineLog.info("[QUERY_PLANNER] type={}, detectedBizStatus={}, intercepted={}, "
                      + "subQuestionCount={}, costMs={}", plan.getType(),
              plan.getDetectedBizStatus(), plan.isIntercepted(), plan.getSubQuestions().size(),
              System.currentTimeMillis() - planningStart);
      if (plan.isIntercepted()) {
          return;
      }
      boolean parsed = false;
      if (plan.getType() == QueryPlan.PlanType.MULTI_STEP) {
          try {
              parsed = parseSubQuestions(parseContext, plan.getQueryRequest(),
                      plan.getSubQuestions(), ContextUtils.getBean(ChatLayerService.class));
          } catch (Exception e) {
              log.warn("Planned subquestions failed; falling back to ordinary parsing", e);
              if (plan.getQueryRequest() != null
                      && plan.getQueryRequest().getQueryFilters() != null
                      && CollectionUtils.isNotEmpty(
                              plan.getQueryRequest().getQueryFilters().getFilters())) {
                  parseContext.setDecompositionWarning(null);
                  parseContext.getResponse().setDecompositionWarning(null);
                  parseContext.getResponse().setState(ParseResp.ParseState.FAILED);
                  parseContext.getResponse().setDecompositionStatus("FAILED");
                  parseContext.getResponse().setErrorMsg("无法在子问题中安全应用筛选条件");
                  parsed = true;
              }
          }
          if (!parsed) {
              parseContext.setDecompositionWarning(
                      "多数据集拆解未完成，已使用原有解析；请确认结果是否覆盖完整问题。");
          }
      }
      if (!parsed) {
          if (parseContext.isAgentEnabled()) {
              parseAgent(parseContext);
          } else {
              parseOriginal(parseContext);
          }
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

    void rewriteMultiTurn(ParseContext parseContext, QueryNLReq queryNLReq) {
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
        long startTime = System.currentTimeMillis();
        Response<AiMessage> response = chatLanguageModel.generate(prompt.toUserMessage());
        String rewrittenQuery = response.content().text();
        KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "QueryRewrite",
                currentMapResult.getQueryText(), prompt.text(), response, startTime);
        queryNLReq.setQueryText(rewrittenQuery);
        log.info("Last Query: {} Current Query: {}, Rewritten Query: {}", lastQuery.getQueryText(),
                currentMapResult.getQueryText(), rewrittenQuery);
    }

    private boolean tryDecompose(ParseContext parseContext) {
        return QueryPlanner.executeDecomposition(this, parseContext);
    }

    /**
     * 意图与需求分析前置节点：判断用户输入是否为数据查询，若是则提取原子需求并按需求做数据集覆盖三态判定。
     *
     * <p>仅在满足以下条件时运行：agent 模式、LLM 启用、非拆解子请求、未显式指定数据集或选中 parse、
     * 且该 agent 启用了 QUERY_PLANNER 或旧 INTENT_ANALYSIS。旁路模式下仅记录观测日志并保持
     * ChatParseResp.bizStatus=NONE（不触发业务拒答短路）；拦截开启且命中拒答条件时返回 true 短路后续解析。
     *
     * @return true 表示已拦截（响应已写入拒答状态），调用方应立即返回
     */
    boolean tryIntentAnalysis(ParseContext parseContext) {
        return QueryPlanner.executeIntentAnalysis(this, parseContext);
    }

    void markIntentUncertain(ParseContext parseContext) {
        parseContext.setPlanUncertain(true);
        parseContext.getResponse().setBizStatus(IntentDecision.BizStatus.NEED_CLARIFICATION);
        parseContext.setDecompositionWarning("意图与需求分析未完成，请核对结果是否完整。");
    }

    IntentDecision.IntentAnalysisResult analyzeIntent(ChatLanguageModel model,
            String instruction, String question, String logTag) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("question", question);
        Prompt prompt = PromptTemplate.from(instruction).apply(variables);
        if (prompt.text().length() > MAX_INTENT_ANALYSIS_PROMPT_LENGTH) {
            return parseIntentOutput(question, null);
        }
        long startTime = System.currentTimeMillis();
        Response<AiMessage> response = model.generate(prompt.toUserMessage());
        String output = response == null || response.content() == null
                ? null : response.content().text();
        KeyPipelineLogUtils.logTimedCall(keyPipelineLog, logTag,
                question, prompt.text(), output, startTime);
        if (output != null && output.length() > MAX_INTENT_ANALYSIS_PROMPT_LENGTH) {
            return parseIntentOutput(question, null);
        }
        return parseIntentOutput(question, output);
    }

    /** 意图节点执行多轮改写。仅在重写结果与原文本确实不同时返回新文本，否则返回 null。 */
    String rewriteMultiTurnIfNeeded(ParseContext parseContext, QueryNLReq queryNLReq) {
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
            QueryNLReq rewriteReq = copyQueryRequest(queryNLReq);
            MapResp currentMapResult = chatLayerService.map(rewriteReq);
            if (currentMapResult == null) {
                return null;
            }
            parseContext.cacheIntentMap(currentMapResult, rewriteReq.getQueryText(),
                    rewriteReq.getDataSetIds());
            Long dataId = lastParseInfo.getDataSetId();
            List<SchemaElementMatch> matchedElements = currentMapResult.getMapInfo() == null
                    ? Collections.emptyList()
                    : currentMapResult.getMapInfo().getMatchedElements(dataId);
            String currMapStr = generateSchemaPrompt(
                    matchedElements == null ? Collections.emptyList() : matchedElements);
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
            long startTime = System.currentTimeMillis();
            Response<AiMessage> response =
                    chatLanguageModel.generate(prompt.toUserMessage());
            String rewrittenQuery = response == null || response.content() == null
                    ? null : response.content().text();
            KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "QueryRewrite",
                    currentMapResult.getQueryText(), prompt.text(), response, startTime);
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
        ChatApp app = resolveStepApp(parseContext.getAgent(), APP_KEY_INTENT_ANALYSIS);
        return app == null || !app.isEnable() ? "app is not enabled for this agent" : null;
    }

    /**
     * 解析意图模型输出为结构化结果。模型失败、输出非法、source 非原文连续子串或重复等不可靠
     * 情况一律置 uncertain=true（放行原路径并带警告），不静默拒答。
     */
    IntentDecision.IntentAnalysisResult parseIntentOutput(String question, String output) {
        return QueryPlanner.parseIntentOutput(question, output);
    }

    /**
     * 按授权范围过滤召回候选，保留含 fallback/分数信息的完整快照用于三态判定。
     * 被 LLM 召回但不在 allowedDataSetIds 内的候选直接过滤且不产生 UNCERTAIN（避免越权泄漏）；
     * 仅当授权范围内也拿不到候选时才置 uncertain。
     */
    List<DataSetCandidateInfo> filterCoverageCandidates(List<DataSetCandidateInfo> candidates,
            Set<Long> allowedDataSetIds, boolean recallFailed,
            IntentDecision.IntentAnalysisResult result) {
        return QueryPlanner.filterCoverageCandidates(candidates, allowedDataSetIds, recallFailed, result);
    }

    /**
     * 逐需求做三态覆盖判定。规则：
     * <ul>
     * <li>无候选且召回失败 → UNCERTAIN（召回失败 ≠ 数据不存在）</li>
     * <li>无候选且真实无匹配（LLM 明确返回 []）→ UNSUPPORTED：授权范围内无可用数据集，可触发 OUT_OF_SCOPE</li>
     * <li>正常候选最高分 ≤ 20（prompt 0~19 档"没有明确相关依据"）
     * → UNSUPPORTED：在已检查的授权范围内有足够依据确认无可用数据集（可触发 OUT_OF_SCOPE）</li>
     * <li>有候选但全部为 fallback 兜底或最高分低于 60 → UNCERTAIN，
     * 附兜底/低分证据（可能是部分支撑或模型分数不可靠）</li>
     * <li>多个候选且需求描述命中跨数据集关联计算正则（对比/比例/JOIN/之比等）→ UNSUPPORTED，
     * 因为执行层不支持跨数据集聚合</li>
     * <li>其余 → SUPPORTED，附命中候选 ID 与分数</li>
     * </ul>
     */
    List<IntentDecision.RequirementCoverage> judgeCoverage(
            List<IntentDecision.Requirement> requirements, List<DataSetCandidateInfo> candidates,
            boolean recallFailed, Set<Long> allowedDataSetIds) {
        return QueryPlanner.judgeCoverage(requirements, candidates, recallFailed, allowedDataSetIds);
    }

    /** 对单条原子需求做三态覆盖判定（SUPPORTED / UNSUPPORTED / UNCERTAIN）。 */
    IntentDecision.RequirementCoverage judgeSingleRequirementCoverage(
            IntentDecision.Requirement requirement, List<DataSetCandidateInfo> candidates,
            boolean recallFailed, boolean multiDataSetScope) {
        return QueryPlanner.judgeSingleRequirementCoverage(requirement, candidates,
                recallFailed, multiDataSetScope);
    }

    /**
     * 多原子需求逐项召回与覆盖判定：避免用整句召回的单一命中数据集误把缺失指标的其他需求也判为 SUPPORTED，
     * 同时将各需求召回候选合并缓存到 ParseContext 供后续 tryDecompose 直接复用。
     */
    void evaluateMultiRequirementCoverage(ParseContext parseContext, QueryNLReq queryNLReq,
            Set<Long> allowedDataSetIds, IntentDecision.IntentAnalysisResult result,
            ChatLayerService chatLayerService) {
        QueryPlanner.evaluateMultiRequirementCoverage(this, parseContext, queryNLReq,
                allowedDataSetIds, result, chatLayerService);
    }

    /** 意图分析已确认“部分需求可支持 + 部分需求明确不支持（超范围或不支持跨库计算）”。 */
    boolean hasPartialUnsupportedIntent(ParseContext parseContext) {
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
    boolean decomposePartialSingleCandidate(ParseContext parseContext, QueryNLReq queryNLReq,
            DataSetCandidateInfo singleCandidate, ChatLayerService chatLayerService) {
        return QueryPlanner.decomposePartialSingleCandidate(this, parseContext, queryNLReq,
                singleCandidate, chatLayerService);
    }

    boolean appendUnsupportedSubQuestions(List<SubQuestion> subQuestions,
            IntentDecision.IntentAnalysisResult result) {
        return QueryPlanner.appendUnsupportedSubQuestions(this, subQuestions, result);
    }

    String resolveRequirementQueryText(IntentDecision.Requirement requirement) {
        return QueryPlanner.resolveRequirementQueryText(requirement);
    }

    String buildUnsupportedReason(IntentDecision.Requirement requirement,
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

    /**
     * 无匹配数据集时的拒答开关解析：
     * 1. 若 agent 的 QUERY_PLANNER 启用且显式设置了 intercept，则采用该值；
     * 2. 否则若 INTENT_ANALYSIS 显式设置了 intercept，则采用该值；
     * 3. 否则若 QUERY_DECOMPOSE 显式设置了 intercept，则采用该值；
     * 4. 否则优先读全局参数 s2.parser.no-match-dataset.reject.enable（默认 true）；
     *    若该参数未配置，回退读 s2.parser.intent-analysis.intercept；均不可用时默认 true。
     */
    boolean shouldRejectNoMatchingDataset(Agent agent) {
        Map<String, ChatApp> config = agent == null ? null : agent.getChatAppConfig();
        ChatApp plannerApp = config == null ? null : config.get(APP_KEY_QUERY_PLANNER);
        if (plannerApp != null && plannerApp.isEnable() && plannerApp.getIntercept() != null) {
            return plannerApp.getIntercept();
        }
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
     * 仅当当前 bizStatus 为 NONE 且未处于 planUncertain / 旁路抑制态时写入 OUT_OF_SCOPE；
     * 对已有 PARTIAL 或 NEED_CLARIFICATION 不覆盖且返回 false，避免短路或将不确定回退误转为拒答。
     *
     * @return true 表示响应已处于拒答态（OUT_OF_SCOPE / NON_DATA_QUERY），调用方应立即短路返回
     */
    boolean applyOutOfScopeRejection(ParseContext parseContext) {
        if (parseContext.isPlanUncertain() || parseContext.isSuppressBusinessRejection()) {
            return false;
        }
        IntentDecision.BizStatus current = parseContext.getResponse().getBizStatus();
        if (current == null || current == IntentDecision.BizStatus.NONE) {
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
        Set<Long> datasetToolIds = agent.getDataSetIds(AgentToolType.DATASET);
        if (Agent.containsAllModel(datasetToolIds)) {
            return "本助手支持模型内全部数据集的数据查询，可基于指标、维度与时间范围进行筛选统计。";
        }
        if (CollectionUtils.isEmpty(datasetToolIds)) {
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
            names = datasetToolIds.stream().map(id -> "数据集 " + id)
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
    IntentDecision.BizStatus toBizStatus(IntentDecision.IntentAnalysisResult result) {
        return QueryPlanner.toBizStatus(result);
    }

    /**
     * 拆解必要性前置判定（第一步：判断必要性）。
     * 在生成拆解计划前，先用 LLM 判断问题是否真的需要多数据集 / 多步推理，避免简单问题为了得到答案而白走一次完整拆解。
     *
     * @return true 表示需要拆解（或无法确定，为保险继续进入计划）；false 表示无需拆解，回退普通解析。
     */
    boolean checkDecomposeNecessity(ParseContext parseContext, ChatApp decomposeApp,
            ChatModelConfig modelConfig, String question, List<DataSetCandidateInfo> candidates) {
        return QueryPlanner.checkDecomposeNecessity(this, parseContext, decomposeApp,
                modelConfig, question, candidates);
    }

    /**
     * 解析必要性判定输出。仅明确的 false 跳过拆解；true 放行；无法解析返回 null（由调用方决定是否放行）。
     * 只接受明确的 JSON 布尔值或裸布尔值，其他输出交由调用方保守处理。
     */
    Boolean parseNecessityDecision(String output) {
        return QueryPlanner.parseNecessityDecision(output);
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
        ChatApp app = resolveStepApp(parseContext.getAgent(), APP_KEY_QUERY_DECOMPOSE);
        return app == null || !app.isEnable() ? "app is not enabled for this agent" : null;
    }

    Prompt buildDecomposePrompt(String instruction, String question, String candidates) {
        return QueryPlanner.buildDecomposePrompt(instruction, question, candidates);
    }

    Prompt buildDecomposePrompt(String instruction, String question, String candidates, String coverage) {
        return QueryPlanner.buildDecomposePrompt(instruction, question, candidates, coverage);
    }

    Prompt buildDecomposePrompt(String instruction, String question, String candidates,
            String coverage, String unsupported) {
        return QueryPlanner.buildDecomposePrompt(instruction, question, candidates, coverage, unsupported);
    }

    String buildUnsupportedRequirementSummary(IntentDecision.IntentAnalysisResult result) {
        return QueryPlanner.buildUnsupportedRequirementSummary(result);
    }

    String buildRequirementCoverageSummary(IntentDecision.IntentAnalysisResult result) {
        return QueryPlanner.buildRequirementCoverageSummary(result);
    }

    String buildCandidateSummary(List<DataSetCandidateInfo> candidates) {
        return QueryPlanner.buildCandidateSummary(candidates);
    }

    void normalizeSubQuestions(List<SubQuestion> subQuestions) {
        QueryPlanner.normalizeSubQuestions(subQuestions);
    }

    String validateSubQuestions(List<SubQuestion> subQuestions, List<DataSetCandidateInfo> candidates) {
        return QueryPlanner.validateSubQuestions(subQuestions, candidates);
    }

    String validateChildFilters(QueryFilters filters, DataSetSchema schema) {
        return QueryPlanner.validateChildFilters(filters, schema);
    }

    boolean prepareOrParseSubQuestions(ParseContext parseContext, QueryNLReq originalRequest,
            List<SubQuestion> subQuestions, ChatLayerService chatLayerService) {
        if (parseContext.isCollectSubQuestions()) {
            parseContext.setPlannedQueryRequest(originalRequest);
            parseContext.setPlannedSubQuestions(subQuestions);
            return true;
        }
        return parseSubQuestions(parseContext, originalRequest, subQuestions, chatLayerService);
    }

    private static final class ChildParseOutcome {
        private final SubQuestion subQuestion;
        private final SubQuestionGroup group;
        private final ParseResp response;
        private final List<Text2SQLExemplar> exemplars;
        private final Exception error;

        private ChildParseOutcome(SubQuestion subQuestion, SubQuestionGroup group,
                ParseResp response, List<Text2SQLExemplar> exemplars, Exception error) {
            this.subQuestion = subQuestion;
            this.group = group;
            this.response = response;
            this.exemplars = exemplars;
            this.error = error;
        }
    }

    private boolean parseSubQuestions(ParseContext parseContext, QueryNLReq originalRequest,
            List<SubQuestion> subQuestions, ChatLayerService chatLayerService) {
        List<SubQuestionGroup> groups = new ArrayList<>();
        List<SemanticParseInfo> allParses = new ArrayList<>();
        long startTime = System.currentTimeMillis();
        List<SubQuestion> runnableQuestions = new ArrayList<>();
        List<SubQuestionGroup> runnableGroups = new ArrayList<>();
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
            runnableQuestions.add(subQuestion);
            runnableGroups.add(group);
        }

        int maxConcurrency = QueryPlanner.resolveSubQuestionMaxConcurrency();
        Executor executor = runnableQuestions.size() > 1 && maxConcurrency > 1
                ? QueryPlanner.resolvePlannerExecutor() : Runnable::run;
        ExemplarServiceImpl exemplarManager = runnableQuestions.isEmpty()
                ? null : ContextUtils.getBean(ExemplarServiceImpl.class);
        EmbeddingConfig embeddingConfig = runnableQuestions.isEmpty()
                ? null : ContextUtils.getBean(EmbeddingConfig.class);
        ParserConfig parserConfig = runnableQuestions.isEmpty()
                ? null : ContextUtils.getBean(ParserConfig.class);
        List<Supplier<ChildParseOutcome>> tasks = new ArrayList<>(runnableQuestions.size());
        for (int i = 0; i < runnableQuestions.size(); i++) {
            SubQuestion subQuestion = runnableQuestions.get(i);
            SubQuestionGroup group = runnableGroups.get(i);
            QueryNLReq childRequest = copyQueryRequest(originalRequest);
            childRequest.setQueryText(subQuestion.getRewrittenQuestion());
            childRequest.setDataSetId(subQuestion.getDataSetId());
            childRequest.setDataSetIds(Collections.singleton(subQuestion.getDataSetId()));
            childRequest.setSelectedParseInfo(null);
            childRequest.setContextParseInfo(null);
            childRequest.setDecompositionChild(true);
            childRequest.setPreserveDataSetCandidates(false);
            childRequest.setSkipEmbeddingMapper(false);
            tasks.add(() -> {
                try {
                    List<Text2SQLExemplar> exemplars = recallDynamicExemplars(
                            parseContext, childRequest, exemplarManager, embeddingConfig,
                            parserConfig);
                    ParseResp childResponse = chatLayerService.parse(childRequest);
                    return new ChildParseOutcome(subQuestion, group, childResponse, exemplars,
                            null);
                } catch (Exception e) {
                    return new ChildParseOutcome(subQuestion, group, null,
                            Collections.emptyList(), e);
                }
            });
        }

        List<ChildParseOutcome> outcomes =
                QueryPlanner.runWithConcurrency(tasks, executor, maxConcurrency);
        List<Text2SQLExemplar> mergedExemplars = new ArrayList<>();
        for (ChildParseOutcome outcome : outcomes) {
            SubQuestion subQuestion = outcome.subQuestion;
            SubQuestionGroup group = outcome.group;
            if (outcome.error != null) {
                group.setStatus(SubQuestionGroup.GroupStatus.FAILED);
                group.setErrorMsg("Subquestion parsing failed");
                log.warn("QUERY_DECOMPOSE subquestion {} failed", subQuestion.getId(),
                        outcome.error);
                continue;
            }
            if (CollectionUtils.isNotEmpty(outcome.exemplars)) {
                mergedExemplars.addAll(outcome.exemplars);
            }
            try {
                ParseResp childResponse = outcome.response;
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
        if (CollectionUtils.isNotEmpty(mergedExemplars)) {
            parseContext.getResponse().setUsedExemplars(mergedExemplars);
        }

        if (CollectionUtils.isEmpty(allParses)) {
            if (originalRequest.getQueryFilters() != null
                    && CollectionUtils.isNotEmpty(originalRequest.getQueryFilters().getFilters())) {
                String errors = groups.stream()
                        .filter(group -> StringUtils.isNotBlank(group.getErrorMsg()))
                        .map(group -> "子问题 " + group.getSubQuestionId() + ": " + group.getErrorMsg())
                        .collect(Collectors.joining("; "));
                parseContext.setDecompositionWarning(null);
                ChatParseResp response = parseContext.getResponse();
                response.setDecompositionWarning(null);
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
        QueryPlanner.linkDependentSubQuestions(subQuestions);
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

    QueryNLReq copyQueryRequest(QueryNLReq source) {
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
        List<Text2SQLExemplar> exemplars = recallDynamicExemplars(parseContext, queryNLReq,
                ContextUtils.getBean(ExemplarServiceImpl.class),
                ContextUtils.getBean(EmbeddingConfig.class),
                ContextUtils.getBean(ParserConfig.class));
        parseContext.getResponse().setUsedExemplars(exemplars);
    }

    private List<Text2SQLExemplar> recallDynamicExemplars(ParseContext parseContext,
            QueryNLReq queryNLReq, ExemplarServiceImpl exemplarManager,
            EmbeddingConfig embeddingConfig, ParserConfig parserConfig) {
        String memoryCollectionName =
                embeddingConfig.getMemoryCollectionName(parseContext.getAgent().getId());
        int exemplarRecallNumber =
                Integer.parseInt(parserConfig.getParameterValue(PARSER_EXEMPLAR_RECALL_NUMBER));
        List<Text2SQLExemplar> exemplars = exemplarManager.recallExemplars(memoryCollectionName,
                queryNLReq.getQueryText(), exemplarRecallNumber);
        if (CollectionUtils.isNotEmpty(exemplars)) {
            queryNLReq.getDynamicExemplars().addAll(exemplars);
        }
        return exemplars == null ? Collections.emptyList() : exemplars;
    }
}
