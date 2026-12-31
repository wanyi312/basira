import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { ActionButton, DateTime, PageHeader, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Descriptions, Form, Input, Timeline } from 'antd';
import { useTranslation } from 'react-i18next';
import { call, itemsOf } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/**
 * 外部处理（6.4）：组织管理员为本组织申请或关闭“允许外部提供方处理本组织非涉密数据”；
 * 安全管理员审核申请。
 */
export default function OrgExternal() {
  const approve = usePerm('me.org-external:approve');
  return approve ? <Review /> : <Mine />;
}

function Mine() {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: ['org-external'], queryFn: () => call.get<Row>('model', '/org-external') });
  const s = (q.data?.current as Row | null) ?? {};
  const log = (q.data?.log as Row[]) ?? [];
  const status = String(s.status ?? 'DISABLED');
  return (
    <>
      <PageHeader
        title={t('orgExternal.title')}
        sub={t('orgExternal.sub')}
        extra={
          <>
            <ActionButton
              label={t('orgExternal.request')}
              reason="required"
              disabledReason={['REQUESTED', 'APPROVED'].includes(status) ? t('orgExternal.already') : null}
              onSubmit={(v, key) => call.post('model', '/org-external:request', { reason: v.reason }, key)}
              onDone={() => void q.refetch()}
            />
            <ActionButton
              label={t('orgExternal.disable')}
              reason="optional"
              button={{ danger: true }}
              disabledReason={status === 'DISABLED' ? t('orgExternal.notOn') : null}
              onSubmit={(v, key) => call.post('model', '/org-external:disable', { reason: v.reason }, key)}
              onDone={() => void q.refetch()}
            />
          </>
        }
      />
      {q.error ? (
        <Alert type="error" showIcon message={String((q.error as Error).message)} />
      ) : (
        <Descriptions bordered column={1} size="small">
          <Descriptions.Item label={t('field.status')}><StatusTag value={status} /></Descriptions.Item>
          <Descriptions.Item label={t('field.reason')}>{String(s.reason ?? '—')}</Descriptions.Item>
          <Descriptions.Item label={t('field.comment')}>{String(s.comment ?? '—')}</Descriptions.Item>
          <Descriptions.Item label={t('field.decided_at')}>{s.decided_at ? <DateTime value={String(s.decided_at)} /> : '—'}</Descriptions.Item>
        </Descriptions>
      )}
      <Timeline
        style={{ marginBlockStart: 24 }}
        items={log.map((e) => ({
          children: (
            <>
              <StatusTag value={String(e.action)} /> {String(e.actor ?? '')} <DateTime value={String(e.at)} />
              {e.note ? <div dir="auto">{String(e.note)}</div> : null}
            </>
          ),
        }))}
      />
    </>
  );
}

function Review() {
  const { t } = useTranslation('admin');
  return (
    <ConfigTable
      title={t('orgExternal.reviewTitle')}
      queryKey={['org-external', 'all']}
      rowKey="org_id"
      load={async () => itemsOf<Row>(await call.get('model', '/org-external'), 'requests')}
      columns={['org_id', 'status', 'reason', 'requested_by', 'requested_at', 'comment']}
      actions={[
        { label: t('approve'), reason: 'none', show: (r) => r.status === 'REQUESTED',
          fields: () => <CommentField />, run: (r, v, key) => call.post('model', `/org-external/${r.org_id}/approve`, { comment: v.comment }, key) },
        { label: t('reject'), danger: true, show: (r) => r.status === 'REQUESTED',
          fields: () => <CommentField required />, run: (r, v, key) => call.post('model', `/org-external/${r.org_id}/reject`, { comment: v.comment }, key) },
      ]}
    />
  );
}

function CommentField({ required }: { required?: boolean }) {
  const { t } = useTranslation('admin');
  return (
    <Form.Item name="comment" label={t('field.comment')} rules={[{ required, max: 500 }]}>
      <Input.TextArea rows={3} />
    </Form.Item>
  );
}
