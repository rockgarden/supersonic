import { ArrowLeftOutlined } from '@ant-design/icons';
import { Switch } from 'antd';
import styles from './style.less';
import { AgentType } from './type';
import AgentForm from './AgentForm';

type Props = {
  currentAgent?: AgentType;
  onSaveAgent: (agent: AgentType, noTip?: boolean) => Promise<void>;
  onRefreshAgent: (agentId: number) => Promise<void>;
  onCreateToolBtnClick?: () => void;
  goBack: () => void;
};

const ToolsSection: React.FC<Props> = ({
  currentAgent,
  onSaveAgent,
  onRefreshAgent,
  onCreateToolBtnClick,
  goBack,
}) => {
  return (
    <div className={styles.toolsSection}>
      <div className={styles.toolsSectionTitleBar}>
        <ArrowLeftOutlined className={styles.backIcon} onClick={goBack} />
        <div className={styles.agentTitle}>{currentAgent?.name}</div>
        <div className={styles.toggleStatus}>
          {currentAgent?.status === 0 ? '已禁用' : <span className={styles.online}>已启用</span>}
          <span
            onClick={(e) => {
              e.stopPropagation();
            }}
          >
            <Switch
              size="small"
              defaultChecked={currentAgent?.status === 1}
              onChange={(value) => {
                if (currentAgent) {
                  onSaveAgent({ ...currentAgent, status: value ? 1 : 0 }, true);
                }
              }}
            />
          </span>
        </div>
      </div>
      <div className={styles.basicInfo}>
        <AgentForm
          onSaveAgent={onSaveAgent}
          onRefreshAgent={onRefreshAgent}
          editAgent={currentAgent}
          onCreateToolBtnClick={onCreateToolBtnClick}
        />
      </div>
    </div>
  );
};

export default ToolsSection;
