import { PlusOutlined } from '@ant-design/icons';
import { CLASSIFICATIONS, type Row } from '@basira/api';
import { Can } from '@basira/auth';
import { ActionButton, ClassificationTag, DateTime, PageHeader, StatusTag, useUrlParam } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Form, Input, Segmented, Select, Table } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';
import { biz } from '../biz';

export const REPORT_STATUSES = ['DRAFT', 'IN_REVIEW', 'APPROVED', 'PUBLISHED', 'REVOKED', 'ARCHIVED'];

/** 报告列表（6.1）：按状态筛选，新建时选择模板（默认平台模板）。 */
export default function Reports() {
  const { t } = useTranslation('wb');
  const nav = useNavigate();
  const [status = 'ALL', setStatus] = useUrlParam('status', 'ALL');
  const q = useQuery({ queryKey: ['reports', status], queryFn: () => biz.get<Row[]>('/reports', { status: status === 'ALL' ? undefined : status }) });
  const tpl = useQuery({ queryKey: ['report-templates'], queryFn: () => biz.get<Row[]>('/report-templates') });
  return (
    <>
      <PageHeader
        title={t('report.title')}
        extra={
          <>
            <Segmented value={status} onChange={(v) => setStatus(String(v))} options={['ALL', ...REPORT_STATUSES].map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />
            <Can perm="biz.report:edit" write>
              <ActionButton
                label={t('report.new')}
                button={{ type: 'primary', icon: <PlusOutlined /> }}
                initialValues={{ classification: 'INTERNAL' }}
                fields={() => (
                  <>
                    <Form.Item name="title" label={t('common:field.title')} rules={[{ required: true, whitespace: true }]}>
                      <Input maxLength={500} dir="auto" />
                    </Form.Item>
                    <Form.Item name="template_id" label={t('report.template')}>
                      <Select allowClear placeholder={t('report.defaultTemplate')} options={(tpl.data ?? []).map((x) => ({ value: String(x.id), label: String(x.name) }))} />
                    </Form.Item>
                    <Form.Item name="classification" label={t('common:field.classification')} rules={[{ required: true }]}>
                      <Select options={CLASSIFICATIONS.map((c) => ({ value: c, label: <ClassificationTag value={c} /> }))} />
                    </Form.Item>
                  </>
                )}
                onSubmit={(v, key) => biz.post<Row>('/reports', { title: v.title, template_id: v.template_id || undefined, classification: v.classification }, key)}
                onDone={(r) => nav(`/reports/${String((r as Row).id)}`)}
              />
            </Can>
          </>
        }
      />
      <Table<Row>
        rowKey={(r) => String(r.id)}
        loading={q.isLoading}
        dataSource={q.data ?? []}
        columns={[
          { title: t('common:field.title'), render: (_, r) => <Link to={`/reports/${String(r.id)}`}><span dir="auto">{String(r.title)}</span></Link> },
          { title: t('common:field.classification'), width: 120, render: (_, r) => <ClassificationTag value={r.classification as string} /> },
          { title: t('common:field.status'), width: 110, render: (_, r) => <StatusTag value={String(r.status)} /> },
          { title: t('report.author'), width: 140, render: (_, r) => <bdi>{String(r.author_id ?? '')}</bdi> },
          { title: t('common:field.updatedAt'), width: 170, render: (_, r) => <DateTime value={r.updated_at as string} /> },
          { title: t('report.publishedAt'), width: 170, render: (_, r) => <DateTime value={r.published_at as string} /> },
        ]}
      />
    </>
  );
}
