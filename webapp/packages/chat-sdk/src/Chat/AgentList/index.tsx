import { PlusCircleOutlined } from '@ant-design/icons';
import { AgentType } from '../type';
import styles from './style.module.less';
import classNames from 'classnames';
import { message, Skeleton } from 'antd';
import IconFont from '../../components/IconFont';
import { AGENT_ICONS } from '../constants';

type Props = {
  agentList: AgentType[];
  currentAgent?: AgentType;
  loading?: boolean;
  onSelectAgent: (agent: AgentType) => void;
  onAddAgent?: () => void;
};

const AgentList: React.FC<Props> = ({
  agentList,
  currentAgent,
  loading,
  onSelectAgent,
  onAddAgent,
}) => {
  const handleAddAgent = () => {
    if (onAddAgent) {
      onAddAgent();
    } else {
      message.info('正在开发中，敬请期待');
    }
  };

  return (
    <div className={styles.agentList}>
      <div className={styles.header}>
        <div className={styles.headerTitle}>智能助理</div>
        <PlusCircleOutlined
          className={styles.plusIcon}
          title="新建助理"
          onClick={handleAddAgent}
        />
      </div>
      <div className={styles.agentListContent}>
        {loading &&
          Array.from({ length: 3 }).map((_, index) => (
            <div key={`skeleton-${index}`} className={styles.agentItem}>
              <Skeleton.Avatar active size={40} shape="circle" />
              <div className={styles.agentInfo}>
                <Skeleton active paragraph={{ rows: 1 }} title={{ width: 80 }} />
              </div>
            </div>
          ))}
        {!loading &&
          agentList.map((agent, index) => {
            const agentItemClass = classNames(styles.agentItem, {
              [styles.active]: currentAgent?.id === agent.id,
            });
            return (
              <div
                key={agent.id}
                className={agentItemClass}
                onClick={() => {
                  onSelectAgent(agent);
                }}
              >
                <IconFont type={AGENT_ICONS[index % AGENT_ICONS.length]} className={styles.avatar} />
                <div className={styles.agentInfo}>
                  <div className={styles.agentName}>{agent.name}</div>
                  <div className={styles.agentDesc}>{agent.description}</div>
                </div>
              </div>
            );
          })}
      </div>
    </div>
  );
};

export default AgentList;
