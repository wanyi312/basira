/**
 * 会话（《前端详细设计》第 3 章）：
 * - access_token 只在内存中；refresh_token 在网关设置的 HttpOnly Cookie 中，前端拿不到。
 * - 刷新令牌全局只进行一次：同一标签页内合并，多个标签页之间用 Web Locks 排队，并用 BroadcastChannel 共享新令牌，
 *   避免多个标签页同时用同一个 refresh_token 刷新而触发重用检测。
 * - 到期前 60 秒主动刷新；空闲超时（/me 返回的分钟数）前 2 分钟提示，到期退出。
 * - 代管会话（2026-12-16 决定）：不发 refresh token。管理台标签页领取代管令牌，经 postMessage 交给它打开的工作台标签页；
 *   工作台标签页只在内存中保存，不刷新、不广播，到期即结束，“重新进入”时再向管理台标签页领取。
 */
import { api, ApiError, configureSession, type Me, type Tokens } from '@basira/api';
import { create } from 'zustand';

export type SessionStatus = 'unknown' | 'anonymous' | 'authenticated';

export interface SessionState {
  status: SessionStatus;
  accessToken: string | null;
  accessExpiresAt: number | null;
  /** 会话的绝对到期时间（代管会话显示剩余时间）。 */
  sessionExpiresAt: number | null;
  me: Me | null;
  /** 退出原因（会话失效、空闲超时、被强制下线等），登录页显示。 */
  endReason: string | null;
  /** 距空闲退出的剩余秒数；不需要提示时为 null。 */
  idleWarning: number | null;
  /** 代管标签页：授权 ID（会话结束后仍保留，用于显示“重新进入”）。 */
  delegation: string | null;
}

export const useSession = create<SessionState>(() => ({
  status: 'unknown',
  accessToken: null,
  accessExpiresAt: null,
  sessionExpiresAt: null,
  me: null,
  endReason: null,
  idleWarning: null,
  delegation: null,
}));

type Msg =
  | { type: 'token'; token: string; expiresAt: number }
  | { type: 'logout'; reason: string | null }
  | { type: 'activity'; at: number };

let channel: BroadcastChannel | null = null;
let inflight: Promise<boolean> | null = null;
let refreshTimer: ReturnType<typeof setTimeout> | null = null;
let idleTimer: ReturnType<typeof setInterval> | null = null;
let lastActivity = Date.now();
let lastBroadcastActivity = 0;
let delegated: string | null = null;
let brokerOrigin = '';
let endTimer: ReturnType<typeof setTimeout> | null = null;
let waitTimer: ReturnType<typeof setTimeout> | null = null;
const listeners = new Set<(token: string | null) => void>();

/** 令牌变化（刷新、退出）时通知，例如 WebSocket 发送 reauth。 */
export function onTokenChange(fn: (token: string | null) => void): () => void {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

function setTokens(token: string, expiresAt: number, broadcast: boolean): void {
  useSession.setState({ accessToken: token, accessExpiresAt: expiresAt });
  scheduleRefresh(expiresAt);
  listeners.forEach((l) => l(token));
  if (broadcast) channel?.postMessage({ type: 'token', token, expiresAt } satisfies Msg);
}

function setSessionEnd(t: Tokens): void {
  const v = t.session_expires_at ? Date.parse(t.session_expires_at) : NaN;
  useSession.setState({ sessionExpiresAt: Number.isNaN(v) ? null : v });
}

function scheduleRefresh(expiresAt: number): void {
  if (refreshTimer) clearTimeout(refreshTimer);
  if (delegated) {
    // 代管令牌不刷新：到期即结束
    if (endTimer) clearTimeout(endTimer);
    endTimer = setTimeout(() => endDelegated('DELEGATION_EXPIRED'), Math.max(0, expiresAt - Date.now()));
    return;
  }
  const delay = Math.max(5_000, expiresAt - Date.now() - 60_000);
  refreshTimer = setTimeout(() => void refresh(), delay);
}

function expiresAtOf(t: Tokens): number {
  const v = Date.parse(t.access_expires_at);
  return Number.isNaN(v) ? Date.now() + 10 * 60_000 : v;
}

async function withLock<T>(fn: () => Promise<T>): Promise<T> {
  const locks = typeof navigator !== 'undefined' ? (navigator as Navigator & { locks?: LockManager }).locks : undefined;
  if (locks?.request) {
    // 锁名不分应用：同一域名下的应用共用一个 refresh Cookie（开发环境两个端口即如此），必须全局排队
    return locks.request('basira-refresh', fn) as Promise<T>;
  }
  return fn();
}

async function doRefresh(): Promise<boolean> {
  const before = useSession.getState().accessToken;
  return withLock(async () => {
    const s = useSession.getState();
    // 等锁期间其他标签页已刷新（新令牌经 BroadcastChannel 到达），直接使用
    if (s.accessToken && s.accessToken !== before && (s.accessExpiresAt ?? 0) - Date.now() > 60_000) {
      return true;
    }
    try {
      // refresh_token 由网关从 Cookie 中取出放入请求体
      const t = await api.post<Tokens>('/api/iam/auth/refresh', {}, { anonymous: true });
      setTokens(t.access_token, expiresAtOf(t), true);
      setSessionEnd(t);
      return true;
    } catch {
      return false;
    }
  });
}

/** 刷新令牌。同一时刻只有一个刷新在进行，其余调用等待同一结果。 */
export function refresh(): Promise<boolean> {
  if (delegated) return Promise.resolve(false);
  if (!inflight) {
    inflight = doRefresh().finally(() => {
      inflight = null;
    });
  }
  return inflight;
}

export async function loadMe(): Promise<Me> {
  const me = await api.get<Me>('/api/iam/me');
  useSession.setState({ me, status: 'authenticated', endReason: null });
  return me;
}

/** 登录完成（任一步骤返回 DONE）。 */
export async function completeLogin(t: Tokens): Promise<Me> {
  setTokens(t.access_token, expiresAtOf(t), true);
  setSessionEnd(t);
  lastActivity = Date.now();
  return loadMe();
}

function clearLocal(reason: string | null): void {
  if (refreshTimer) clearTimeout(refreshTimer);
  refreshTimer = null;
  if (endTimer) clearTimeout(endTimer);
  endTimer = null;
  useSession.setState({
    status: 'anonymous',
    accessToken: null,
    accessExpiresAt: null,
    sessionExpiresAt: null,
    me: null,
    endReason: reason,
    idleWarning: null,
  });
  listeners.forEach((l) => l(null));
}

/** 结束会话：通知后端（尽力而为）、清空内存中的令牌，并同步到其他标签页。 */
export async function logout(reason: string | null = null, callServer = true): Promise<void> {
  if (delegated) {
    // 不调用 /auth/logout：网关会清除本域名下本人会话的 Cookie。代管会话随令牌到期结束。
    endDelegated(reason ?? 'DELEGATION_ENDED');
    return;
  }
  if (callServer && useSession.getState().accessToken) {
    try {
      await api.post('/api/iam/auth/logout');
    } catch {
      /* 已失效也要退出 */
    }
  }
  clearLocal(reason);
  channel?.postMessage({ type: 'logout', reason } satisfies Msg);
}

/** 后端判定会话失效（GW-AUTH-0001 等）。 */
export function invalidate(code: string): void {
  if (delegated) {
    endDelegated(['GW-AUTH-0002', 'IAM-AUTH-0002'].includes(code) ? 'DELEGATION_EXPIRED' : code);
    return;
  }
  if (useSession.getState().status !== 'authenticated') {
    clearLocal(code);
    return;
  }
  void logout(code, false);
}

function onMessage(m: Msg): void {
  if (m.type === 'token') {
    setTokens(m.token, m.expiresAt, false);
    if (useSession.getState().status !== 'authenticated') void loadMe().catch(() => undefined);
  } else if (m.type === 'logout') {
    clearLocal(m.reason);
  } else if (m.type === 'activity') {
    lastActivity = Math.max(lastActivity, m.at);
  }
}

function markActivity(): void {
  const now = Date.now();
  lastActivity = now;
  if (useSession.getState().idleWarning !== null) useSession.setState({ idleWarning: null });
  if (now - lastBroadcastActivity > 30_000) {
    lastBroadcastActivity = now;
    channel?.postMessage({ type: 'activity', at: now } satisfies Msg);
  }
}

/** 用户点击“继续使用”。 */
export function keepAlive(): void {
  markActivity();
  void refresh();
}

function checkIdle(): void {
  const s = useSession.getState();
  if (s.status !== 'authenticated') return;
  const idleMs = (s.me?.idle_minutes ?? 30) * 60_000;
  const left = lastActivity + idleMs - Date.now();
  if (left <= 0) {
    void logout('IDLE_TIMEOUT');
  } else if (left <= 120_000) {
    useSession.setState({ idleWarning: Math.ceil(left / 1000) });
  } else if (s.idleWarning !== null) {
    useSession.setState({ idleWarning: null });
  }
}

/**
 * 启动会话模块：接入请求封装，监听其他标签页，开始空闲检测，并用 Cookie 中的 refresh_token 尝试恢复会话。
 * @param name 应用名：同一应用的标签页之间经 BroadcastChannel 共享令牌
 */
export async function startSession(name: string): Promise<void> {
  configureSession({
    getToken: () => useSession.getState().accessToken,
    refresh,
    onInvalid: invalidate,
    onPermissionsChanged: () => void loadMe().catch(() => undefined),
  });
  if (typeof BroadcastChannel !== 'undefined' && !channel) {
    channel = new BroadcastChannel(`basira-session-${name}`);
    channel.onmessage = (e: MessageEvent<Msg>) => onMessage(e.data);
  }
  if (typeof window !== 'undefined' && !idleTimer) {
    for (const ev of ['pointerdown', 'keydown', 'wheel', 'touchstart']) {
      window.addEventListener(ev, markActivity, { passive: true });
    }
    idleTimer = setInterval(checkIdle, 5_000);
  }
  const ok = await refresh();
  if (!ok) {
    useSession.setState({ status: 'anonymous' });
    return;
  }
  try {
    await loadMe();
  } catch (e) {
    clearLocal(e instanceof ApiError ? e.code : null);
  }
}

// ---------- 代管会话 ----------

export const DLG_READY = 'basira-dlg-ready';
export const DLG_TOKEN = 'basira-dlg-token';
export const DLG_ERROR = 'basira-dlg-error';

/** 地址中的代管授权 ID（`?delegation=DLG-...`）；格式不对时忽略。 */
export function delegationFromSearch(search: string): string | null {
  const v = new URLSearchParams(search).get('delegation');
  return v && /^DLG-[0-9A-Z]{6,40}$/.test(v) ? v : null;
}

function endDelegated(reason: string): void {
  if (waitTimer) clearTimeout(waitTimer);
  waitTimer = null;
  clearLocal(reason);
}

function onDelegationMessage(e: MessageEvent): void {
  if (!delegated || e.origin !== brokerOrigin || e.source !== window.opener) return;
  const d = e.data as { type?: string; grant?: string; tokens?: Tokens; code?: string } | null;
  if (!d || d.grant !== delegated) return;
  if (waitTimer) clearTimeout(waitTimer);
  waitTimer = null;
  if (d.type === DLG_ERROR) {
    endDelegated(typeof d.code === 'string' ? d.code : 'DELEGATION_ENDED');
  } else if (d.type === DLG_TOKEN && d.tokens?.access_token) {
    setTokens(d.tokens.access_token, expiresAtOf(d.tokens), false);
    setSessionEnd(d.tokens);
    lastActivity = Date.now();
    loadMe()
      .then((me) => {
        if (me.delegation_grant_id !== delegated) endDelegated('DELEGATION_MISMATCH');
      })
      .catch((err) => endDelegated(err instanceof ApiError ? err.code : 'DELEGATION_ENDED'));
  }
}

/** 向打开本标签页的管理台标签页领取（新的）代管令牌；首次进入和“重新进入”都用它。 */
export function requestDelegatedToken(timeoutMs = 15_000): void {
  const opener = typeof window !== 'undefined' ? (window.opener as Window | null) : null;
  if (!delegated || !opener || opener.closed || !brokerOrigin) {
    endDelegated('DELEGATION_NO_OPENER');
    return;
  }
  useSession.setState({ status: 'unknown', endReason: null });
  opener.postMessage({ type: DLG_READY, grant: delegated }, brokerOrigin);
  if (waitTimer) clearTimeout(waitTimer);
  waitTimer = setTimeout(() => endDelegated('DELEGATION_NO_OPENER'), timeoutMs);
}

/**
 * 以代管身份启动本标签页（工作台）：不使用 Cookie、不刷新、不与其他标签页共享令牌。
 * @param origin 管理台的源（只接受来自该源、且是 opener 的消息）
 */
export function startDelegatedSession(grantId: string, origin: string | undefined): void {
  delegated = grantId;
  brokerOrigin = origin ?? '';
  useSession.setState({ delegation: grantId, status: 'unknown' });
  configureSession({
    getToken: () => useSession.getState().accessToken,
    refresh,
    onInvalid: invalidate,
    onPermissionsChanged: () => void loadMe().catch(() => undefined),
  });
  if (typeof window !== 'undefined') {
    window.addEventListener('message', onDelegationMessage);
    if (!idleTimer) {
      for (const ev of ['pointerdown', 'keydown', 'wheel', 'touchstart']) {
        window.addEventListener(ev, markActivity, { passive: true });
      }
      idleTimer = setInterval(checkIdle, 5_000);
    }
  }
  requestDelegatedToken();
}

/** 测试用：重置模块状态。 */
export function resetSessionForTests(): void {
  if (refreshTimer) clearTimeout(refreshTimer);
  if (idleTimer) clearInterval(idleTimer);
  refreshTimer = null;
  idleTimer = null;
  inflight = null;
  if (endTimer) clearTimeout(endTimer);
  if (waitTimer) clearTimeout(waitTimer);
  endTimer = null;
  waitTimer = null;
  if (delegated && typeof window !== 'undefined') window.removeEventListener('message', onDelegationMessage);
  delegated = null;
  brokerOrigin = '';
  channel?.close();
  channel = null;
  listeners.clear();
  lastActivity = Date.now();
  useSession.setState({ status: 'unknown', accessToken: null, accessExpiresAt: null, sessionExpiresAt: null, me: null, endReason: null, idleWarning: null, delegation: null });
}

export function setLastActivityForTests(at: number): void {
  lastActivity = at;
}

export { checkIdle as checkIdleForTests };
