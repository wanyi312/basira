import type { Row } from '@basira/api';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/** 待办对账（6.4 运维）：业务服务的待办与通知服务的待办是否一致；差异由对账任务自动补建或关闭。 */
export default function Reconcile() {
  const { t } = useTranslation('admin');
  return (
    <ConfigTable
      title={t('reconcile.title')}
      sub={t('reconcile.sub')}
      queryKey={['ntf-reconcile']}
      load={() => call.get<Row[]>('ntf', '/admin/reconcile', { limit: 100 })}
      columns={['org_id', 'started_at', 'open_tasks', 'created', 'closed', 'error']}
    />
  );
}
