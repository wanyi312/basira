import type { Row } from '@basira/api';
import { ActionButton, DateTime, JsonView, PageHeader, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Card, DatePicker, Form, Switch, Table, Tabs } from 'antd';
import type { Dayjs } from 'dayjs';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';

/** 完整性（6.4 安全审计员）：哈希链校验、每日锚点、序号断档。 */
export default function Integrity() {
  const { t } = useTranslation('admin');
  const ver = useQuery({ queryKey: ['au-verifications'], queryFn: () => call.get<Row[]>('audit', '/verifications', { limit: 50 }), refetchInterval: 10_000 });
  const anchors = useQuery({ queryKey: ['au-anchors'], queryFn: () => call.get<Row[]>('audit', '/anchors', { limit: 31 }) });
  const [all, setAll] = useState(false);
  const gaps = useQuery({ queryKey: ['au-gaps', all], queryFn: () => call.get<Row[]>('audit', '/gaps', { all }) });
  return (
    <>
      <PageHeader
        title={t('integrity.title')}
        extra={
          <ActionButton
            label={t('integrity.verify')}
            reason="none"
            fields={() => (
              <Form.Item name="range" label={t('integrity.range')} rules={[{ required: true }]}>
                <DatePicker.RangePicker showTime />
              </Form.Item>
            )}
            onSubmit={(v, key) => {
              const r = v.range as [Dayjs, Dayjs];
              return call.post('audit', '/verifications', { from: r[0].toISOString(), to: r[1].toISOString() }, key);
            }}
            onDone={() => void ver.refetch()}
          />
        }
      />
      <Tabs
        items={[
          {
            key: 'ver',
            label: t('integrity.verifications'),
            children: (
              <Table
                size="small"
                rowKey="id"
                loading={ver.isLoading}
                dataSource={ver.data ?? []}
                expandable={{ expandedRowRender: (r) => <JsonView value={r.detail ?? r} /> }}
                columns={[
                  { title: t('integrity.range'), render: (_, r) => <><DateTime value={String(r.scope_from)} /> — <DateTime value={String(r.scope_to)} /></> },
                  { title: t('field.triggered_by'), dataIndex: 'triggered_by' },
                  { title: t('field.result'), dataIndex: 'result', render: (v) => <StatusTag value={String(v ?? 'RUNNING')} color={v === 'PASS' || v === 'OK' ? 'green' : v ? 'red' : undefined} /> },
                  { title: t('field.finished_at'), dataIndex: 'finished_at', render: (v) => (v ? <DateTime value={String(v)} /> : '—') },
                ]}
              />
            ),
          },
          {
            key: 'anchors',
            label: t('integrity.anchors'),
            children: (
              <Table
                size="small"
                rowKey="day"
                loading={anchors.isLoading}
                dataSource={anchors.data ?? []}
                expandable={{ expandedRowRender: (r) => <JsonView value={r} /> }}
                columns={[
                  { title: t('field.day'), dataIndex: 'day' },
                  { title: t('field.key_id'), dataIndex: 'key_id' },
                  { title: t('field.created_at'), dataIndex: 'created_at', render: (v) => <DateTime value={String(v)} /> },
                ]}
              />
            ),
          },
          {
            key: 'gaps',
            label: t('integrity.gaps'),
            children: (
              <Card size="small" extra={<Switch checked={all} onChange={setAll} checkedChildren={t('integrity.allGaps')} unCheckedChildren={t('integrity.openGaps')} />}>
                <Table
                  size="small"
                  rowKey={(r) => `${r.producer_instance}-${r.expected_seq}`}
                  loading={gaps.isLoading}
                  dataSource={gaps.data ?? []}
                  columns={[
                    { title: t('field.producer_instance'), dataIndex: 'producer_instance' },
                    { title: t('field.expected_seq'), dataIndex: 'expected_seq' },
                    { title: t('field.received_seq'), dataIndex: 'received_seq' },
                    { title: t('field.detected_at'), dataIndex: 'detected_at', render: (v) => <DateTime value={String(v)} /> },
                    { title: t('field.resolved_at'), dataIndex: 'resolved_at', render: (v) => (v ? <DateTime value={String(v)} /> : '—') },
                  ]}
                />
              </Card>
            ),
          },
        ]}
      />
    </>
  );
}
