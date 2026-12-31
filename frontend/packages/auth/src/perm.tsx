import type { ReactNode } from 'react';
import { useSession } from './session';

/** 权限点匹配。perm 以 :* 结尾时匹配该资源的任一动作。 */
export function hasPerm(perms: readonly string[] | undefined, perm: string): boolean {
  if (!perms) return false;
  if (perm.endsWith(':*')) {
    const prefix = perm.slice(0, -1);
    return perms.some((p) => p.startsWith(prefix));
  }
  return perms.includes(perm);
}

export function hasAny(perms: readonly string[] | undefined, required: readonly string[] | undefined): boolean {
  if (!required || required.length === 0) return true;
  return required.some((p) => hasPerm(perms, p));
}

export function usePerm(perm: string | readonly string[]): boolean {
  const perms = useSession((s) => s.me?.permissions);
  return hasAny(perms, typeof perm === 'string' ? [perm] : perm);
}

/** 代管只读会话：隐藏所有写操作（3.4）。 */
export function useReadOnly(): boolean {
  return useSession((s) => !!s.me?.read_only);
}

/**
 * 按权限点显示（3.3）。没有权限时不显示；write 为 true 时代管只读会话也不显示。
 */
export function Can(props: { perm: string | readonly string[]; write?: boolean; children: ReactNode; fallback?: ReactNode }) {
  const ok = usePerm(props.perm);
  const ro = useReadOnly();
  if (!ok || (props.write && ro)) return <>{props.fallback ?? null}</>;
  return <>{props.children}</>;
}
