import { request } from '@basira/api';
import {
  DLG_READY,
  DLG_TOKEN,
  delegationFromSearch,
  logout,
  openDelegatedWorkbench,
  refresh,
  resetBrokerForTests,
  resetSessionForTests,
  startDelegatedSession,
  startDelegationBroker,
  useSession,
} from './index';

const ADMIN = 'https://admin.test';
const WB = 'https://wb.test';
const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
const me = (grant: string | null) => ({ account_id: 'A1', employee_no: 'A001', display_name: '系统管理员', org_id: 'ORG-A', org_name: 'A', roles: [], permissions: ['biz.workbench:read'], read_only: true, delegation_grant_id: grant, idle_minutes: 30 });

/** jsdom 的 MessageEvent 不接受任意 source，这里构造一个带同样字段的事件。 */
function message(data: unknown, origin: string, source: unknown) {
  window.dispatchEvent(Object.assign(new Event('message'), { data, origin, source }));
}

describe('代管标签页（不发 refresh token）', () => {
  let opener: { postMessage: ReturnType<typeof vi.fn>; closed: boolean };
  let urls: string[];
  beforeEach(() => {
    resetSessionForTests();
    opener = { postMessage: vi.fn(), closed: false };
    Object.defineProperty(window, 'opener', { value: opener, configurable: true });
    urls = [];
    globalThis.fetch = vi.fn(async (u: RequestInfo | URL) => {
      urls.push(String(u));
      return String(u).endsWith('/me') ? json(200, { code: 'OK', data: me('DLG-01ABCDEF') }) : json(200, { code: 'OK', data: null });
    }) as typeof fetch;
  });

  const token = (ms = 600_000) => ({ access_token: 'DAT', access_expires_at: new Date(Date.now() + ms).toISOString(), session_expires_at: new Date(Date.now() + ms).toISOString() });

  it('向打开者领取令牌；只接受管理台源、来自打开者的消息', async () => {
    startDelegatedSession('DLG-01ABCDEF', ADMIN);
    expect(opener.postMessage).toHaveBeenCalledWith({ type: DLG_READY, grant: 'DLG-01ABCDEF' }, ADMIN);
    message({ type: DLG_TOKEN, grant: 'DLG-01ABCDEF', tokens: token() }, 'https://evil.test', opener);
    message({ type: DLG_TOKEN, grant: 'DLG-01ABCDEF', tokens: token() }, ADMIN, window);
    message({ type: DLG_TOKEN, grant: 'DLG-OTHER01', tokens: token() }, ADMIN, opener);
    expect(useSession.getState().accessToken).toBeNull();
    message({ type: DLG_TOKEN, grant: 'DLG-01ABCDEF', tokens: token() }, ADMIN, opener);
    await vi.waitFor(() => expect(useSession.getState().status).toBe('authenticated'));
    expect(useSession.getState().accessToken).toBe('DAT');
    expect(urls).toEqual(['/api/iam/me']); // 没有调用 /auth/refresh
  });

  it('不刷新：令牌过期后结束会话；退出不调用 /auth/logout（以免清掉本人会话的 Cookie）', async () => {
    startDelegatedSession('DLG-01ABCDEF', ADMIN);
    message({ type: DLG_TOKEN, grant: 'DLG-01ABCDEF', tokens: token() }, ADMIN, opener);
    await vi.waitFor(() => expect(useSession.getState().status).toBe('authenticated'));
    expect(await refresh()).toBe(false);
    // 请求遇到令牌过期：不刷新，直接结束
    globalThis.fetch = vi.fn(async () => json(401, { code: 'GW-AUTH-0002', message: 'expired' })) as typeof fetch;
    await expect(request('GET', '/api/biz/alerts')).rejects.toMatchObject({ code: 'GW-AUTH-0002' });
    expect(useSession.getState().status).toBe('anonymous');
    expect(useSession.getState().endReason).toBe('DELEGATION_EXPIRED');
    expect(useSession.getState().delegation).toBe('DLG-01ABCDEF');

    const calls = vi.fn(async (_u: RequestInfo | URL) => json(200, { code: 'OK', data: me('DLG-01ABCDEF') }));
    globalThis.fetch = calls as typeof fetch;
    message({ type: DLG_TOKEN, grant: 'DLG-01ABCDEF', tokens: token() }, ADMIN, opener);
    await vi.waitFor(() => expect(useSession.getState().status).toBe('authenticated'));
    await logout();
    expect(calls.mock.calls.map((c) => String(c[0]))).not.toContain('/api/iam/auth/logout');
    expect(useSession.getState().endReason).toBe('DELEGATION_ENDED');
  });

  it('到期自动结束；令牌不属于本授权时拒绝；没有打开者时提示从管理台进入', async () => {
    startDelegatedSession('DLG-01ABCDEF', ADMIN);
    message({ type: DLG_TOKEN, grant: 'DLG-01ABCDEF', tokens: token(80) }, ADMIN, opener);
    await vi.waitFor(() => expect(useSession.getState().endReason).toBe('DELEGATION_EXPIRED'));

    resetSessionForTests();
    globalThis.fetch = vi.fn(async () => json(200, { code: 'OK', data: me(null) })) as typeof fetch;
    startDelegatedSession('DLG-01ABCDEF', ADMIN);
    message({ type: DLG_TOKEN, grant: 'DLG-01ABCDEF', tokens: token() }, ADMIN, opener);
    await vi.waitFor(() => expect(useSession.getState().endReason).toBe('DELEGATION_MISMATCH'));
    expect(useSession.getState().accessToken).toBeNull();

    resetSessionForTests();
    Object.defineProperty(window, 'opener', { value: null, configurable: true });
    startDelegatedSession('DLG-01ABCDEF', ADMIN);
    expect(useSession.getState().endReason).toBe('DELEGATION_NO_OPENER');
  });

  it('地址参数格式校验', () => {
    expect(delegationFromSearch('?delegation=DLG-01M9X1Q5X11X2QQJKKM6BN2S0J')).toBe('DLG-01M9X1Q5X11X2QQJKKM6BN2S0J');
    expect(delegationFromSearch('?delegation=javascript:alert(1)')).toBeNull();
    expect(delegationFromSearch('')).toBeNull();
  });
});

describe('管理台发放代管令牌', () => {
  it('只发给本标签页打开的窗口；每次请求领取新令牌', async () => {
    resetBrokerForTests();
    const w = { postMessage: vi.fn(), closed: false, focus: vi.fn() };
    window.open = vi.fn(() => w as unknown as Window);
    const mint = vi.fn(async () => ({ access_token: 'DAT', access_expires_at: '2099-01-01T00:00:00Z', session_expires_at: '2099-01-01T00:00:00Z', refresh_token: 'never-forwarded' }));
    startDelegationBroker(WB, mint);
    expect(openDelegatedWorkbench(WB, 'DLG-01ABCDEF')).toBe(true);
    expect(window.open).toHaveBeenCalledWith(`${WB}/?delegation=DLG-01ABCDEF`, 'basira-dlg-DLG-01ABCDEF');

    message({ type: DLG_READY, grant: 'DLG-01ABCDEF' }, 'https://evil.test', w);
    message({ type: DLG_READY, grant: 'DLG-01ABCDEF' }, WB, window);
    message({ type: DLG_READY, grant: 'DLG-NOTOPENED' }, WB, w);
    expect(mint).not.toHaveBeenCalled();

    message({ type: DLG_READY, grant: 'DLG-01ABCDEF' }, WB, w);
    await vi.waitFor(() => expect(w.postMessage).toHaveBeenCalledTimes(1));
    const [msg, target] = w.postMessage.mock.calls[0];
    expect(target).toBe(WB);
    expect(msg).toEqual({ type: DLG_TOKEN, grant: 'DLG-01ABCDEF', tokens: { access_token: 'DAT', access_expires_at: '2099-01-01T00:00:00Z', session_expires_at: '2099-01-01T00:00:00Z' } });
    message({ type: DLG_READY, grant: 'DLG-01ABCDEF' }, WB, w);
    await vi.waitFor(() => expect(mint).toHaveBeenCalledTimes(2));
  });
});
