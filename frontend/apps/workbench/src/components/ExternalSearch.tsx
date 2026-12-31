import { api } from '@basira/api';
import { DateTime, StatusTag, useErrorMessage } from '@basira/ui';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Alert, Button, Card, Form, Input, InputNumber, Select, Space, Table, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

interface SearchSource {
  id: string;
  name: string;
  status: string;
}

export interface SearchRecord {
  id: string;
  source_id: string;
  query: string;
  status: 'RUNNING' | 'SUCCESS' | 'FAILED';
  result_count: number | null;
  new_count: number | null;
  asset_ids: string[];
  error: string | null;
  created_at: string;
}

const S = '/api/source';

/**
 * 外部搜索（按需信源，如讯飞搜索）。结果作为素材入库，只归本组织；搜索词也只有本人（和审核员）看得到。
 * 同步执行，通常几秒内返回。
 */
export function ExternalSearch() {
  const { t } = useTranslation('wb');
  const err = useErrorMessage();
  const qc = useQueryClient();
  const sources = useQuery({ queryKey: ['search-sources'], queryFn: () => api.get<SearchSource[]>(`${S}/search-sources`) });
  const history = useQuery({ queryKey: ['searches'], queryFn: () => api.get<SearchRecord[]>(`${S}/searches`) });
  const run = useMutation({
    mutationFn: (v: { source_id?: string; query: string; limit?: number }) => api.post<SearchRecord>(`${S}/searches`, v),
    onError: err,
    onSettled: () => qc.invalidateQueries({ queryKey: ['searches'] }),
  });
  const last = run.data;

  return (
    <Card size="small" title={t('extSearch.title')} style={{ marginBlockStart: 16 }}>
      <Typography.Paragraph type="secondary">{t('extSearch.hint')}</Typography.Paragraph>
      {sources.data && sources.data.length === 0 && <Alert type="info" showIcon message={t('extSearch.noSource')} />}
      {!!sources.data?.length && (
        <Form layout="inline" onFinish={(v) => run.mutate(v)} initialValues={{ limit: 10, source_id: sources.data[0].id }}>
          <Form.Item name="source_id">
            <Select aria-label={t('extSearch.source')} style={{ width: 180 }} options={sources.data.map((s) => ({ value: s.id, label: s.name }))} />
          </Form.Item>
          <Form.Item name="query" rules={[{ required: true, whitespace: true, max: 200, message: t('extSearch.queryRule') }]}>
            <Input dir="auto" style={{ width: 320 }} aria-label={t('extSearch.placeholder')} placeholder={t('extSearch.placeholder')} maxLength={200} />
          </Form.Item>
          <Form.Item name="limit" label={t('extSearch.limit')}>
            <InputNumber min={1} max={20} />
          </Form.Item>
          <Button type="primary" htmlType="submit" loading={run.isPending}>
            {t('extSearch.run')}
          </Button>
        </Form>
      )}
      {last && (
        <Alert
          style={{ marginBlock: 12 }}
          type={last.status === 'SUCCESS' ? 'success' : 'error'}
          showIcon
          message={t('extSearch.done', { count: last.result_count ?? 0, fresh: last.new_count ?? 0 })}
          description={
            <Space wrap>
              {last.asset_ids.map((a) => (
                <Link key={a} to={`/assets/${a}`}>
                  {a}
                </Link>
              ))}
            </Space>
          }
        />
      )}
      <Typography.Title level={5} style={{ marginBlockStart: 12 }}>
        {t('extSearch.history')}
      </Typography.Title>
      <Table<SearchRecord>
        size="small"
        rowKey="id"
        loading={history.isLoading}
        dataSource={history.data ?? []}
        pagination={{ pageSize: 10 }}
        columns={[
          { title: t('extSearch.query'), dataIndex: 'query', render: (v: string) => <span dir="auto">{v}</span> },
          { title: t('extSearch.source'), dataIndex: 'source_id', width: 140 },
          {
            title: t('extSearch.status'),
            width: 110,
            render: (_, r) => <StatusTag value={r.status} color={r.status === 'SUCCESS' ? 'green' : r.status === 'FAILED' ? 'red' : 'blue'} />,
          },
          { title: t('extSearch.results'), width: 120, render: (_, r) => (r.result_count == null ? '—' : `${r.result_count} / ${r.new_count ?? 0}`) },
          {
            title: t('extSearch.assets'),
            render: (_, r) => (
              <Space wrap size={4}>
                {r.asset_ids.slice(0, 5).map((a) => (
                  <Link key={a} to={`/assets/${a}`}>
                    {a}
                  </Link>
                ))}
                {r.asset_ids.length > 5 && <Typography.Text type="secondary">+{r.asset_ids.length - 5}</Typography.Text>}
              </Space>
            ),
          },
          { title: t('extSearch.at'), width: 170, render: (_, r) => <DateTime value={r.created_at} /> },
        ]}
      />
    </Card>
  );
}
