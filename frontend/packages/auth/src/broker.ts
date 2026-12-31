/**
 * 管理台一侧的代管令牌发放（2026-12-16 决定：代管会话不发 refresh token）。
 * 只给本标签页打开的工作台窗口发放，且只接受来自工作台源、来源窗口与打开的窗口一致的请求。
 * 每次请求都领取新的代管令牌（新的会话），令牌只经 postMessage 交给该窗口，不进入地址栏或存储。
 */
import { ApiError, type Tokens } from '@basira/api';
import { DLG_ERROR, DLG_READY, DLG_TOKEN } from './session';

const opened = new Map<string, Window>();
let started = false;

/** 打开代管工作台标签页；被浏览器拦截弹窗时返回 false。 */
export function openDelegatedWorkbench(workbenchOrigin: string, grantId: string): boolean {
  const existing = opened.get(grantId);
  if (existing && !existing.closed) {
    existing.focus();
    return true;
  }
  const w = window.open(`${workbenchOrigin}/?delegation=${encodeURIComponent(grantId)}`, `basira-dlg-${grantId}`);
  if (!w) return false;
  opened.set(grantId, w);
  return true;
}

export function startDelegationBroker(workbenchOrigin: string, mint: (grantId: string) => Promise<Tokens>): void {
  if (started || typeof window === 'undefined') return;
  started = true;
  window.addEventListener('message', (e: MessageEvent) => {
    if (e.origin !== workbenchOrigin) return;
    const d = e.data as { type?: string; grant?: string } | null;
    if (!d || d.type !== DLG_READY || typeof d.grant !== 'string') return;
    const w = opened.get(d.grant);
    if (!w || e.source !== w) return;
    const grant = d.grant;
    mint(grant).then(
      (t) =>
        w.postMessage(
          { type: DLG_TOKEN, grant, tokens: { access_token: t.access_token, access_expires_at: t.access_expires_at, session_expires_at: t.session_expires_at } },
          workbenchOrigin,
        ),
      (err) => w.postMessage({ type: DLG_ERROR, grant, code: err instanceof ApiError ? err.code : 'DELEGATION_ENDED' }, workbenchOrigin),
    );
  });
}

/** 测试用。 */
export function resetBrokerForTests(): void {
  opened.clear();
  started = false;
}
