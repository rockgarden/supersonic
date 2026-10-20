import { ISemantic } from '../data';
import G6 from '@antv/g6';
import { SemanticNodeType } from '../enum';
import { TreeGraphData } from '@antv/g6-core';

export enum GraphLayoutType {
  Dendrogram = 'dendrogram',
  CompactBox = 'compactBox',
  Mindmap = 'mindmap',
  Indented = 'indented',
}

export const GraphLayoutMap = {
  dendrogram: {
    defaultEdge: {
      type: 'cubic-horizontal',
      style: {
        stroke: '#A3B1BF',
        lineWidth: 1,
      },
    },
    layout: {
      type: 'dendrogram',
      direction: 'LR',
      animate: false,
      nodeSep: 300,
      rankSep: 200,
      radial: true,
      preventOverlap: true,
      getSide: () => 'right',
    },
  },
  compactBox: {
    defaultEdge: {
      type: 'cubic-horizontal',
      style: {
        stroke: '#A3B1BF',
        lineWidth: 1,
      },
    },
    layout: {
      type: 'compactBox',
      direction: 'LR',
      animate: false,
      preventOverlap: true,
      nodeSize: (d: any) => {
        const label = d?.label || '';
        const len = label.length;
        return [Math.max(80, len * 14 + 40), 32];
      },
      getVGap: () => 12,
      getHGap: () => 60,
    },
  },
  mindmap: {
    defaultEdge: {
      type: 'cubic-horizontal',
      style: {
        stroke: '#A3B1BF',
        lineWidth: 1,
      },
    },
    layout: {
      type: 'mindmap',
      animate: false,
      direction: 'H',
      preventOverlap: true,
      getVGap: () => 10,
      getHGap: () => 50,
      getHeight: () => 32,
      getWidth: (d: any) => {
        const label = d?.label || '';
        return Math.max(80, label.length * 14 + 40);
      },
    },
  },
  indented: {
    defaultEdge: {
      type: 'line',
      style: {
        stroke: '#A3B1BF',
        lineWidth: 1,
      },
    },
    layout: {
      type: 'indented',
      direction: 'LR',
      preventOverlap: true,
      animate: false,
      indent: 80,
      getHeight: () => 32,
      getWidth: (d: any) => {
        const label = d?.label || '';
        return Math.max(80, label.length * 14 + 40);
      },
      getVGap: () => 8,
      isHorizontal: true,
    },
  },
};

// 更新图数据是否收起
export const updateGraphDataCollapsed = (graphData: TreeGraphData, collapsed: boolean) => {
  G6.Util.traverseTree(graphData, (node: any) => {
    if (node.id === 'root') {
      node.collapsed = false;
    } else if (node.children && node.children?.length) {
      node.collapsed = collapsed;
    }
  });
};

export const typeConfigs = {
  datasource: {
    type: 'circle',
    size: 10,
  },
};

// 缩放并移动到中心点
export const lessNodeZoomRealAndMoveCenter = (graphRef: any) => {
  const bbox = graphRef.get('group').getBBox();

  // 计算图形的中心点
  const centerX = (bbox.minX + bbox.maxX) / 2;
  const centerY = (bbox.minY + bbox.maxY) / 2;

  // 获取画布的中心点
  const canvasWidth = graphRef.get('width');
  const canvasHeight = graphRef.get('height');
  const canvasCenterX = canvasWidth / 2;
  const canvasCenterY = canvasHeight / 2;

  // 计算画布需要移动的距离
  const dx = canvasCenterX - centerX;
  const dy = canvasCenterY - centerY;

  // 将画布移动到中心点
  graphRef.translate(dx, dy);

  // 将缩放比例设置为 1，以画布中心点为中心进行缩放
  graphRef.zoomTo(1, { x: canvasCenterX, y: canvasCenterY });
};

export const getDimensionChildren = (
  dimensions: ISemantic.IDimensionItem[],
  dataSourceNodeId: string,
  limit: number = 999,
) => {
  const dimensionChildrenList = dimensions.reduce(
    (dimensionChildren: any[], dimension: ISemantic.IDimensionItem) => {
      const { id } = dimension;
      dimensionChildren.push({
        ...dimension,
        nodeType: SemanticNodeType.DIMENSION,
        legendType: dataSourceNodeId,
        id: `${dataSourceNodeId}-${SemanticNodeType.DIMENSION}-${id}`,
        uid: id,
        style: {
          lineWidth: 1,
          fill: '#f0f7ff',
          stroke: '#a6ccff',
        },
      });
      return dimensionChildren;
    },
    [],
  );
  return dimensionChildrenList.slice(0, limit);
};

export const getMetricChildren = (
  metrics: ISemantic.IMetricItem[],
  dataSourceNodeId: string,
  limit: number = 999,
) => {
  const metricsChildrenList = metrics.reduce(
    (metricsChildren: any[], metric: ISemantic.IMetricItem) => {
      const { id } = metric;
      metricsChildren.push({
        ...metric,
        nodeType: SemanticNodeType.METRIC,
        legendType: dataSourceNodeId,
        id: `${dataSourceNodeId}-${SemanticNodeType.METRIC}-${id}`,
        uid: id,
        style: {
          lineWidth: 1,
          fill: '#f0f7ff',
          stroke: '#a6ccff',
        },
      });
      return metricsChildren;
    },
    [],
  );
  return metricsChildrenList.slice(0, limit);
};

export const formatterRelationData = (params: {
  dataSourceList: ISemantic.IDomainSchemaRelaList;
  limit?: number;
  type?: SemanticNodeType;
  showDataSourceId?: string[];
}): TreeGraphData[] => {
  const { type, dataSourceList, limit, showDataSourceId } = params;
  const relationData = dataSourceList.reduce(
    (relationList: TreeGraphData[], item: ISemantic.IDomainSchemaRelaItem) => {
      const { model, dimensions, metrics } = item;
      const { id } = model;
      const dataSourceNodeId = `${SemanticNodeType.DATASOURCE}-${id}`;
      let childrenList = [];
      if (type === SemanticNodeType.METRIC) {
        childrenList = getMetricChildren(metrics, dataSourceNodeId, limit);
      }
      if (type === SemanticNodeType.DIMENSION) {
        childrenList = getDimensionChildren(dimensions, dataSourceNodeId, limit);
      }
      if (!type) {
        const dimensionList = getDimensionChildren(dimensions, dataSourceNodeId, limit);
        const metricList = getMetricChildren(metrics, dataSourceNodeId, limit);
        childrenList = [...dimensionList, ...metricList];
      }
      if (!showDataSourceId || showDataSourceId.includes(dataSourceNodeId)) {
        relationList.push({
          ...model,
          legendType: dataSourceNodeId,
          id: dataSourceNodeId,
          uid: id,
          nodeType: SemanticNodeType.DATASOURCE,
          size: 40,
          children: [...childrenList],
          style: {
            lineWidth: 1,
            fill: '#BDEFDB',
            stroke: '#5AD8A6',
          },
        });
      }
      return relationList;
    },
    [],
  );
  return relationData;
};

export const loopNodeFindDataSource: any = (node: any) => {
  const { model, parent } = node;
  if (model?.nodeType === SemanticNodeType.DATASOURCE) {
    return model;
  }
  const parentNode = parent?._cfg;
  if (parentNode) {
    return loopNodeFindDataSource(parentNode);
  }
  return false;
};

export const getNodeConfigByType = (nodeData: any, defaultConfig = {}) => {
  const { nodeType } = nodeData;
  const labelCfg = { style: { fill: '#3c3c3c' } };
  switch (nodeType) {
    case SemanticNodeType.DATASOURCE: {
      return {
        ...defaultConfig,
        labelCfg: { position: 'center', ...labelCfg },
        type: 'rect-node',
        size: [120, 32],
        style: {
          lineWidth: 1,
          radius: 4,
          fill: '#BDEFDB',
          stroke: '#5AD8A6',
        },
      };
    }
    case SemanticNodeType.DIMENSION:
      return {
        ...defaultConfig,
        style: {
          lineWidth: 1,
          fill: '#f0f7ff',
          stroke: '#a6ccff',
        },
        labelCfg: { position: 'right', ...labelCfg },
      };
    case SemanticNodeType.METRIC:
      return {
        ...defaultConfig,
        style: {
          lineWidth: 1,
          fill: '#fffbe6',
          stroke: '#ffe58f',
        },
        labelCfg: { position: 'right', ...labelCfg },
      };
    default:
      return defaultConfig;
  }
};

export const flatGraphDataNode = (graphData: any[]) => {
  return graphData.reduce((nodeList: any[], item: any) => {
    const { children } = item;
    if (Array.isArray(children)) {
      nodeList.push(...children);
    }
    return nodeList;
  }, []);
};

interface Node {
  label: string;
  children?: Node[];
}

export const findNodesByLabel = (query: string, nodes: Node[]): Node[] => {
  const result: Node[] = [];

  for (const node of nodes) {
    let match = false;
    let children: Node[] = [];

    // 如果节点的label包含查询字符串，我们将其标记为匹配
    if (node.label.includes(query)) {
      match = true;
    }

    // 我们还需要在子节点中进行搜索
    if (node.children) {
      children = findNodesByLabel(query, node.children);
      if (children.length > 0) {
        match = true;
      }
    }

    // 如果节点匹配或者其子节点匹配，我们将其添加到结果中
    if (match) {
      result.push({ ...node, children });
    }
  }

  return result;
};
