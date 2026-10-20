import React, { useState, useEffect } from 'react';
import { Tooltip, Segmented, FloatButton } from 'antd';
import { LayoutOutlined } from '@ant-design/icons';

import { GraphLayoutType, GraphLayoutMap } from '../../utils';
import styles from './style.less';

type Props = {
  graph: any;
};

const GraphLayoutItem: React.FC<Props> = ({ graph }) => {
  //当前布局类型
  const [layoutType, setLayoutType] = useState<GraphLayoutType>();

  //初始化布局类型
  useEffect(() => {
    if (graph) {
      setLayoutType(graph.cfg.layout.type);
    }
  }, [graph]);

  //布局类型改变时，更新布局配置
  const onLayoutChange = (changeValue: GraphLayoutType) => {
    setLayoutType(changeValue);

    const config = GraphLayoutMap[changeValue];

    // 1. 更新布局配置
    graph.updateLayout(config.layout);

    // 2. 同步更新边默认样式
    graph.set('defaultEdge', config.defaultEdge);
  };

  return (
    <Tooltip
      overlayClassName={styles.overlayClassName}
      title={
        <Segmented
          size="small"
          block={true}
          value={layoutType}
          onChange={onLayoutChange}
          options={[
            {
              value: GraphLayoutType.Mindmap,
              label: '脑图树',
            },
            {
              value: GraphLayoutType.Dendrogram,
              label: '生态树',
            },
            {
              value: GraphLayoutType.CompactBox,
              label: '紧凑树',
            },
            {
              value: GraphLayoutType.Indented,
              label: '缩进树',
            },
          ]}
        />
      }
      placement="right"
    >
      <FloatButton icon={<LayoutOutlined />} description="布局" />
    </Tooltip>
  );
};

export default GraphLayoutItem;
