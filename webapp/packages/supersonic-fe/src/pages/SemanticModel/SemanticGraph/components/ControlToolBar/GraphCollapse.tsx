import { FloatButton } from 'antd';
import React, { useState } from 'react';

import { ShrinkOutlined, ArrowsAltOutlined } from '@ant-design/icons';

import { updateGraphDataCollapsed } from '../../utils';

type Props = {
  graph: any;
};

const GraphCollapse: React.FC<Props> = ({ graph }) => {
  //当前布局类型
  const [collapsed, setCollapsed] = useState<boolean>(true);

  // 设置图是否收起
  const setGraphCollapsed = (collapsed: boolean) => {
    setCollapsed(collapsed);
    if (!graph) return;
    const data = graph.save();
    // 更新图数据
    updateGraphDataCollapsed(data, collapsed);
    graph.changeData(data);
    graph.layout(true);
  };

  return (
    <FloatButton
      icon={collapsed ? <ArrowsAltOutlined /> : <ShrinkOutlined />}
      description={collapsed ? '展开' : '收起'}
      onClick={() => {
        setGraphCollapsed(!collapsed);
      }}
    />
  );
};

export default GraphCollapse;
