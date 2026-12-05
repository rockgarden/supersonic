import { render, screen } from '@testing-library/react';
import React from 'react';
import { MsgDataType } from '../../common/type';
import ExecuteItem from './ExecuteItem';

jest.mock('react-markdown', () => ({
  __esModule: true,
  default: ({ children }: { children: React.ReactNode }) => <div>{children}</div>,
}));
jest.mock('react-syntax-highlighter', () => ({
  Prism: ({ children }: { children: React.ReactNode }) => <pre>{children}</pre>,
}));
jest.mock('react-syntax-highlighter/dist/esm/styles/prism', () => ({
  solarizedlight: {},
}));
jest.mock('../ChatMsg/MarkDown', () => ({
  __esModule: true,
  default: ({ markdown }: { markdown: string }) => (
    <div data-testid="plain-text-markdown">{markdown}</div>
  ),
}));
jest.mock('../ChatMsg', () => () => <div data-testid="chat-msg" />);
jest.mock('../ChatMsg/WebPage', () => () => <div data-testid="web-page" />);

describe('ExecuteItem', () => {
  it('renders PLAIN_TEXT textResult through MarkDown component', () => {
    const data = {
      queryState: 'SUCCESS',
      queryMode: 'PLAIN_TEXT',
      textResult: '**经营分析助手**\n\n- 销售主题：销售额、订单量',
    } as MsgDataType;

    render(
      <ExecuteItem
        queryId={1}
        question="你能查哪些数据？"
        queryMode="PLAIN_TEXT"
        executeLoading={false}
        chartIndex={0}
        data={data}
      />
    );

    const md = screen.getByTestId('plain-text-markdown');
    expect(md).toBeInTheDocument();
    expect(md.textContent).toContain('**经营分析助手**');
    expect(md.textContent).toContain('- 销售主题：销售额、订单量');
  });
});
