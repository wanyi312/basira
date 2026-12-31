/** 工作台调用的后端接口（经网关 /api/<服务>/...）。 */
import { api, type Query } from '@basira/api';

export const B = '/api/biz';

export const biz = {
  get: <T>(p: string, q?: Query) => api.get<T>(`${B}${p}`, q),
  post: <T>(p: string, body?: unknown, key?: string) => api.post<T>(`${B}${p}`, body, { idempotencyKey: key }),
  put: <T>(p: string, body?: unknown, key?: string) => api.put<T>(`${B}${p}`, body, { idempotencyKey: key }),
};

/** 列表接口有的直接返回数组，有的返回 {items}。 */
export function itemsOf<T>(v: unknown): T[] {
  if (Array.isArray(v)) return v as T[];
  if (v && typeof v === 'object' && Array.isArray((v as { items?: unknown }).items)) return (v as { items: T[] }).items;
  return [];
}
