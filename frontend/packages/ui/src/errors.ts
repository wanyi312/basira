import { ApiError, NETWORK_ERROR } from '@basira/api';
import { i18next } from '@basira/i18n';
import { App } from 'antd';
import { useCallback } from 'react';

/**
 * 错误提示（2.1）：按错误码查本地化文案；没有该错误码的文案时显示服务端返回的 message（已按 Accept-Language 本地化）；
 * 系统错误附 trace_id。
 */
export function errorText(err: unknown): string {
  if (err instanceof ApiError) {
    const key = `errors:${err.code}`;
    let text = i18next.exists(key) ? i18next.t(key) : err.message;
    if (err.code === NETWORK_ERROR) text = i18next.t('errors:network');
    if (err.isSystem && err.traceId) text += ` (${i18next.t('errors:trace', { id: err.traceId })})`;
    return text;
  }
  if (err instanceof Error) return err.message;
  return String(err);
}

export function useErrorMessage(): (err: unknown) => void {
  const { message } = App.useApp();
  return useCallback((err: unknown) => void message.error(errorText(err), 6), [message]);
}
