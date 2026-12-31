/** 管理台调用的后端接口（经网关 /api/<服务>/...）。 */
import { api, type Query } from '@basira/api';

export type Svc = 'iam' | 'biz' | 'model' | 'source' | 'audit' | 'ntf' | 'data';

export const call = {
  get: <T>(svc: Svc, p: string, q?: Query) => api.get<T>(`/api/${svc}${p}`, q),
  post: <T>(svc: Svc, p: string, body?: unknown, key?: string) => api.post<T>(`/api/${svc}${p}`, body ?? {}, { idempotencyKey: key }),
  put: <T>(svc: Svc, p: string, body?: unknown, key?: string) => api.put<T>(`/api/${svc}${p}`, body ?? {}, { idempotencyKey: key }),
  del: <T>(svc: Svc, p: string, key?: string) => api.del<T>(`/api/${svc}${p}`, { idempotencyKey: key }),
};

/** 列表接口有的直接返回数组，有的返回 {items} 或 {requests}。 */
export function itemsOf<T>(v: unknown, field = 'items'): T[] {
  if (Array.isArray(v)) return v as T[];
  const f = v && typeof v === 'object' ? (v as Record<string, unknown>)[field] : undefined;
  return Array.isArray(f) ? (f as T[]) : [];
}
