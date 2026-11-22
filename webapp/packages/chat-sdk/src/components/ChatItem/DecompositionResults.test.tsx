import { render, screen } from '@testing-library/react';
import React from 'react';
import { MsgDataType, SubQuestionGroupType } from '../../common/type';
import DecompositionResults from './DecompositionResults';

jest.mock('./ExecuteItem', () => () => null);

describe('DecompositionResults', () => {
  it('shows each failed subquestion and explains that results are not merged', () => {
    const groups: SubQuestionGroupType[] = [
      {
        subQuestionId: 1,
        rewrittenQuestion: '查询订单总额',
        dataSetId: 12,
        status: 'FAILED',
        errorMsg: '没有可执行的解析候选',
        candidateParses: [],
      },
    ];

    render(<DecompositionResults groups={groups} />);

    expect(screen.getByText('查询订单总额')).toBeInTheDocument();
    expect(screen.getByText('没有可执行的解析候选')).toBeInTheDocument();
    expect(screen.getByText(/不进行跨数据集汇总或对比/)).toBeInTheDocument();
  });

  it('reconstructs subquestions when rendering a historical result', () => {
    const data = {
      decompositionStatus: 'PARTIAL',
      relatedResults: [
        {
          subQuestionId: 1,
          subQuestionText: '查询订单总额',
          subQuestionDataSetId: 12,
          queryState: 'FAILED',
          errorMsg: '查询执行失败',
        },
      ],
    } as MsgDataType;

    render(<DecompositionResults data={data} />);

    expect(screen.getByText('查询订单总额')).toBeInTheDocument();
    expect(screen.getByText('查询执行失败')).toBeInTheDocument();
    expect(screen.getByText('多数据集查询部分完成')).toBeInTheDocument();
  });
});
