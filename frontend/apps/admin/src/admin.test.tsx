import { filterMenu } from '@basira/ui';
import dayjs from 'dayjs';
import { MENU } from './menu';
import { validateNodes } from './pages/biz/Processes';
import { toCriteria } from './pages/audit/Records';
import { roleIds } from './pages/iam/OrgAccounts';
import { ROLE_CODE } from './pages/iam/OrgRoles';
import { policyError, POLICY_FIELDS } from './pages/iam/SecurityPolicies';
import { parsePayload, shortClass } from './pages/ops/DeadLetters';
import { mergeChecked, templateOptions, type Perm } from './components/PermissionPicker';

const keys = (perms: string[]) => filterMenu(MENU, perms).flatMap((e) => [e.key, ...(e.children ?? []).map((c) => c.key)]);

describe('管理台菜单按角色显示（6.4）', () => {
  it('组织管理员只看到本组织相关菜单', () => {
    const k = keys(['iam.org-account:read', 'biz.process:manage', 'ntf.grant:assign', 'me.org-external:request', 'iam.delegation:approve', 'audit.log:read-org']);
    expect(k).toEqual(expect.arrayContaining(['org-accounts', 'processes', 'grants', 'org-external', 'delegations', 'records']));
    expect(k).not.toContain('orgs');
    expect(k).not.toContain('providers');
    expect(k).not.toContain('integrity');
  });

  it('安全审计员只看到审计', () => {
    const k = keys(['audit.log:read-platform', 'audit.log:read-auditor', 'audit.log:export']);
    expect(k).toEqual(['home', 'audit', 'records', 'integrity']);
  });

  it('没有管理权限时没有菜单', () => {
    expect(keys(['biz.workbench:read'])).toEqual([]);
  });
});

describe('流程设计器校验与后端一致', () => {
  it('启用时至少一个节点；角色编码格式；最多 10 个', () => {
    expect(validateNodes([], true)).toBe('processes.needNode');
    expect(validateNodes([], false)).toBeNull();
    expect(validateNodes([{ name: '审核', role_code: 'reviewer', mode: 'ANY' }], true)).toBe('processes.badRole');
    expect(validateNodes([{ name: ' ', role_code: 'REVIEWER', mode: 'ANY' }], true)).toBe('processes.needName');
    const n = { name: 'x', role_code: 'REVIEWER', mode: 'ALL' as const };
    expect(validateNodes(Array(11).fill(n), true)).toBe('processes.tooMany');
    expect(validateNodes(Array(10).fill(n), true)).toBeNull();
  });
});

describe('审计检索条件', () => {
  it('去掉空值、时间转 ISO', () => {
    const from = dayjs('2026-12-01T00:00:00Z');
    expect(toCriteria({ range: [from, null], actor_id: ' ACC-1 ', action: '', trace_id: undefined })).toEqual({ from: from.toISOString(), actor_id: 'ACC-1' });
  });
});

it('组织账号的角色列表兼容数组和逗号字符串', () => {
  expect(roleIds(['A', 'B'])).toEqual(['A', 'B']);
  expect(roleIds('{A,B}')).toEqual(['A', 'B']);
  expect(roleIds(null)).toEqual([]);
});

describe('角色模板与自定义角色', () => {
  it('安全管理员看到角色模板和权限点，组织管理员看到本组织角色', () => {
    expect(keys(['iam.role-template:manage'])).toEqual(['iam', 'role-templates', 'permissions']);
    expect(keys(['iam.org-role:manage'])).toEqual(['org', 'org-roles']);
  });

  const all: Perm[] = [
    { code: 'biz.report:export', service: 'basira-biz', name: '导出', scope: 'ORG', org_grantable: true },
    { code: 'iam.org-account:create', service: 'basira-iam', name: '建账号', scope: 'ORG', org_grantable: false },
    { code: 'iam.org:create', service: 'basira-iam', name: '开通组织', scope: 'PLATFORM', org_grantable: false },
    { code: 'biz.old:x', service: 'basira-biz', name: '旧', scope: 'ORG', org_grantable: true, deprecated: true },
  ];

  it('模板只能选组织范围、未废弃的权限点；组织管理类只能放进组织管理员模板', () => {
    const rev = templateOptions(all, 'REVIEWER', 'locked');
    expect(rev.map((o) => o.code)).toEqual(['biz.report:export', 'iam.org-account:create']);
    expect(rev.find((o) => o.code === 'iam.org-account:create')?.locked).toBe('locked');
    expect(templateOptions(all, 'ORG_ADMIN', 'locked').every((o) => !o.locked)).toBe(true);
  });

  it('勾选时保留未显示的原值，去掉分组节点', () => {
    expect(mergeChecked(['svc:basira-biz', 'biz.report:export'], ['biz.report:export', 'a:b'], ['a:b', 'hidden:x'])).toEqual(['biz.report:export', 'hidden:x']);
  });

  it('角色编码格式与后端一致', () => {
    expect(ROLE_CODE.test('EXPORTER')).toBe(true);
    expect(ROLE_CODE.test('A1_B')).toBe(true);
    expect(ROLE_CODE.test('X')).toBe(false);
    expect(ROLE_CODE.test('bad-code')).toBe(false);
    expect(ROLE_CODE.test('1ABC')).toBe(false);
  });
});

describe('安全策略与死信', () => {
  it('安全管理员在安全菜单下看到安全策略；系统管理员在运维菜单下看到死信', () => {
    expect(keys(['iam.policy:manage'])).toEqual(['security', 'security-policies']);
    expect(keys(['me.dead-letter:manage'])).toEqual(['ops', 'dead-letters']);
    expect(keys(['data.projection:manage', 'ntf.reconcile:read'])).toEqual(['ops', 'projections', 'reconcile']);
  });

  it('策略字段与后端一致；空闲超时不能长于会话最长时间', () => {
    expect(Object.keys(POLICY_FIELDS)).toEqual(['password', 'lockout', 'session']);
    expect(policyError('session', { idle_minutes: 120, absolute_hours: 1 })).toBe('policies.idleOverAbsolute');
    expect(policyError('session', { idle_minutes: 60, absolute_hours: 1 })).toBeNull();
    expect(policyError('lockout', { max_failures: 5 })).toBeNull();
  });

  it('死信：异常类名取最后一段，JSON 内容格式化', () => {
    expect(shortClass('java.lang.IllegalStateException')).toBe('IllegalStateException');
    expect(shortClass(null)).toBe('—');
    expect(parsePayload('{"a":1}')).toEqual({ a: 1 });
    expect(parsePayload('not json')).toBe('not json');
  });
});
