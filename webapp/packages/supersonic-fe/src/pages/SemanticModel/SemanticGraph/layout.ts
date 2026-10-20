import G6 from '@antv/g6';
import { TreeGraphData } from '@antv/g6-core';

export enum GraphLayoutType {
  Dendrogram = 'dendrogram',
  CompactBox = 'compactBox',
  Mindmap = 'mindmap',
}

export const GraphLayoutMap = {
  dendrogram: {
    defaultEdge: {
      type: 'cubic-horizontal',
    },
    layout: {
      type: 'dendrogram',
      direction: 'LR',
      animate: false,
      nodeSep: 40,
      rankSep: 300,
      radial: true,
    },
  },
  compactBox: {
    defaultEdge: {
      type: 'cubic-horizontal',
    },
    layout: {
      type: 'compactBox',
      direction: 'LR',
      getVGap: () => 20, // 垂直间距，兄弟节点上下距离
      getHGap: () => 80, // 水平层级距离
      preventOverlap: true,
      nodeSize: [120, 30],
    },
  },
  mindmap: {
    defaultEdge: {
      // type: 'polyline',
      type: 'cubic-horizontal',
    },
    layout: {
      type: 'mindmap',
      animate: false,
      direction: 'H',
      getHeight: () => {
        return 50;
      },
      getWidth: () => {
        return 50;
      },
      getVGap: () => {
        return 10;
      },
      getHGap: () => {
        return 50;
      },
    },
  },
};

// 更新图数据是否收起
export const updateGraphDataCollapsed = (graphData: TreeGraphData, collapsed: boolean) => {
  G6.Util.traverseTree(graphData, (node: any) => {
    if (node.id !== 'root' && node.children && node.children?.length) node.collapsed = collapsed;
  });
};
