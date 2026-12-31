import { useCallback } from 'react';
import { useSearchParams } from 'react-router';

/**
 * 页面筛选条件放在地址栏参数中：刷新、从详情页返回、复制链接给同事后条件仍在。
 * 等于默认值或为空时不写入地址栏；修改时替换当前历史记录，不增加“后退”步数，并保留其他参数。
 */
export function useUrlParam(key: string, def?: string): [string | undefined, (v?: string | null) => void] {
  const [params, setParams] = useSearchParams();
  const value = params.get(key) ?? def;
  const set = useCallback(
    (v?: string | null) =>
      setParams(
        (p) => {
          const n = new URLSearchParams(p);
          if (v == null || v === '' || v === def) n.delete(key);
          else n.set(key, v);
          return n;
        },
        { replace: true },
      ),
    [key, def, setParams],
  );
  return [value, set];
}
