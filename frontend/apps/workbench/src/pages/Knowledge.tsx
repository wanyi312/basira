import { api, type Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { ActionButton, DateTime, OpenButton, PageHeader, StatusTag, useUrlParam } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Card, Drawer, Empty, Form, Input, List, Select, Space, Table, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';

const D = '/api/data';

interface Hit {
  chunk_id: string;
  document_id: string;
  org_id: string;
  title: string;
  heading?: string | null;
  text: string;
  source_type: string;
  score: number;
}

/**
 * 知识库（数据知识服务第 9 章）：本组织的资料（上传的文本、已处理的素材、签发的报告自动入库）和公共知识。
 * 检索按关键词和语义融合；智能问答也会引用这里的段落。
 */
export default function Knowledge() {
  const { t } = useTranslation('wb');
  const manage = usePerm('data.kb:manage');
  const [filter = '', setFilter] = useUrlParam('filter');
  // 清空状态表示“全部”，地址栏中记为 ALL
  const [statusParam, setStatusParam] = useUrlParam('status', 'ACTIVE');
  const status = statusParam === 'ALL' ? undefined : statusParam;
  const setStatus = (v?: string) => setStatusParam(v ?? 'ALL');
  const [query = '', setQuery] = useUrlParam('q');
  const [doc, setDoc] = useUrlParam('doc');
  const docs = useQuery({
    queryKey: ['kb-docs', filter, status],
    queryFn: () => api.get<Row[]>(`${D}/kb/documents`, { q: filter || undefined, status, limit: 200 }),
  });
  const hits = useQuery({
    queryKey: ['kb-search', query],
    queryFn: () => api.post<{ items: Hit[]; mode: string }>(`${D}/kb/search`, { q: query, mode: 'hybrid', limit: 10 }),
    enabled: query.trim().length >= 2,
  });

  return (
    <>
      <PageHeader
        title={t('kb.title')}
        sub={t('kb.sub')}
        extra={
          manage && (
            <ActionButton
              label={t('kb.add')}
              button={{ type: 'primary' }}
              reason="none"
              fields={() => (
                <>
                  <Form.Item name="title" label={t('kb.docTitle')} rules={[{ required: true, max: 300 }]}>
                    <Input />
                  </Form.Item>
                  <Form.Item name="text" label={t('kb.text')} extra={t('kb.textHint')} rules={[{ required: true, max: 500000 }]}>
                    <Input.TextArea rows={12} />
                  </Form.Item>
                  <Form.Item name="classification" label={t('kb.classification')}>
                    <Select allowClear options={['PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'SECRET'].map((c) => ({ value: c, label: c }))} />
                  </Form.Item>
                  <Form.Item name="tags" label={t('kb.tags')}>
                    <Select mode="tags" tokenSeparators={[',', '，']} />
                  </Form.Item>
                </>
              )}
              onSubmit={(v, key) => api.post(`${D}/kb/documents`, v, { idempotencyKey: key })}
              onDone={() => docs.refetch()}
            />
          )
        }
      />
      <Card size="small" style={{ marginBottom: 16 }}>
        <Input.Search enterButton allowClear aria-label={t('kb.searchHint')} placeholder={t('kb.searchHint')} defaultValue={query} onSearch={setQuery} maxLength={200} />
        {query.trim().length >= 2 && (
          <List
            style={{ marginTop: 12 }}
            loading={hits.isLoading}
            locale={{ emptyText: <Empty description={t('kb.noHits')} /> }}
            dataSource={hits.data?.items ?? []}
            renderItem={(h) => (
              <List.Item key={h.chunk_id} onClick={() => setDoc(h.document_id)} style={{ cursor: 'pointer' }}>
                <List.Item.Meta
                  title={
                    <Space wrap>
                      <OpenButton onOpen={() => setDoc(h.document_id)}><span dir="auto">{h.title}</span></OpenButton>
                      {h.heading && <Typography.Text type="secondary" dir="auto">· {h.heading}</Typography.Text>}
                      <Tag>{t(`kb.source.${h.source_type}`, h.source_type)}</Tag>
                      {h.org_id === 'PUBLIC' && <Tag color="green">{t('kb.public')}</Tag>}
                    </Space>
                  }
                  description={<Typography.Paragraph ellipsis={{ rows: 3 }} dir="auto" style={{ marginBottom: 0 }}>{h.text}</Typography.Paragraph>}
                />
              </List.Item>
            )}
          />
        )}
      </Card>
      <Table<Row>
        size="small"
        rowKey="id"
        loading={docs.isLoading}
        dataSource={docs.data ?? []}
        title={() => (
          <Space>
            <Input.Search allowClear aria-label={t('kb.filter')} placeholder={t('kb.filter')} defaultValue={filter} onSearch={setFilter} style={{ width: 240 }} />
            <Select allowClear aria-label={t('common:field.status')} value={status} onChange={setStatus} style={{ width: 140 }} options={['ACTIVE', 'DISABLED'].map((s) => ({ value: s, label: <StatusTag value={s} /> }))} />
          </Space>
        )}
        onRow={(r) => ({ onClick: () => setDoc(String(r.id)), style: { cursor: 'pointer' } })}
        columns={[
          { key: 'title', dataIndex: 'title', title: t('kb.docTitle'), render: (v, r) => <Space><OpenButton onOpen={() => setDoc(String(r.id))}><span dir="auto">{String(v)}</span></OpenButton>{r.org_id === 'PUBLIC' && <Tag color="green">{t('kb.public')}</Tag>}</Space> },
          { key: 'source_type', dataIndex: 'source_type', title: t('kb.sourceType'), render: (v) => t(`kb.source.${v}`, String(v)) },
          { key: 'tags', dataIndex: 'tags', title: t('kb.tags'), render: (v: string[]) => (v ?? []).map((x) => <Tag key={x}>{x}</Tag>) },
          { key: 'chunks', dataIndex: 'chunks', title: t('kb.chunks') },
          { key: 'status', dataIndex: 'status', title: t('common:field.status'), render: (v) => <StatusTag value={String(v)} /> },
          { key: 'updated_at', dataIndex: 'updated_at', title: t('kb.updatedAt'), render: (v) => <DateTime value={String(v)} /> },
        ]}
      />
      <Drawer open={doc != null} width={760} onClose={() => setDoc(null)} destroyOnHidden>
        {doc && <DocDetail id={doc} manage={manage} onChanged={() => docs.refetch()} />}
      </Drawer>
    </>
  );
}

function DocDetail({ id, manage, onChanged }: { id: string; manage: boolean; onChanged: () => void }) {
  const { t } = useTranslation('wb');
  const q = useQuery({ queryKey: ['kb-doc', id], queryFn: () => api.get<Row>(`${D}/kb/documents/${id}`) });
  const d = q.data;
  if (!d) return null;
  const own = d.org_id !== 'PUBLIC' || manage;
  return (
    <>
      <PageHeader
        title={<span dir="auto">{String(d.title)}</span>}
        sub={
          <Space wrap>
            <StatusTag value={String(d.status)} />
            <span>{t(`kb.source.${d.source_type}`, String(d.source_type))}</span>
            <span>{t('kb.embedded', { done: d.embedded_chunks, total: d.chunks })}</span>
            {d.disabled_reason ? <Typography.Text type="secondary">{String(d.disabled_reason)}</Typography.Text> : null}
          </Space>
        }
        extra={
          manage && own && (
            d.status === 'ACTIVE' ? (
              <ActionButton
                label={t('kb.disable')}
                button={{ danger: true }}
                reason="optional"
                onSubmit={(v, key) => api.post(`${D}/kb/documents/${id}/disable`, { reason: v.reason, expected_version: d.version }, { idempotencyKey: key })}
                onDone={() => { void q.refetch(); onChanged(); }}
              />
            ) : (
              <ActionButton
                label={t('kb.enable')}
                reason="none"
                direct
                onSubmit={(_v, key) => api.post(`${D}/kb/documents/${id}/enable`, { expected_version: d.version }, { idempotencyKey: key })}
                onDone={() => { void q.refetch(); onChanged(); }}
              />
            )
          )
        }
      />
      {((d.items as Row[]) ?? []).map((c) => (
        <Card key={String(c.chunk_id)} size="small" style={{ marginBottom: 8 }} title={c.heading ? <span dir="auto">{String(c.heading)}</span> : undefined}>
          <Typography.Paragraph dir="auto" style={{ whiteSpace: 'pre-wrap', marginBottom: 0 }}>{String(c.text)}</Typography.Paragraph>
        </Card>
      ))}
    </>
  );
}
