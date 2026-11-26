package com.tencent.supersonic.demo;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.agent.AgentToolType;
import com.tencent.supersonic.chat.server.agent.DatasetTool;
import com.tencent.supersonic.chat.server.agent.ToolConfig;
import com.tencent.supersonic.chat.server.executor.PlainTextExecutor;
import com.tencent.supersonic.chat.server.parser.NL2SQLParser;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.headless.chat.parser.llm.OnePassSCSqlGenStrategy;

import lombok.extern.slf4j.Slf4j;

@Component
@Slf4j
@Order(10)
public class S2MultiDataSetQueryDemo extends S2BaseDemo {

    private static final String AGENT_NAME = "多数据集查询助手";

    public S2MultiDataSetQueryDemo(DemoSupport demoSupport) {
        super(demoSupport);
    }

    public void doRun() {
        Agent agent = new Agent();
        agent.setName(AGENT_NAME);
        agent.setDescription("支持跨超音数、企业、歌手等多数据集进行查询分析");
        agent.setStatus(1);
        agent.setEnableSearch(1);

        // configure tools
        ToolConfig toolConfig = new ToolConfig();
        DatasetTool datasetTool = new DatasetTool();
        datasetTool.setId("1");
        datasetTool.setType(AgentToolType.DATASET);
        List<Long> dataSetIds = dataSetService.getDataSets(
                Lists.newArrayList("超音数数据集", "企业数据集", "歌手数据集"), defaultUser).stream()
                .map(dataSet -> dataSet == null ? null : dataSet.getId())
                .filter(id -> id != null).collect(Collectors.toList());
        datasetTool.setDataSetIds(dataSetIds);
        toolConfig.getTools().add(datasetTool);
        agent.setToolConfig(JSONObject.toJSONString(toolConfig));
        agent.setExamples(Lists.newArrayList("利润最高的品牌top 3？统计歌手数据集的歌手数量？访问过超音数的部门有哪些？"));

        // configure chat apps
        Map<String, ChatApp> chatAppConfig = new HashMap<>(ChatAppManager.getAllApps(AppModule.CHAT));
        chatAppConfig.values().forEach(app -> app.setChatModelId(demoChatModel.getId()));
        chatAppConfig.get(PlainTextExecutor.APP_KEY).setEnable(false);
        chatAppConfig.get(OnePassSCSqlGenStrategy.APP_KEY).setEnable(true);
        chatAppConfig.get(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE).setEnable(true);
        chatAppConfig.get(NL2SQLParser.APP_KEY_DECOMPOSE_NECESSITY).setEnable(true);
        agent.setChatAppConfig(chatAppConfig);
        agent.setAdmins(Lists.newArrayList("jack"));
        agent.setViewers(Lists.newArrayList("alice", "tom"));
        Agent createdAgent = agentService.createAgent(agent, defaultUser);
        addSampleChats(createdAgent.getId());
    }

    private void addSampleChats(Integer agentId) {
        Long chatId = chatManageService.addChat(defaultUser, "样例对话1", agentId);
        submitText(chatId.intValue(), agentId, "利润最高的品牌top 3？统计歌手数据集的歌手数量？访问过超音数的部门有哪些？");
    }

    @Override
    protected boolean checkNeedToRun() {
        List<String> agentNames = agentService.getAgents().stream()
                .map(agent -> agent.getName()).collect(Collectors.toList());
        return !agentNames.contains(AGENT_NAME);
    }

}
