import type { Row } from '@basira/api';
import { hasAny, useSession } from '@basira/auth';
import { PageHeader } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Card, Col, Row as AntRow, Statistic } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';
import { call, itemsOf } from '../api';

interface Pending {
  key: string;
  perms: string[];
  path: string;
  load: () => Promise<number>;
}

const count = (rows: Row[], f: (r: Row) => boolean) => rows.filter(f).length;

/** 待处理事项（6.4 管理台首页）：按本人权限显示。 */
export const PENDING: Pending[] = [
  { key: 'credentialResetsConfirm', perms: ['iam.mfa:reset-confirm'], path: '/credential-resets', load: async () => count(await call.get<Row[]>('iam', '/accounts/credential-resets'), (r) => r.status === 'PENDING') },
  { key: 'credentialResetsExecute', perms: ['iam.mfa:reset-admin'], path: '/credential-resets', load: async () => count(await call.get<Row[]>('iam', '/accounts/credential-resets'), (r) => r.status === 'APPROVED') },
  { key: 'delegationsReview', perms: ['iam.delegation:review'], path: '/delegations', load: async () => count(await call.get<Row[]>('iam', '/delegations'), (r) => r.status === 'PENDING_SECURITY') },
  { key: 'delegationsApprove', perms: ['iam.delegation:approve'], path: '/delegations', load: async () => count(await call.get<Row[]>('iam', '/delegations'), (r) => r.status === 'PENDING_ORG') },
  { key: 'orgExternal', perms: ['me.org-external:approve'], path: '/org-external', load: async () => count(itemsOf<Row>(await call.get('model', '/org-external'), 'requests'), (r) => r.status === 'REQUESTED') },
  { key: 'securityAlerts', perms: ['audit.alert:handle'], path: '/security-alerts', load: async () => (await call.get<Row[]>('audit', '/security-alerts', { status: 'OPEN', limit: 200 })).length },
  { key: 'grantsIn', perms: ['ntf.grant:assign'], path: '/grants', load: async () => count(await call.get<Row[]>('ntf', '/grants', { direction: 'in' }), (r) => r.status === 'ACTIVE') },
  { key: 'publicIssues', perms: ['biz.public-graph:curate'], path: '/public-graph', load: async () => (await call.get<Row[]>('biz', '/admin/public-graph/issues', { status: 'OPEN' })).length },
  { key: 'auditGaps', perms: ['audit.log:read-platform'], path: '/audit/integrity', load: async () => (await call.get<Row[]>('audit', '/gaps')).length },
];

export default function Home() {
  const { t } = useTranslation('admin');
  const me = useSession((s) => s.me);
  const mine = PENDING.filter((p) => hasAny(me?.permissions, p.perms));
  return (
    <>
      <PageHeader title={t('home.title', { name: me?.display_name ?? '' })} sub={me?.org_name} />
      <AntRow gutter={[16, 16]}>
        {mine.map((p) => (
          <Col key={p.key} xs={24} sm={12} lg={6}>
            <PendingCard p={p} />
          </Col>
        ))}
      </AntRow>
    </>
  );
}

function PendingCard({ p }: { p: Pending }) {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['home', p.key], queryFn: p.load, refetchInterval: 60_000 });
  return (
    <Link to={p.path}>
      <Card hoverable size="small">
        <Statistic title={t(`home.${p.key}`)} value={q.error ? '—' : (q.data ?? 0)} loading={q.isLoading} />
      </Card>
    </Link>
  );
}
