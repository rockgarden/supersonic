import { ISemantic } from '../data';
import { useState, useEffect } from 'react';
import { useModel } from '@umijs/max';

export default function Domain() {
  const [selectDomain, setSelectDomain] = useState<ISemantic.IDomainItem | undefined>(
    {} as ISemantic.IDomainItem,
  );
  const [selectDataSet, setSelectDataSet] = useState<ISemantic.IDatasetItem>();
  const [domainList, setDomainList] = useState<ISemantic.IDomainItem[]>([]);
  // 记录领域管理页当前激活的页签 key：供面包屑在模型/指标/维度/数据集等下级页面展示并跳回对应页签页
  const [activeMenuKey, setActiveMenuKey] = useState<string>('overview');

  const modelModel = useModel('SemanticModel.modelData');
  const metricModel = useModel('SemanticModel.metricData');
  const dimensionModel = useModel('SemanticModel.dimensionData');

  const { setSelectModel } = modelModel;
  const { setSelectDimension } = dimensionModel;
  const { setSelectMetric } = metricModel;

  useEffect(() => {
    setSelectModel(undefined);
    setSelectDimension(undefined);
    setSelectMetric(undefined);
    setSelectDataSet(undefined);
  }, [selectDomain]);

  return {
    selectDomain,
    selectDataSet,
    selectDomainId: selectDomain?.id,
    selectDomainName: selectDomain?.name,
    domainList,
    setSelectDomain,
    setSelectDataSet,
    setDomainList,
    activeMenuKey,
    setActiveMenuKey,
  };
}
