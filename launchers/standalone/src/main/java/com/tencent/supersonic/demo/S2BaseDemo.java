package com.tencent.supersonic.demo;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.core.env.Environment;

import com.tencent.supersonic.auth.api.authorization.service.AuthService;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.chat.server.service.PluginService;
import com.tencent.supersonic.common.config.ChatModel;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.service.ChatModelService;
import com.tencent.supersonic.headless.api.pojo.DataSetModelConfig;
import com.tencent.supersonic.headless.api.pojo.RelateDimension;
import com.tencent.supersonic.headless.api.pojo.response.DatabaseResp;
import com.tencent.supersonic.headless.api.pojo.response.DimensionResp;
import com.tencent.supersonic.headless.api.pojo.response.MetricResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import com.tencent.supersonic.headless.server.service.DataSetService;
import com.tencent.supersonic.headless.server.service.DatabaseService;
import com.tencent.supersonic.headless.server.service.DictConfService;
import com.tencent.supersonic.headless.server.service.DictTaskService;
import com.tencent.supersonic.headless.server.service.DimensionService;
import com.tencent.supersonic.headless.server.service.DomainService;
import com.tencent.supersonic.headless.server.service.MetricService;
import com.tencent.supersonic.headless.server.service.ModelRelaService;
import com.tencent.supersonic.headless.server.service.ModelService;
import com.tencent.supersonic.headless.server.service.TermService;
import com.tencent.supersonic.headless.server.service.impl.DictWordService;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 所有 demo 的公共基类。
 * <p>
 * 具体的数据初始化逻辑依赖统一收敛到 {@link DemoSupport}，本类仅通过构造器注入一份 {@link DemoSupport}，
 * 并将其持有的服务依赖以受保护的别名字段暴露给子类，从而消除子类逐个转发大量构造参数的问题。
 */
@Slf4j
public abstract class S2BaseDemo implements CommandLineRunner {

    protected DatabaseResp demoDatabase;
    protected ChatModel demoChatModel;
    protected User defaultUser = User.getDefaultUser();

    protected final DemoSupport demoSupport;

    protected final DatabaseService databaseService;
    protected final DomainService domainService;
    protected final ModelService modelService;
    protected final ModelRelaService modelRelaService;
    protected final DimensionService dimensionService;
    protected final MetricService metricService;
    protected final AuthService authService;
    protected final DataSetService dataSetService;
    protected final TermService termService;
    protected final PluginService pluginService;
    protected final DataSourceProperties dataSourceProperties;
    protected final ChatQueryService chatQueryService;
    protected final ChatManageService chatManageService;
    protected final AgentService agentService;
    protected final DictWordService dictWordService;
    protected final ChatModelService chatModelService;
    protected final DictConfService dictConfService;
    protected final DictTaskService dictTaskService;
    protected final Environment environment;

    @Value("${s2.demo.names:S2VisitsDemo}")
    protected List<String> demoList;

    @Value("${spring.datasource.driver-class-name}")
    protected String driverClassName;

    protected S2BaseDemo(DemoSupport demoSupport) {
        this.demoSupport = demoSupport;
        this.databaseService = demoSupport.databaseService;
        this.domainService = demoSupport.domainService;
        this.modelService = demoSupport.modelService;
        this.modelRelaService = demoSupport.modelRelaService;
        this.dimensionService = demoSupport.dimensionService;
        this.metricService = demoSupport.metricService;
        this.authService = demoSupport.authService;
        this.dataSetService = demoSupport.dataSetService;
        this.termService = demoSupport.termService;
        this.pluginService = demoSupport.pluginService;
        this.dataSourceProperties = demoSupport.dataSourceProperties;
        this.chatQueryService = demoSupport.chatQueryService;
        this.chatManageService = demoSupport.chatManageService;
        this.agentService = demoSupport.agentService;
        this.dictWordService = demoSupport.dictWordService;
        this.chatModelService = demoSupport.chatModelService;
        this.dictConfService = demoSupport.dictConfService;
        this.dictTaskService = demoSupport.dictTaskService;
        this.environment = demoSupport.environment;
    }

    public void run(String... args) {
        demoDatabase = demoSupport.addDatabaseIfNotExist(defaultUser, driverClassName);
        demoChatModel = demoSupport.addChatModelIfNotExist(defaultUser);
        if (demoList != null && demoList.contains(getClass().getSimpleName())) {
            if (checkNeedToRun()) {
                doRun();
            }
        }
    }

    protected abstract void doRun();

    protected abstract boolean checkNeedToRun();

    protected MetricResp getMetric(String bizName, ModelResp model) {
        return demoSupport.getMetric(bizName, model);
    }

    protected List<DataSetModelConfig> getDataSetModelConfigs(Long domainId) {
        return demoSupport.getDataSetModelConfigs(domainId);
    }

    protected DimensionResp getDimension(String bizName, ModelResp model) {
        return demoSupport.getDimension(bizName, model);
    }

    protected RelateDimension getRelateDimension(List<Long> dimensionIds) {
        return demoSupport.getRelateDimension(dimensionIds);
    }

    protected void updateQueryScore(Long queryId) {
        demoSupport.updateQueryScore(queryId);
    }

    protected void enableDimensionValue(DimensionResp dimension) {
        demoSupport.enableDimensionValue(dimension, defaultUser);
    }

    protected void submitText(int chatId, int agentId, String queryText) {
        demoSupport.submitText(chatId, agentId, queryText, defaultUser);
    }

    protected void loadDictWord() {
        demoSupport.loadDictWord();
    }
}
