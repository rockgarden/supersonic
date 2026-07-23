import { request } from '@umijs/max';
import { DimensionType, ModelType, PluginType } from './type';

export function savePlugin(params: Partial<PluginType>) {
  return request<Result<any>>(`${process.env.APP_API_BASE_URL}api/chat/plugin`, {
    method: params.id ? 'PUT' : 'POST',
    data: params,
  });
}

export function getPluginList(filters?: any) {
  return request<Result<any[]>>(`${process.env.APP_API_BASE_URL}api/chat/plugin/query`, {
    method: 'POST',
    data: filters,
  });
}

export function deletePlugin(id: number) {
  return request<Result<any>>(`${process.env.APP_API_BASE_URL}api/chat/plugin/${id}`, {
    method: 'DELETE',
  });
}

export function getModelList() {
  return request<Result<ModelType[]>>(`${process.env.APP_API_BASE_URL}api/chat/conf/getDomainDataSetTree`, {
    method: 'GET',
  });
}

export function getDataSetSchema(dataSetId: number) {
  return request<Result<{ list: DimensionType[] }>>(
    `${process.env.APP_API_BASE_URL}api/chat/conf/getDataSetSchema/${dataSetId}`,
    {
      method: 'GET',
    },
  );
}
