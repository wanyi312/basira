import { api, type Row } from '@basira/api';
import { DateTime, PageHeader, StatusTag, Watermark, errorText } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, App, Button, Card, Table } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useParams } from 'react-router';
import type { Section } from './ReportEditor';

/** 跨组织报告的在线查看：始终加水印（内容由通知交付服务给出，含组织）（5.4）。 */
function GrantView({ id }: { id: string }) {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const q = useQuery({ queryKey: ['grant-report', id], queryFn: () => api.get<{ snapshot: Row; watermark: string }>(`/api/ntf/grants/${id}/report`), retry: false });
  if (q.isError) return <Alert type="error" message={errorText(q.error)} />;
  const s = q.data?.snapshot;
  const content = (s?.content ?? s?.body ?? s) as Row | undefined;
  const sections = ((content?.sections as Section[]) ?? []) as Section[];
  const pdf = async () => {
    try {
      const blob = await api.blob(`/api/ntf/grants/${id}/report.pdf`);
      const url = URL.createObjectURL(blob);
      window.open(url, '_blank', 'noopener');
      setTimeout(() => URL.revokeObjectURL(url), 60_000);
    } catch (e) {
      void message.error(errorText(e));
    }
  };
  return (
    <>
      <Watermark text={q.data?.watermark ?? ''} enabled={!!q.data?.watermark} />
      <PageHeader title={<span dir="auto">{String(s?.title ?? id)}</span>} extra={<Button onClick={() => void pdf()}>{t('report.pdf')}</Button>} />
      {sections.map((sec) => (
        <Card key={sec.key} size="small" title={<span dir="auto">{sec.title}</span>} style={{ marginBlockEnd: 12 }}>
          <div dir="auto" style={{ whiteSpace: 'pre-wrap' }}>{sec.content}</div>
        </Card>
      ))}
    </>
  );
}

/** 收到的报告（6.1）：其他组织交付给本组织的报告快照。 */
export default function Received() {
  const { id } = useParams();
  const { t } = useTranslation('wb');
  const q = useQuery({ queryKey: ['grants-in'], queryFn: () => api.get<Row[]>('/api/ntf/grants', { direction: 'in' }), enabled: !id });
  if (id) return <GrantView id={id} />;
  return (
    <>
      <PageHeader title={t('received.title')} />
      <Table<Row>
        rowKey={(r) => String(r.id)}
        loading={q.isLoading}
        dataSource={q.data ?? []}
        columns={[
          { title: t('common:field.title'), render: (_, r) => <Link to={`/received/${String(r.id)}`}><span dir="auto">{String(r.title ?? r.report_id)}</span></Link> },
          { title: t('received.fromOrg'), render: (_, r) => <bdi>{String(r.org_id)}</bdi> },
          { title: t('common:field.status'), render: (_, r) => <StatusTag value={String(r.status)} /> },
          { title: t('common:field.createdAt'), render: (_, r) => <DateTime value={r.created_at as string} /> },
          { title: t('received.expires'), render: (_, r) => <DateTime value={r.expires_at as string} /> },
        ]}
      />
    </>
  );
}
