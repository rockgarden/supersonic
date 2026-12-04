import { message, Modal } from 'antd';
import { useEffect, useState } from 'react';
import { history, useLocation } from '@umijs/max';
import AgentsSection from './AgentsSection';
import { uuid, jsonParse } from '@/utils/utils';
import {
  deleteAgent,
  getAgentList,
  publishAgentVersion,
  saveAgent,
  saveAgentDraft,
} from './service';
import styles from './style.less';
import ToolModal from './ToolModal';
import AgentDetail from './AgentDetail';
import { AgentToolType, AgentType } from './type';

const Agent = () => {
  const [agents, setAgents] = useState<AgentType[]>([]);
  const [loading, setLoading] = useState(false);
  const [currentAgent, setCurrentAgent] = useState<AgentType>();
  const [modalVisible, setModalVisible] = useState(false);
  const [showDetail, setShowDetail] = useState<boolean>(false);
  const [toolConfig, setAgentConfig] = useState<any>({});
  const location = useLocation();

  useEffect(() => {
    const searchParams = new URLSearchParams(location.search);
    if (searchParams.get('action') === 'create') {
      setCurrentAgent(undefined);
      setShowDetail(true);
      history.replace('/agent');
    }
  }, [location.search]);

  useEffect(() => {
    const config = jsonParse(currentAgent?.toolConfig, {});
    setAgentConfig(config);
  }, [currentAgent]);

  const updateData = async () => {
    setLoading(true);
    try {
      const agentList = await getAgentList();
      setAgents(agentList);
    } catch (error) {
      message.error(error instanceof Error ? error.message : '获取助理列表失败');
    } finally {
      setLoading(false);
    }
  };

  const refreshAgent = async (agentId: number) => {
    const agentList = await getAgentList();
    setAgents(agentList);
    const refreshedAgent = agentList.find((agent) => agent.id === agentId);
    if (refreshedAgent) {
      setCurrentAgent(refreshedAgent);
    }
  };

  useEffect(() => {
    updateData();
  }, []);

  const onSaveTool = async (tool: AgentToolType) => {
    const newAgentConfig = toolConfig || ({} as any);
    if (!newAgentConfig.tools) {
      newAgentConfig.tools = [];
    }
    if (tool.id) {
      const index = newAgentConfig.tools.findIndex((item: AgentToolType) => item.id === tool.id);
      newAgentConfig.tools[index] = tool;
    } else {
      newAgentConfig.tools.push({ ...tool, id: uuid() });
    }
    setAgentConfig(newAgentConfig);
    if (!currentAgent?.id) {
      setCurrentAgent({
        ...currentAgent,
        toolConfig: JSON.stringify(newAgentConfig) as any,
        chatAppConfig: currentAgent?.chatAppConfig || {},
        isOpen: currentAgent?.isOpen ?? 0,
      });
      setModalVisible(false);
      return;
    }
    const updatedAgent: AgentType = {
      ...currentAgent,
      toolConfig: JSON.stringify(newAgentConfig) as any,
      chatAppConfig: currentAgent.chatAppConfig || {},
    };
    const { code, data } = await saveAgentDraft(updatedAgent);
    if (code !== 200 || !data) {
      message.error('工具配置草稿保存失败');
      return;
    }
    setCurrentAgent(updatedAgent);
    if (data.status === 'active') {
      message.info('配置与当前生效版本一致，无需生成新版本');
      setModalVisible(false);
      return;
    }
    Modal.confirm({
      title: `发布 Agent 版本 v${data.version}？`,
      content: '工具配置发布后将立即生效。',
      okText: '发布',
      cancelText: '稍后',
      onOk: async () => {
        await publishAgentVersion(currentAgent.id!, data.version);
        await refreshAgent(currentAgent.id!);
        message.success('工具配置已发布');
      },
    });
    setModalVisible(false);
  };

  const onSaveAgent = async (agent: AgentType, noTip?: boolean) => {
    const { data, code } = await saveAgent(agent);
    if (code === 200) {
      setCurrentAgent({
        ...data,
      });
      updateData();
    }
    if (!noTip) {
      message.success('保存成功');
    }
  };

  const onDeleteAgent = async (id: number) => {
    await deleteAgent(id);
    message.success('删除成功');
    updateData();
  };

  return (
    <div className={styles.agent}>
      {!showDetail ? (
        <AgentsSection
          agents={agents}
          loading={loading}
          onSelectAgent={(agent) => {
            setCurrentAgent(agent);
            setShowDetail(true);
          }}
          onDeleteAgent={onDeleteAgent}
          onSaveAgent={onSaveAgent}
          onCreatBtnClick={() => {
            setCurrentAgent(undefined);
            setShowDetail(true);
          }}
        />
      ) : (
        <AgentDetail
          currentAgent={currentAgent}
          onSaveAgent={onSaveAgent}
          onRefreshAgent={refreshAgent}
          onCreateToolBtnClick={() => {
            setModalVisible(true);
          }}
          goBack={() => {
            setShowDetail(false);
            setCurrentAgent(undefined);
          }}
        />
      )}
      {modalVisible && (
        <ToolModal
          onSaveTool={onSaveTool}
          onCancel={() => {
            setModalVisible(false);
          }}
        />
      )}
    </div>
  );
};

export default Agent;
