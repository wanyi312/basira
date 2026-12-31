import { logout, useSession } from '@basira/auth';
import { AppShell, filterMenu, LoginPage, NotFound, RequireAuth, RequirePerm } from '@basira/ui';
import { AimOutlined } from '@ant-design/icons';
import { Button, Flex, Result, Spin } from 'antd';
import { lazy, Suspense, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Route, Routes } from 'react-router';
import { HeaderExtra } from './HeaderExtra';
import { MENU } from './menu';

const Overview = lazy(() => import('./pages/Overview'));
const Search = lazy(() => import('./pages/Search'));
const News = lazy(() => import('./pages/News'));
const Documents = lazy(() => import('./pages/Documents'));
const DocumentWorkbench = lazy(() => import('./pages/DocumentWorkbench'));
const AudioStudio = lazy(() => import('./pages/AudioStudio'));
const Upload = lazy(() => import('./pages/Upload'));
const AssetDetail = lazy(() => import('./pages/AssetDetail'));
const Graph = lazy(() => import('./pages/Graph'));
const EntityDetail = lazy(() => import('./pages/EntityDetail'));
const Alerts = lazy(() => import('./pages/Alerts'));
const AlertDetail = lazy(() => import('./pages/AlertDetail'));
const AlertRules = lazy(() => import('./pages/AlertRules'));
const Watchlists = lazy(() => import('./pages/Watchlists'));
const Gnss = lazy(() => import('./pages/Gnss'));
const Voiceprints = lazy(() => import('./pages/Voiceprints'));
const Corroborations = lazy(() => import('./pages/Corroborations'));
const MergeSuggestions = lazy(() => import('./pages/MergeSuggestions'));
const Assessments = lazy(() => import('./pages/Assessments'));
const AssessmentDetail = lazy(() => import('./pages/AssessmentDetail'));
const Reports = lazy(() => import('./pages/Reports'));
const ReportEditor = lazy(() => import('./pages/ReportEditor'));
const Received = lazy(() => import('./pages/Received'));
const Approvals = lazy(() => import('./pages/Approvals'));
const Messages = lazy(() => import('./pages/Messages'));
const Settings = lazy(() => import('./pages/Settings'));
const FusionTasks = lazy(() => import('./pages/FusionTasks'));
const Knowledge = lazy(() => import('./pages/Knowledge'));
const FusionSessions = lazy(() => import('./pages/FusionSessions'));
const FusionNew = lazy(() => import('./pages/FusionSessions').then((m) => ({ default: m.FusionNew })));
const FusionWorkbench = lazy(() => import('./pages/FusionWorkbench'));

function P({ perms, children }: { perms?: string[]; children: ReactNode }) {
  return (
    <RequirePerm perms={perms}>
      <Suspense
        fallback={
          <Flex justify="center" style={{ padding: 48 }}>
            <Spin />
          </Flex>
        }
      >
        {children}
      </Suspense>
    </RequirePerm>
  );
}

const READ = ['biz.workbench:read'];

function NoRole({ brand }: { brand: ReactNode }) {
  const { t } = useTranslation('wb');
  const me = useSession((s) => s.me);
  return (
    <Flex vertical align="center" justify="center" style={{ minHeight: '100vh', padding: 24 }}>
      <div style={{ fontWeight: 600, marginBlockEnd: 8 }}>{brand}</div>
      <Result
        status="info"
        title={t('noRole.title')}
        subTitle={t('noRole.body', { name: me?.display_name ?? '', org: me?.org_name ?? '' })}
        extra={<Button onClick={() => void logout()}>{t('common:nav.logout')}</Button>}
      />
    </Flex>
  );
}

/** 侧栏品牌：细边方框里的瞄准标记 + 系统名（参照演示系统）。 */
function Brand({ text }: { text: string }) {
  return (
    <Flex align="center" gap={10}>
      <span
        aria-hidden
        style={{
          display: 'inline-flex',
          alignItems: 'center',
          justifyContent: 'center',
          flex: 'none',
          width: 28,
          height: 28,
          border: '1px solid var(--basira-brand-border, currentColor)',
          color: 'var(--basira-brand-mark, inherit)',
          borderRadius: 2,
        }}
      >
        <AimOutlined />
      </span>
      <span style={{ letterSpacing: '0.02em' }}>{text}</span>
    </Flex>
  );
}

export function App() {
  const { t } = useTranslation('wb');
  // 本组织开启时工作台加水印（待确认问题第 31 项，组织管理员在管理台“组织设置”中开启）
  const watermark = useSession((s) => !!s.me?.org_settings?.workbench_watermark);
  // 账号还没有任何工作台权限（未分配业务角色）：不进入工作台，直接说明原因和下一步，避免每个页面都报“无权限”
  const perms = useSession((s) => s.me?.permissions);
  const noRole = !!perms && filterMenu(MENU, perms).length === 0;
  return (
    <Routes>
      <Route path="/login" element={<LoginPage title={t('brand')} subtitle={t('brandSub')} />} />
      <Route
        element={
          <RequireAuth>
            {noRole ? (
              <NoRole brand={<Brand text={t('brand')} />} />
            ) : (
              <AppShell brand={<Brand text={t('brand')} />} menu={MENU} headerExtra={<HeaderExtra />} settingsPath="/settings" watermark={watermark} appName={t('brand')} />
            )}
          </RequireAuth>
        }
      >
        <Route index element={<P perms={READ}><Overview /></P>} />
        <Route path="news" element={<P perms={READ}><News /></P>} />
        <Route path="documents" element={<P perms={READ}><Documents /></P>} />
        <Route path="documents/:id" element={<P perms={READ}><DocumentWorkbench /></P>} />
        <Route path="audio/:id?" element={<P perms={READ}><AudioStudio /></P>} />
        <Route path="search" element={<P perms={READ}><Search /></P>} />
        <Route path="upload" element={<P perms={['source.asset:upload']}><Upload /></P>} />
        <Route path="assets/:id" element={<P perms={READ}><AssetDetail /></P>} />
        <Route path="graph" element={<P perms={READ}><Graph /></P>} />
        <Route path="gnss" element={<P perms={READ}><Gnss /></P>} />
        <Route path="voiceprints" element={<P perms={['me.voiceprint:read']}><Voiceprints /></P>} />
        <Route path="entities/:id" element={<P perms={READ}><EntityDetail /></P>} />
        <Route path="alerts" element={<P perms={READ}><Alerts /></P>} />
        <Route path="alerts/:id" element={<P perms={READ}><AlertDetail /></P>} />
        <Route path="alert-rules" element={<P perms={['biz.alert-rule:edit', 'biz.alert-rule:submit']}><AlertRules /></P>} />
        <Route path="watchlists" element={<P perms={['biz.watchlist:edit']}><Watchlists /></P>} />
        <Route path="corroborations" element={<P perms={READ}><Corroborations /></P>} />
        <Route path="merge-suggestions" element={<P perms={['biz.merge:submit']}><MergeSuggestions /></P>} />
        <Route path="assessments" element={<P perms={['biz.assessment:edit', 'biz.assessment:submit']}><Assessments /></P>} />
        <Route path="assessments/:id" element={<P perms={READ}><AssessmentDetail /></P>} />
        <Route path="reports" element={<P perms={['biz.report:*']}><Reports /></P>} />
        <Route path="reports/:id" element={<P perms={['biz.report:*']}><ReportEditor /></P>} />
        <Route path="received" element={<P perms={['ntf.grant:read-in']}><Received /></P>} />
        <Route path="received/:id" element={<P perms={['ntf.grant:read-in']}><Received /></P>} />
        <Route path="approvals" element={<P perms={['biz.approval:act', 'biz.workbench:read']}><Approvals /></P>} />
        <Route path="messages" element={<P perms={['ntf.message:read']}><Messages /></P>} />
        <Route path="fusion-tasks" element={<P perms={READ}><FusionTasks /></P>} />
        <Route path="fusion" element={<P perms={READ}><FusionSessions /></P>} />
        <Route path="fusion/new" element={<P perms={['biz.fusion-session:edit']}><FusionNew /></P>} />
        <Route path="fusion/:id" element={<P perms={READ}><FusionWorkbench /></P>} />
        <Route path="knowledge" element={<P perms={['data.content:read']}><Knowledge /></P>} />
        <Route path="settings" element={<P><Settings /></P>} />
        <Route path="*" element={<NotFound />} />
      </Route>
    </Routes>
  );
}
