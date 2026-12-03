import { Alert, Card, Spin, Tag, Typography } from 'antd';
import React from 'react';
import { MsgDataType, SubQuestionGroupType } from '../../common/type';
import ExecuteItem from './ExecuteItem';
import './DecompositionResults.less';

type Props = {
  groups?: SubQuestionGroupType[];
  data?: MsgDataType;
  loading?: boolean;
  executionError?: string;
  isSimpleMode?: boolean;
  triggerResize?: boolean;
};

const collectResults = (result?: MsgDataType, results: Map<number, MsgDataType> = new Map()) => {
  if (!result) {
    return results;
  }
  if (result.subQuestionId != null) {
    results.set(result.subQuestionId, result);
  }
  result.relatedResults?.forEach(related => collectResults(related, results));
  return results;
};

const groupsFromResults = (results: Map<number, MsgDataType>): SubQuestionGroupType[] =>
  Array.from(results.values())
    .map((result): SubQuestionGroupType => ({
      subQuestionId: result.subQuestionId!,
      rewrittenQuestion: result.subQuestionText || '',
      dataSetId: result.subQuestionDataSetId || 0,
      status: result.queryState === 'SUCCESS' ? 'SUCCEEDED' : 'FAILED',
      candidateParses: [],
    }))
    .sort((left, right) => left.subQuestionId - right.subQuestionId);

const DecompositionResults: React.FC<Props> = ({
  groups,
  data,
  loading = false,
  executionError,
  isSimpleMode = false,
  triggerResize,
}) => {
  const results = collectResults(data);
  const visibleGroups = groups?.length ? groups : groupsFromResults(results);
  if (visibleGroups.length === 0) {
    return null;
  }

  const isPartial =
    data?.decompositionStatus === 'PARTIAL' ||
    visibleGroups.some(group => group.status === 'FAILED');
  return (
    <div className="ss-chat-decomposition">
      <Alert
        className="ss-chat-decomposition-notice"
        type={isPartial ? 'warning' : 'info'}
        showIcon
        message={isPartial ? '多数据集查询部分完成' : '多数据集查询结果'}
        description="以下子问题分别查询各自的数据集；结果独立展示，不进行跨数据集汇总或对比。请核对是否覆盖完整问题。"
      />
      {executionError && (
        <Alert
          className="ss-chat-decomposition-error"
          type="error"
          showIcon
          message={executionError}
        />
      )}
      {visibleGroups.map((group, index) => {
        const result = results.get(group.subQuestionId);
        const isOutOfScope = !group.dataSetId && group.status === 'FAILED';
        const isExecuting = loading && !result && group.status !== 'FAILED';
        const isSucceeded = result?.queryState === 'SUCCESS';
        const isSkipped = result?.queryState === 'EMPTY';
        const status = isExecuting
          ? '查询中'
          : isSucceeded
          ? result?.decompositionStatus === 'PARTIAL'
            ? '依赖问题部分完成'
            : '已完成'
          : isOutOfScope
          ? '超出数据范围'
          : isSkipped
          ? '等待依赖结果'
          : group.status === 'PENDING'
          ? '等待依赖结果'
          : '未完成';
        const statusColor = isExecuting
          ? 'processing'
          : isSucceeded
          ? result?.decompositionStatus === 'PARTIAL'
            ? 'warning'
            : 'success'
          : isOutOfScope
          ? 'warning'
          : isSkipped
          ? 'default'
          : 'error';
        const dataSetName = group.candidateParses?.[0]?.dataSet?.name;
        const errorMessage =
          result?.errorMsg ||
          group.errorMsg ||
          (isSkipped ? '上游问题未完成，已跳过此问题。' : undefined) ||
          (!isExecuting && !isSucceeded ? '未返回查询结果。' : undefined);

        return (
          <Card
            key={group.subQuestionId}
            className="ss-chat-decomposition-group"
            size="small"
            title={
              <div className="ss-chat-decomposition-heading">
                <Typography.Text strong>子问题 {group.subQuestionId}</Typography.Text>
                <Tag color={statusColor}>{status}</Tag>
              </div>
            }
          >
            <div className="ss-chat-decomposition-question">{group.rewrittenQuestion}</div>
            <div className="ss-chat-decomposition-meta">
              数据集：{dataSetName || (group.dataSetId ? `#${group.dataSetId}` : '无匹配数据集')}
              {group.dependsOn != null && (
                <span> · 依赖子问题 {group.dependsOn}</span>
              )}
            </div>
            {isExecuting && <Spin size="small" />}
            {!isExecuting && !isSucceeded && errorMessage && (
              <Alert
                className="ss-chat-decomposition-error"
                type={isSkipped || isOutOfScope ? 'warning' : 'error'}
                showIcon
                message={errorMessage}
              />
            )}
            {isSucceeded && result && (
              <div className="ss-chat-decomposition-result">
                {result.decompositionStatus === 'PARTIAL' && (
                  <Alert
                    className="ss-chat-decomposition-error"
                    type="warning"
                    showIcon
                    message="此问题已查询成功，但其后续依赖问题未全部完成。"
                  />
                )}
                <ExecuteItem
                  queryId={result.queryId || data?.queryId}
                  question={group.rewrittenQuestion}
                  queryMode={result.queryMode}
                  executeLoading={false}
                  chartIndex={index}
                  data={result}
                  triggerResize={triggerResize}
                  isSimpleMode={isSimpleMode}
                />
              </div>
            )}
          </Card>
        );
      })}
    </div>
  );
};

export default DecompositionResults;
