import IconFont from '../components/IconFont';
import { CaretRightOutlined, CloseOutlined } from '@ant-design/icons';
import classNames from 'classnames';
import {
  ForwardRefRenderFunction,
  forwardRef,
  useEffect,
  useImperativeHandle,
  useRef,
  useState,
} from 'react';
import Chat from '../Chat';
import { AgentType } from '../Chat/type';
import { setToken } from '../utils/utils';
import { SendMsgParamsType } from '../common/type';
import styles from './style.module.less';
import { copilotTitle } from '../common/env';

type Props = {
  token?: string;
  agentIds?: number[];
  noInput?: boolean;
  isDeveloper?: boolean;
  integrateSystem?: string;
  apiUrl?: string;
  onReportMsgEvent?: (msg: string, valid: boolean) => void;
  onOpenChatPage?: (agentId?: number) => void;
  onAddAgent?: () => void;
};

const Copilot: ForwardRefRenderFunction<any, Props> = (
  {
    token,
    agentIds,
    noInput,
    isDeveloper,
    integrateSystem,
    apiUrl,
    onReportMsgEvent,
    onOpenChatPage,
    onAddAgent,
  },
  ref
) => {
  const [chatVisible, setChatVisible] = useState(false);
  const [copilotMinimized, setCopilotMinimized] = useState(false);
  const [currentAgent, setCurrentAgent] = useState<AgentType>();

  const chatRef = useRef<any>();

  useImperativeHandle(ref, () => ({
    sendCopilotMsg,
  }));

  useEffect(() => {
    if (token) {
      setToken(token);
    }
  }, [token]);

  useEffect(() => {
    if (apiUrl) {
      localStorage.setItem('SUPERSONIC_CHAT_API_URL', apiUrl);
    }
  }, [apiUrl]);

  useEffect(() => {
    if (!chatVisible) {
      return;
    }
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key !== 'Escape' || e.isComposing) {
        return;
      }
      const hasOpenOverlay = Array.from(
        document.querySelectorAll<HTMLElement>('.ant-modal-wrap, .ant-drawer-open')
      ).some((el) => {
        const style = window.getComputedStyle(el);
        return style.display !== 'none' && style.visibility !== 'hidden';
      });
      if (hasOpenOverlay) {
        return;
      }
      setChatVisible(false);
    };
    window.addEventListener('keydown', handleKeyDown);
    return () => {
      window.removeEventListener('keydown', handleKeyDown);
    };
  }, [chatVisible]);

  const sendCopilotMsg = (params: SendMsgParamsType) => {
    chatRef?.current?.sendCopilotMsg(params);
    updateChatVisible(true);
  };

  const updateChatVisible = (visible: boolean) => {
    setChatVisible(visible);
  };

  const onToggleChatVisible = () => {
    updateChatVisible(!chatVisible);
  };

  const onCloseChat = () => {
    updateChatVisible(false);
  };

  const onTransferChat = () => {
    onOpenChatPage?.(currentAgent?.id);
  };

  const handleAddAgent = () => {
    if (onAddAgent) {
      updateChatVisible(false);
      onAddAgent();
    }
  };

  const onMinimizeCopilot = (e: any) => {
    e.stopPropagation();
    updateChatVisible(false);
    setCopilotMinimized(true);
  };

  const copilotClass = classNames(styles.copilot, {
    [styles.copilotMinimized]: copilotMinimized,
    [styles.copilotActive]: chatVisible,
  });

  const chatPopoverClass = classNames(styles.chatPopover, {
    [styles.c2System]: integrateSystem === 'c2',
  });

  return (
    <>
      <div
        className={copilotClass}
        onMouseEnter={() => {
          setCopilotMinimized(false);
        }}
        onClick={onToggleChatVisible}
      >
        <IconFont type="icon-copilot-fill" />
        <div className={styles.minimizeWrapper} onClick={onMinimizeCopilot}>
          <div className={styles.minimize}>-</div>
        </div>
      </div>
      <div className={styles.copilotContent} style={{ display: chatVisible ? 'block' : 'none' }}>
        <div className={styles.copilotMask} onClick={onCloseChat} />
        <div className={chatPopoverClass}>
          <div className={styles.header}>
            <div className={styles.titleGroup}>
              <span className={styles.brandBadge}>
                <IconFont type="icon-copilot-fill" />
              </span>
              <span className={styles.title}>{copilotTitle}</span>
              <span className={styles.aiTag}>AI</span>
            </div>
            <div className={styles.rightSection}>
              <span className={styles.escHint}>ESC</span>
              {onOpenChatPage && (
                <button
                  type="button"
                  className={styles.actionBtn}
                  onClick={onTransferChat}
                  title="在新页面打开"
                  aria-label="在新页面打开"
                >
                  <IconFont type="icon-weibiaoti-" className={styles.transfer} />
                </button>
              )}
              <button
                type="button"
                className={styles.actionBtn}
                onClick={onCloseChat}
                title="关闭 (ESC)"
                aria-label="关闭"
              >
                <CloseOutlined className={styles.close} />
              </button>
            </div>
          </div>
          <div className={styles.chat}>
            <Chat
              chatVisible={chatVisible}
              agentIds={agentIds}
              noInput={noInput}
              isDeveloper={isDeveloper}
              integrateSystem={integrateSystem}
              isCopilot
              onCurrentAgentChange={setCurrentAgent}
              onReportMsgEvent={onReportMsgEvent}
              onAddAgent={onAddAgent ? handleAddAgent : undefined}
              ref={chatRef}
            />
          </div>
        </div>
        <CaretRightOutlined className={styles.rightArrow} />
      </div>
    </>
  );
};

export default forwardRef(Copilot);
