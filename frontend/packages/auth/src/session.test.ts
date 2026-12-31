import { configureSession, request } from '@basira/api';
import { checkIdleForTests, completeLogin, hasAny, hasPerm, logout, refresh, resetSessionForTests, setLastActivityForTests, startSession, useSession } from './index';

const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
const tokens = (t: string) => ({ access_token: t, access_expires_at: new Date(Date.now() + 600_000).toISOString(), session_expires_at: new Date(Date.now() + 3_600_000).toISOString() });
const me = { account_id: 'A1', employee_no: 'E1', display_name: '张三', org_id: 'ORG-A', org_name: 'A', roles: ['MEMBER'], permissions: ['biz.report:edit'], read_only: false, idle_minutes: 30 };

describe('session', () => {
  beforeEach(() => resetSessionForTests());

  it('打开页面时用 Cookie 刷新恢复会话；令牌只在内存中', async () => {
    const urls: string[] = [];
    globalThis.fetch = vi.fn(async (u: RequestInfo | URL) => {
      urls.push(String(u));
      return String(u).endsWith('/auth/refresh') ? json(200, { code: 'OK', data: tokens('T1') }) : json(200, { code: 'OK', data: me });
    }) as typeof fetch;
    await startSession('test');
    expect(useSession.getState().status).toBe('authenticated');
    expect(useSession.getState().accessToken).toBe('T1');
    expect(urls).toEqual(['/api/iam/auth/refresh', '/api/iam/me']);
    expect(JSON.stringify({ ...localStorage })).not.toContain('T1');
    expect(JSON.stringify({ ...sessionStorage })).not.toContain('T1');
  });

  it('刷新失败时进入未登录状态', async () => {
    globalThis.fetch = vi.fn(async () => json(401, { code: 'IAM-AUTH-0015', message: 'x' })) as typeof fetch;
    await startSession('test');
    expect(useSession.getState().status).toBe('anonymous');
  });

  it('多个请求同时过期时只刷新一次', async () => {
    let refreshes = 0;
    globalThis.fetch = vi.fn(async (u: RequestInfo | URL, init?: RequestInit) => {
      const url = String(u);
      if (url.endsWith('/auth/refresh')) {
        refreshes++;
        await new Promise((r) => setTimeout(r, 10));
        return json(200, { code: 'OK', data: tokens('T2') });
      }
      const auth = (init?.headers as Record<string, string>).Authorization;
      return auth === 'Bearer T2' ? json(200, { code: 'OK', data: 'ok' }) : json(401, { code: 'GW-AUTH-0002', message: 'expired' });
    }) as typeof fetch;
    configureSession({ getToken: () => useSession.getState().accessToken, refresh, onInvalid: () => {} });
    useSession.setState({ accessToken: 'T1', status: 'authenticated' });
    const r = await Promise.all([request('GET', '/a'), request('GET', '/b'), request('GET', '/c')]);
    expect(r).toEqual(['ok', 'ok', 'ok']);
    expect(refreshes).toBe(1);
  });

  it('退出登录清空令牌；空闲超时前提示、到期退出', async () => {
    globalThis.fetch = vi.fn(async (u: RequestInfo | URL) => (String(u).endsWith('/me') ? json(200, { code: 'OK', data: me }) : json(200, { code: 'OK', data: null }))) as typeof fetch;
    await completeLogin(tokens('T9'));
    expect(useSession.getState().sessionExpiresAt).toBeGreaterThan(Date.now());
    setLastActivityForTests(Date.now() - 29 * 60_000);
    checkIdleForTests();
    expect(useSession.getState().idleWarning).toBeGreaterThan(0);
    setLastActivityForTests(Date.now() - 31 * 60_000);
    checkIdleForTests();
    await vi.waitFor(() => expect(useSession.getState().status).toBe('anonymous'));
    expect(useSession.getState().endReason).toBe('IDLE_TIMEOUT');

    await completeLogin(tokens('T10'));
    await logout();
    expect(useSession.getState().accessToken).toBeNull();
  });

  it('权限点匹配', () => {
    expect(hasPerm(['biz.report:edit'], 'biz.report:*')).toBe(true);
    expect(hasPerm(['biz.report:edit'], 'biz.report:submit')).toBe(false);
    expect(hasAny(['a:b'], undefined)).toBe(true);
    expect(hasAny([], ['a:b'])).toBe(false);
  });
});
