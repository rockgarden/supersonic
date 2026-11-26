package com.tencent.supersonic.demo;

import java.util.List;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import com.google.common.collect.Lists;
import com.tencent.supersonic.auth.api.authorization.service.AuthService;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.chat.server.service.PluginService;
import com.tencent.supersonic.common.config.ChatModel;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.StatusEnum;
import com.tencent.supersonic.common.pojo.enums.TypeEnums;
import com.tencent.supersonic.common.service.ChatModelService;
import com.tencent.supersonic.common.util.AESEncryptionUtil;
import com.tencent.supersonic.headless.api.pojo.DataSetModelConfig;
import com.tencent.supersonic.headless.api.pojo.DrillDownDimension;
import com.tencent.supersonic.headless.api.pojo.MetaFilter;
import com.tencent.supersonic.headless.api.pojo.RelateDimension;
import com.tencent.supersonic.headless.api.pojo.enums.DataType;
import com.tencent.supersonic.headless.api.pojo.request.DatabaseReq;
import com.tencent.supersonic.headless.api.pojo.request.DictItemReq;
import com.tencent.supersonic.headless.api.pojo.request.DictSingleTaskReq;
import com.tencent.supersonic.headless.api.pojo.response.DatabaseResp;
import com.tencent.supersonic.headless.api.pojo.response.DimensionResp;
import com.tencent.supersonic.headless.api.pojo.response.MetricResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import com.tencent.supersonic.headless.server.service.*;
import com.tencent.supersonic.headless.server.service.impl.DictWordService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
@RequiredArgsConstructor
public class DemoSupport {

    public final DatabaseService databaseService;
    public final DomainService domainService;
    public final ModelService modelService;
    public final ModelRelaService modelRelaService;
    public final DimensionService dimensionService;
    public final MetricService metricService;
    public final AuthService authService;
    public final DataSetService dataSetService;
    public final TermService termService;
    public final PluginService pluginService;
    public final DataSourceProperties dataSourceProperties;
    public final ChatQueryService chatQueryService;
    public final ChatManageService chatManageService;
    public final AgentService agentService;
    public final DictWordService dictWordService;
    public final ChatModelService chatModelService;
    public final DictConfService dictConfService;
    public final DictTaskService dictTaskService;
    public final Environment environment;

    // ==================== 数据库 / 模型 初始化 ====================

    public DatabaseResp addDatabaseIfNotExist(User user, String driverClassName) {
        List<DatabaseResp> databaseList = databaseService.getDatabaseList(user);
        if (!CollectionUtils.isEmpty(databaseList)) {
            return databaseList.get(0);
        }
        String url = dataSourceProperties.getUrl();
        DatabaseReq databaseReq = new DatabaseReq();
        databaseReq.setName("S2数据库DEMO");
        databaseReq.setDescription("样例数据库实例仅用于体验");
        databaseReq.setType(DataType.H2.toString());
        if ("org.postgresql.Driver".equals(driverClassName)) {
            databaseReq.setType(DataType.POSTGRESQL.toString());
        } else if ("com.mysql.cj.jdbc.Driver".equals(driverClassName)
                || "com.mysql.jdbc.Driver".equals(driverClassName)) {
            databaseReq.setType(DataType.MYSQL.toString());
            databaseReq.setVersion("5.7");
        }
        databaseReq.setUrl(url);
        databaseReq.setUsername(dataSourceProperties.getUsername());
        databaseReq.setPassword(
                AESEncryptionUtil.aesEncryptECB(dataSourceProperties.getPassword()));
        return databaseService.createOrUpdateDatabase(databaseReq, user);
    }

    public ChatModel addChatModelIfNotExist(User user) {
        List<ChatModel> chatModels = chatModelService.getChatModels(user);
        if (!chatModels.isEmpty()) {
            return chatModels.get(0);
        }
        ChatModel chatModel = new ChatModel();
        chatModel.setName("OpenAI模型DEMO");
        chatModel.setDescription(
                "由langchain4j社区提供仅用于体验(单次请求最大token数1000), 正式使用请切换大模型");
        chatModel.setConfig(ModelProvider.DEMO_CHAT_MODEL);
        if (StringUtils.isNotBlank(environment.getProperty("OPENAI_BASE_URL"))) {
            chatModel.getConfig().setBaseUrl(environment.getProperty("OPENAI_BASE_URL"));
        }
        if (StringUtils.isNotBlank(environment.getProperty("OPENAI_API_KEY"))) {
            chatModel.getConfig().setApiKey(environment.getProperty("OPENAI_API_KEY"));
        }
        if (StringUtils.isNotBlank(environment.getProperty("OPENAI_MODEL_NAME"))) {
            chatModel.getConfig().setModelName(environment.getProperty("OPENAI_MODEL_NAME"));
        }
        return chatModelService.createChatModel(chatModel, user);
    }

    // ==================== 通用辅助方法 ====================

    public MetricResp getMetric(String bizName, ModelResp model) {
        return metricService.getMetric(model.getId(), bizName);
    }

    public DimensionResp getDimension(String bizName, ModelResp model) {
        return dimensionService.getDimension(bizName, model.getId());
    }

    public List<DataSetModelConfig> getDataSetModelConfigs(Long domainId) {
        List<DataSetModelConfig> configs = Lists.newArrayList();
        List<ModelResp> models = modelService.getModelByDomainIds(Lists.newArrayList(domainId));
        for (ModelResp modelResp : models) {
            DataSetModelConfig config = new DataSetModelConfig();
            config.setId(modelResp.getId());
            MetaFilter metaFilter = new MetaFilter();
            metaFilter.setModelIds(Lists.newArrayList(modelResp.getId()));
            config.setMetrics(metricService.getMetrics(metaFilter).stream()
                    .map(m -> m.getId()).collect(Collectors.toList()));
            config.setDimensions(dimensionService.getDimensions(metaFilter).stream()
                    .map(d -> d.getId()).collect(Collectors.toList()));
            configs.add(config);
        }
        return configs;
    }

    public RelateDimension getRelateDimension(List<Long> dimensionIds) {
        RelateDimension relateDimension = new RelateDimension();
        for (Long id : dimensionIds) {
            relateDimension.getDrillDownDimensions().add(new DrillDownDimension(id));
        }
        return relateDimension;
    }

    public void updateQueryScore(Long queryId) {
        chatManageService.updateFeedback(queryId, 5, "");
    }

    public void enableDimensionValue(DimensionResp dimension, User user) {
        dictConfService.addDictConf(DictItemReq.builder().type(TypeEnums.DIMENSION)
                .itemId(dimension.getId()).status(StatusEnum.ONLINE).build(), user);
        dictTaskService.addDictTask(DictSingleTaskReq.builder().itemId(dimension.getId())
                .type(TypeEnums.DIMENSION).build(), user);
    }

    public void submitText(int chatId, int agentId, String queryText, User user) {
        chatQueryService.parseAndExecute(ChatParseReq.builder().chatId(chatId).agentId(agentId)
                .queryText(queryText).user(user).disableLLM(true).build());
    }

    public void loadDictWord() {
        dictWordService.loadDictWord();
    }
}