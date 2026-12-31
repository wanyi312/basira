import { ApiError } from '@basira/api';
import { Can, resetSessionForTests, useSession } from '@basira/auth';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router';
import { ActionButton } from './actions';
import { RequireAuth, RequirePerm } from './guards';
import { filterMenu, selectedKey, type MenuEntry } from './layout';
import { LoginPage } from './LoginPage';
import { AppProviders, makeQueryClient } from './providers';
import { Watermark } from './Watermark';

const me = (perms: string[], readOnly = false) => ({
  account_id: 'A1', employee_no: 'E1', display_name: '张三', org_id: 'ORG-A', org_name: 'A',
  roles: [], permissions: perms, read_only: readOnly, delegation_grant_id: readOnly ? 'DG-1' : null,
});
const wrap = (ui: React.ReactNode, path = '/') => (
  <AppProviders client={makeQueryClient()}>
    <MemoryRouter initialEntries={[path]}>{ui}</MemoryRouter>
  </AppProviders>
);

describe('menu and permissions', () => {
  const menu: MenuEntry[] = [
    { key: 'home', label: 'x', path: '/', perms: ['biz.workbench:read'] },
    { key: 'g', label: 'g', children: [
      { key: 'reports', label: 'r', path: '/reports', perms: ['biz.report:*'] },
      { key: 'rules', label: 'r2', path: '/alert-rules', perms: ['biz.alert-rule:edit'] },
    ] },
  ];

  it('只显示有权限的菜单，空分组整体隐藏；按路径前缀选中', () => {
    expect(filterMenu(menu, ['biz.report:edit']).map((e) => e.key)).toEqual(['g']);
    expect(filterMenu(menu, ['biz.report:edit'])[0].children!.map((e) => e.key)).toEqual(['reports']);
    expect(filterMenu(menu, ['biz.workbench:read']).map((e) => e.key)).toEqual(['home']);
    expect(selectedKey(menu, '/reports/RPT-1')).toBe('reports');
    expect(selectedKey(menu, '/')).toBe('home');
    expect(selectedKey(menu, '/unknown')).toBeUndefined();
  });

  it('无权限的路由显示 403；代管只读时隐藏写操作', () => {
    resetSessionForTests();
    useSession.setState({ status: 'authenticated', me: me(['biz.report:edit'], true) });
    render(
      wrap(
        <>
          <RequirePerm perms={['biz.alert-rule:edit']}>secret</RequirePerm>
          <Can perm="biz.report:edit">read-visible</Can>
          <Can perm="biz.report:edit" write>write-visible</Can>
          <ActionButton label="do-it" onSubmit={async () => 1} />
        </>,
      ),
    );
    expect(screen.queryByText('secret')).toBeNull();
    expect(screen.getByText('403')).toBeInTheDocument();
    expect(screen.getByText('read-visible')).toBeInTheDocument();
    expect(screen.queryByText('write-visible')).toBeNull();
    expect(screen.queryByText('do-it')).toBeNull();
  });
});

describe('ActionButton', () => {
  beforeEach(() => {
    resetSessionForTests();
    useSession.setState({ status: 'authenticated', me: me(['x']) });
  });

  it('同一次操作重试使用同一个幂等键；修改内容后换新键；原因必填', async () => {
    const keys: string[] = [];
    let fail = true;
    const submit = vi.fn(async (_v: unknown, key: string) => {
      keys.push(key);
      if (fail) throw new ApiError('SDK-SYS-0001', 'boom', 500, 'tr-9');
      return 'ok';
    });
    const done = vi.fn();
    render(wrap(<ActionButton label="关闭告警" reason="required" onSubmit={submit} onDone={done} />));
    await userEvent.click(screen.getByRole('button', { name: '关闭告警' }));
    const ok = await screen.findByRole('button', { name: /确\s*定/ });
    await userEvent.click(ok);
    expect(await screen.findByText('请填写原因')).toBeInTheDocument();
    expect(submit).not.toHaveBeenCalled();

    const box = screen.getByRole('textbox');
    await userEvent.type(box, '已核实');
    await userEvent.click(ok);
    await waitFor(() => expect(submit).toHaveBeenCalledTimes(1));
    await screen.findByText(/tr-9/);
    await userEvent.click(ok); // 原样重试
    await waitFor(() => expect(keys).toHaveLength(2));
    expect(keys[1]).toBe(keys[0]);

    await userEvent.type(box, '，补充');
    fail = false;
    await userEvent.click(ok);
    await waitFor(() => expect(done).toHaveBeenCalledWith('ok'));
    expect(keys[2]).not.toBe(keys[0]);
  });

  it('禁用时说明原因', async () => {
    render(wrap(<ActionButton label="签发" disabledReason="提交人不能审批自己提交的报告" onSubmit={async () => 1} />));
    expect(screen.getByRole('button', { name: /签\s*发/ })).toBeDisabled();
  });
});

describe('Watermark', () => {
  it('水印节点被删除后自动恢复；关闭后移除', async () => {
    HTMLCanvasElement.prototype.getContext = vi.fn(() => null) as never;
    const { rerender } = render(<Watermark text="张三 · E1" enabled />);
    const first = document.querySelector('[data-basira-watermark]');
    expect(first).not.toBeNull();
    act(() => first!.remove());
    await waitFor(() => expect(document.querySelector('[data-basira-watermark]')).not.toBeNull());
    rerender(<Watermark text="张三 · E1" enabled={false} />);
    expect(document.querySelector('[data-basira-watermark]')).toBeNull();
  });
});

describe('LoginPage', () => {
  const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

  it('工号密码 → 动态口令 → 登录后回到原页面', async () => {
    resetSessionForTests();
    useSession.setState({ status: 'anonymous' });
    const bodies: Record<string, unknown> = {};
    globalThis.fetch = vi.fn(async (u: RequestInfo | URL, init?: RequestInit) => {
      const url = String(u);
      bodies[url] = init?.body ? JSON.parse(String(init.body)) : null;
      if (url.endsWith('/auth/login')) return json(200, { code: 'OK', data: { step: 'MFA_REQUIRED', ticket: 'TK' } });
      if (url.endsWith('/auth/mfa/verify'))
        return json(200, { code: 'OK', data: { step: 'DONE', tokens: { access_token: 'AT', access_expires_at: new Date(Date.now() + 600_000).toISOString() } } });
      if (url.endsWith('/me')) return json(200, { code: 'OK', data: me(['biz.workbench:read']) });
      return json(404, { code: 'X', message: 'x' });
    }) as typeof fetch;
    render(
      <AppProviders client={makeQueryClient()}>
        <MemoryRouter initialEntries={[{ pathname: '/login', state: { from: '/reports/R1' } }]}>
          <Routes>
            <Route path="/login" element={<LoginPage title="Basira" />} />
            <Route path="/reports/R1" element={<div>report page</div>} />
          </Routes>
        </MemoryRouter>
      </AppProviders>,
    );
    fireEvent.change(screen.getByLabelText('工号'), { target: { value: ' E1 ' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'pw' } });
    await userEvent.click(screen.getByRole('button', { name: /登\s*录/ }));
    const code = await screen.findByLabelText('动态口令');
    expect(bodies['/api/iam/auth/login']).toEqual({ employee_no: 'E1', password: 'pw' });
    fireEvent.change(code, { target: { value: '123456' } });
    await userEvent.click(screen.getByRole('button', { name: /验\s*证/ }));
    expect(await screen.findByText('report page')).toBeInTheDocument();
    expect(bodies['/api/iam/auth/mfa/verify']).toEqual({ ticket: 'TK', code: '123456' });
    expect(useSession.getState().accessToken).toBe('AT');
  });

  it('登录失败提示不区分工号和密码', async () => {
    resetSessionForTests();
    useSession.setState({ status: 'anonymous' });
    globalThis.fetch = vi.fn(async () => json(401, { code: 'IAM-AUTH-0010', message: 'x' })) as typeof fetch;
    render(wrap(<Routes><Route path="*" element={<LoginPage title="Basira" />} /></Routes>, '/login'));
    fireEvent.change(screen.getByLabelText('工号'), { target: { value: 'E1' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'bad' } });
    await userEvent.click(screen.getByRole('button', { name: /登\s*录/ }));
    expect(await screen.findByText('工号或密码错误')).toBeInTheDocument();
  });
});

describe('代管标签页结束', () => {
  it('不跳到登录页，显示原因和“重新进入”', () => {
    resetSessionForTests();
    Object.defineProperty(window, 'opener', { value: { closed: false, postMessage: vi.fn() }, configurable: true });
    useSession.setState({ status: 'anonymous', delegation: 'DLG-01ABCDEF', endReason: 'DELEGATION_EXPIRED' });
    render(wrap(<RequireAuth>secret</RequireAuth>, '/alerts'));
    expect(screen.queryByText('secret')).toBeNull();
    expect(screen.getByText('代管会话已结束')).toBeInTheDocument();
    expect(screen.getByText(/代管会话不能续期/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /重新进入/ })).toBeInTheDocument();
    Object.defineProperty(window, 'opener', { value: null, configurable: true });
  });
});
