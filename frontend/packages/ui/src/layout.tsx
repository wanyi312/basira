import { hasAny, keepAlive, logout, useSession } from '@basira/auth';
import { LANGUAGES, setLanguage, useLanguage, type Language } from '@basira/i18n';
import { Avatar, Button, Dropdown, Flex, Layout, Menu, Modal, Select, theme, Typography } from 'antd';
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Outlet, useLocation, useNavigate } from 'react-router';
import { Watermark } from './Watermark';

export interface MenuEntry {
  key: string;
  /** 菜单文字的文案键。 */
  label: string;
  path?: string;
  icon?: ReactNode;
  /** 满足任一权限点即显示（F3）。 */
  perms?: string[];
  children?: MenuEntry[];
}

export function filterMenu(entries: MenuEntry[], perms: readonly string[] | undefined): MenuEntry[] {
  const out: MenuEntry[] = [];
  for (const e of entries) {
    if (!hasAny(perms, e.perms)) continue;
    if (e.children) {
      const c = filterMenu(e.children, perms);
      if (c.length) out.push({ ...e, children: c });
    } else {
      out.push(e);
    }
  }
  return out;
}

function flatten(entries: MenuEntry[]): MenuEntry[] {
  return entries.flatMap((e) => (e.children ? flatten(e.children) : [e]));
}

/** 当前路径对应的菜单项：路径前缀最长的一项。 */
export function selectedKey(entries: MenuEntry[], pathname: string): string | undefined {
  let best: MenuEntry | undefined;
  for (const e of flatten(entries)) {
    if (!e.path) continue;
    const hit = e.path === '/' ? pathname === '/' : pathname === e.path || pathname.startsWith(`${e.path}/`);
    if (hit && (!best || (best.path?.length ?? 0) < e.path.length)) best = e;
  }
  return best?.key;
}

function LanguageSwitch() {
  const { lang } = useLanguage();
  return (
    <Select<Language>
      size="small"
      value={lang}
      style={{ width: 110 }}
      onChange={(v) => void setLanguage(v)}
      options={LANGUAGES.map((l) => ({ value: l.code, label: l.label }))}
      aria-label="language"
    />
  );
}

export { LanguageSwitch };

/** 代管访问横条（3.4）。 */
function DelegationBanner() {
  const { t } = useTranslation();
  const me = useSession((s) => s.me);
  const end = useSession((s) => s.sessionExpiresAt);
  const [now, setNow] = useState(Date.now());
  useEffect(() => {
    const id = setInterval(() => setNow(Date.now()), 30_000);
    return () => clearInterval(id);
  }, []);
  if (!me?.delegation_grant_id) return null;
  const minutes = end ? Math.max(0, Math.ceil((end - now) / 60_000)) : null;
  return (
    <Flex
      role="status"
      align="center"
      justify="space-between"
      style={{ background: '#cf1322', color: '#fff', padding: '6px 16px' }}
    >
      <span>
        {t('delegation.banner', {
          org: me.org_name,
          mode: me.read_only ? t('delegation.readOnly') : t('delegation.readWrite'),
          minutes: minutes ?? '—',
        })}
      </span>
      <Button size="small" ghost onClick={() => void logout('DELEGATION_ENDED')}>
        {t('delegation.end')}
      </Button>
    </Flex>
  );
}

function IdleWarning() {
  const { t } = useTranslation();
  const left = useSession((s) => s.idleWarning);
  return (
    <Modal
      open={left !== null}
      title={t('idle.title')}
      onOk={keepAlive}
      onCancel={keepAlive}
      okText={t('idle.keep')}
      cancelButtonProps={{ style: { display: 'none' } }}
    >
      {t('idle.body', { seconds: left ?? 0 })}
    </Modal>
  );
}

export interface AppShellProps {
  brand: ReactNode;
  menu: MenuEntry[];
  headerExtra?: ReactNode;
  /** 页面水印（工作台按组织配置开启；管理台不加）。 */
  watermark?: boolean;
  settingsPath?: string;
  /** 浏览器标签标题中的系统名（“当前页 - 系统名”）。 */
  appName?: string;
}

export function AppShell(p: AppShellProps) {
  const { t } = useTranslation();
  const me = useSession((s) => s.me);
  const nav = useNavigate();
  const loc = useLocation();
  const [collapsed, setCollapsed] = useState(false);
  const { token } = theme.useToken();
  const entries = useMemo(() => filterMenu(p.menu, me?.permissions), [p.menu, me?.permissions]);
  const selected = selectedKey(entries, loc.pathname);
  const toItems = (es: MenuEntry[]): NonNullable<Parameters<typeof Menu>[0]['items']> =>
    es.map((e) =>
      e.children
        ? { key: e.key, icon: e.icon, label: t(e.label), children: toItems(e.children) }
        : { key: e.key, icon: e.icon, label: t(e.label), onClick: () => e.path && nav(e.path) },
    );
  const current = selected ? flatten(entries).find((e) => e.key === selected) : undefined;
  const currentLabel = current ? t(current.label) : '';
  useEffect(() => {
    const app = p.appName ?? 'Basira';
    document.title = currentLabel ? `${currentLabel} - ${app}` : app;
  }, [currentLabel, p.appName]);
  // 只有内容区滚动（菜单栏、页头固定）：切换页面时内容区回到顶部
  const main = useRef<HTMLElement>(null);
  useEffect(() => {
    main.current?.scrollTo({ top: 0 });
  }, [loc.pathname]);
  const wmText = me ? `${me.display_name} · ${me.employee_no} · ${new Date().toLocaleDateString('sv-SE')}` : '';

  return (
    <Layout className="basira-shell">
      <a className="basira-skip" href="#main">
        {t('nav.skipToMain')}
      </a>
      <DelegationBanner />
      <Layout className="basira-shell-body">
        <Layout.Sider className="basira-sider" collapsible collapsed={collapsed} onCollapse={setCollapsed} width={220} theme="light">
          <div className="basira-brand" style={{ padding: '14px 16px', fontWeight: 600, whiteSpace: 'nowrap', overflow: 'hidden' }}>
            {p.brand}
          </div>
          <Menu
            className="basira-nav"
            mode="inline"
            selectedKeys={selected ? [selected] : []}
            defaultOpenKeys={entries.filter((e) => e.children).map((e) => e.key)}
            items={toItems(entries)}
          />
        </Layout.Sider>
        <Layout className="basira-shell-main">
          <Layout.Header style={{ background: token.colorBgContainer, paddingInline: 16, borderBlockEnd: `1px solid ${token.colorBorderSecondary}` }}>
            <Flex justify="flex-end" align="center" gap={12} style={{ height: '100%' }}>
              {p.headerExtra}
              <LanguageSwitch />
              {me && (
                <Dropdown
                  menu={{
                    items: [
                      { key: 'org', label: <Typography.Text type="secondary">{me.org_name}</Typography.Text>, disabled: true },
                      ...(p.settingsPath ? [{ key: 'settings', label: t('nav.settings'), onClick: () => nav(p.settingsPath!) }] : []),
                      { key: 'logout', label: t('nav.logout'), onClick: () => void logout() },
                    ],
                  }}
                >
                  <Flex align="center" gap={6} style={{ cursor: 'pointer' }}>
                    <Avatar size="small">{me.display_name.slice(0, 1)}</Avatar>
                    <span dir="auto">{me.display_name}</span>
                    <bdi style={{ color: token.colorTextTertiary }}>{me.employee_no}</bdi>
                  </Flex>
                </Dropdown>
              )}
            </Flex>
          </Layout.Header>
          <Layout.Content id="main" ref={main} tabIndex={-1} className="basira-main" style={{ padding: 20, outline: 'none' }}>
            <Outlet />
          </Layout.Content>
        </Layout>
      </Layout>
      <IdleWarning />
      <Watermark text={wmText} enabled={!!p.watermark && !!me} />
    </Layout>
  );
}
