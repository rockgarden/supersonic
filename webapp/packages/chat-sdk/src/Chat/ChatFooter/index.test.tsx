import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import React, { useState } from 'react';
import * as service from '../../service';
import { AgentType } from '../type';
import ChatFooter from './index';

jest.mock('../../utils/utils', () => {
  const actual = jest.requireActual('../../utils/utils');
  return {
    ...actual,
    getTextWidth: () => 0,
    isMobile: false,
  };
});

jest.mock('../../components/IconFont', () => ({ type }: { type: string }) => (
  <span data-testid={type} />
));

const currentAgent = {
  id: 1,
  name: '财务分析助理',
  enableSearch: 1,
} as AgentType;

const Harness: React.FC<{
  initialMsg?: string;
  onSendMsg: jest.Mock;
}> = ({ initialMsg = '', onSendMsg }) => {
  const [inputMsg, setInputMsg] = useState(initialMsg);
  return (
    <ChatFooter
      inputMsg={inputMsg}
      chatId={10}
      currentAgent={currentAgent}
      agentList={[currentAgent]}
      onToggleHistoryVisible={jest.fn()}
      onOpenAgents={jest.fn()}
      onInputMsgChange={setInputMsg}
      onSendMsg={onSendMsg}
      onAddConversation={jest.fn()}
      onSelectAgent={jest.fn()}
      onOpenShowcase={jest.fn()}
    />
  );
};

describe('ChatFooter input suggestion behavior', () => {
  beforeEach(() => {
    jest.restoreAllMocks();
  });

  it('does not implicitly pass dataSetId when input text matches a suggestion', async () => {
    jest.spyOn(service, 'searchRecommend').mockResolvedValue({
      data: [
        {
          complete: true,
          dataSetId: 101,
          dataSetName: '订单数据集',
          recommend: '今年收入',
          subRecommend: '收入',
          schemaElementType: 'METRIC',
        },
      ],
    } as any);

    const onSendMsg = jest.fn();
    render(<Harness onSendMsg={onSendMsg} />);

    const input = document.getElementById('chatInput') as HTMLInputElement;
    fireEvent.focus(input);
    fireEvent.change(input, { target: { value: '今年收入' } });

    await waitFor(() => {
      expect(service.searchRecommend).toHaveBeenCalledWith('今年收入', 10, undefined, 1);
    });
    await screen.findByText('订单数据集');

    fireEvent.keyDown(input, { code: 'Enter', key: 'Enter' });

    expect(onSendMsg).toHaveBeenCalledTimes(1);
    expect(onSendMsg).toHaveBeenCalledWith('今年收入');
    expect(onSendMsg.mock.calls[0].length).toBe(1);
  });

  it('fills clean recommend text without dataSetName prefix or dataSetId when selecting from multi-dataset suggestions', async () => {
    jest.spyOn(service, 'searchRecommend').mockResolvedValue({
      data: [
        {
          complete: true,
          dataSetId: 101,
          dataSetName: '订单数据集',
          recommend: '今年收入',
          subRecommend: '收入A',
          schemaElementType: 'METRIC',
        },
        {
          complete: true,
          dataSetId: 202,
          dataSetName: '财务数据集',
          recommend: '今年收入',
          subRecommend: '收入B',
          schemaElementType: 'METRIC',
        },
      ],
    } as any);

    const onSendMsg = jest.fn();
    render(<Harness onSendMsg={onSendMsg} />);

    const input = document.getElementById('chatInput') as HTMLInputElement;
    fireEvent.focus(input);
    fireEvent.change(input, { target: { value: '今年收' } });

    const optionNode = await screen.findByText('收入A');
    fireEvent.click(optionNode);

    await waitFor(() => {
      expect(input.value).toBe('今年收入');
    });

    const sendBtn = screen.getByTestId('icon-ios-send').parentElement as HTMLElement;
    fireEvent.click(sendBtn);

    expect(onSendMsg).toHaveBeenCalledTimes(1);
    expect(onSendMsg).toHaveBeenCalledWith('今年收入');
    expect(onSendMsg.mock.calls[0].length).toBe(1);
  });

  it('sends trimmed text without dataSetId when suggestions return empty', async () => {
    jest.spyOn(service, 'searchRecommend').mockResolvedValue({ data: [] } as any);

    const onSendMsg = jest.fn();
    render(<Harness onSendMsg={onSendMsg} />);

    const input = document.getElementById('chatInput') as HTMLInputElement;
    fireEvent.change(input, { target: { value: '  对比订单和库存  ' } });
    fireEvent.keyDown(input, { code: 'Enter', key: 'Enter' });

    expect(onSendMsg).toHaveBeenCalledTimes(1);
    expect(onSendMsg).toHaveBeenCalledWith('对比订单和库存');
    expect(onSendMsg.mock.calls[0].length).toBe(1);
  });
});
