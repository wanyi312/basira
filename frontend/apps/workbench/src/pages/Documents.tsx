import { api, CLASSIFICATIONS } from '@basira/api';
import { Can, usePerm } from '@basira/auth';
import { formatBytes } from '@basira/i18n';
import { ActionButton, ClassificationTag, DateTime, PageHeader, StatusTag, useFormat, useUrlParam } from '@basira/ui';
import { App, Button, Card, Col, Drawer, Input, Row, Select, Space, Statistic, Table, Typography } from 'antd';
import { CloudUploadOutlined, ReloadOutlined } from '@ant-design/icons';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';
import { ASSET_STATUSES, useAssetList } from '../analysis/AssetList';
import { type AssetRow, formatOf, languageName, phaseOf, reasonKey, SOURCE_LANGUAGES } from '../analysis/model';
import { Uploader } from '../analysis/Uploader';
import { biz } from '../biz';

type Outcome = { ok: number; failed: number };

/** 逐个提交（每个素材单独的幂等键），一个失败不影响其他。 */
async function each(ids: string[], run: (id: string, i: number) => Promise<unknown>): Promise<Outcome> {
  let ok = 0;
  for (let i = 0; i < ids.length; i++) {
    try {
      await run(ids[i], i);
      ok++;
    } catch {
      // 失败的计数，汇总提示
    }
  }
  return { ok, failed: ids.length - ok };
}

/**
 * 文档情报中心 · 文件管理中心（与演示系统一致）：上传文档，按状态、密级、语种筛选，查看处理进度，进入研判工作台。
 * 文档在上传后自动进入处理流水线（文字提取、翻译、实体和关系抽取），结果进入本组织图谱的候选层。
 * 外部数据源（连接器）由系统管理员在管理台“信源”中配置，这里不重复提供。
 */
export default function Documents() {
  const { t } = useTranslation('wb');
  const f = useFormat();
  const nav = useNavigate();
  const { message } = App.useApp();
  const [q, setQ] = useUrlParam('q');
  const [status, setStatus] = useUrlParam('status');
  const [classification, setClassification] = useUrlParam('classification');
  const [language, setLanguage] = useUrlParam('language');
  const [uploading, setUploading] = useState(false);
  const [selected, setSelected] = useState<string[]>([]);
  const done = (r: Outcome, key: string) => {
    void (r.failed ? message.warning : message.success)(t(key, { ok: r.ok, failed: r.failed }));
    setSelected([]);
    void list.refetch();
  };
  const canUpload = usePerm('source.asset:upload');
  const list = useAssetList('document', { q, status, classification, language }, 100);
  const items = useMemo(() => (list.data?.pages ?? []).flatMap((p) => p.items), [list.data]);
  const counts = useMemo(() => {
    const c = { queued: 0, processing: 0, done: 0, failed: 0 } as Record<string, number>;
    items.forEach((a) => (c[phaseOf(a.status)] = (c[phaseOf(a.status)] ?? 0) + 1));
    return c;
  }, [items]);
  const day = Date.now() - 86_400_000;
  const recent = items.filter((a) => Date.parse(a.ingested_at ?? a.captured_at) > day).length;

  return (
    <>
      <PageHeader
        title={t('analysis.document.title')}
        extra={
          <Space wrap>
            <Typography.Text type="secondary">{t('analysis.document.subtitle')}</Typography.Text>
            {canUpload && <Button type="primary" icon={<CloudUploadOutlined />} onClick={() => setUploading(true)}>{t('analysis.document.upload')}</Button>}
          </Space>
        }
      />
      <Row gutter={[12, 12]} style={{ marginBlockEnd: 12 }}>
        {(['queued', 'processing', 'done', 'failed'] as const).map((k) => (
          <Col xs={12} md={6} lg={4} key={k}>
            <Card size="small"><Statistic title={t(`analysis.phase.${k}`)} value={counts[k] ?? 0} loading={list.isLoading} /></Card>
          </Col>
        ))}
        <Col xs={12} md={6} lg={4}>
          <Card size="small"><Statistic title={t('analysis.document.last24h')} value={recent} loading={list.isLoading} /></Card>
        </Col>
      </Row>
      <Space wrap style={{ marginBlockEnd: 12 }}>
        <Input.Search allowClear aria-label={t('analysis.searchFiles')} placeholder={t('analysis.searchFiles')} defaultValue={q}
          onSearch={(v) => setQ(v.trim() || undefined)} style={{ width: 260 }} />
        <Select allowClear aria-label={t('common:field.status')} placeholder={t('common:field.status')} style={{ width: 140 }} value={status} onChange={setStatus}
          options={ASSET_STATUSES.map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />
        <Select allowClear aria-label={t('common:field.classification')} placeholder={t('common:field.classification')} style={{ width: 150 }}
          value={classification} onChange={setClassification} options={CLASSIFICATIONS.map((c) => ({ value: c, label: <ClassificationTag value={c} /> }))} />
        <Select allowClear aria-label={t('search.language')} placeholder={t('search.language')} style={{ width: 140 }} value={language} onChange={setLanguage}
          options={SOURCE_LANGUAGES.map((l) => ({ value: l, label: languageName(l, f.lang) }))} />
        <Button icon={<ReloadOutlined />} onClick={() => void list.refetch()} aria-label={t('news.refresh')} />
        {selected.length > 0 && (
          <>
            <Typography.Text>{t('analysis.selected', { count: selected.length })}</Typography.Text>
            <Button onClick={() => nav(`/documents/${selected[0]}`)}>{t('analysis.document.review')}</Button>
            <Can perm="biz.asset:archive" write>
              {status === 'ARCHIVED' ? (
                <ActionButton label={t('analysis.restore')} reason="none" description={t('analysis.restoreMany', { count: selected.length })}
                  onSubmit={(_, k) => each(selected, (id, i) => biz.post(`/assets/${id}:restore`, {}, `${k}-${i}`))}
                  onDone={(r) => done(r as Outcome, 'analysis.restoreDone')} />
              ) : (
                <ActionButton label={t('analysis.archive')} button={{ danger: true }} reason="required"
                  description={t('analysis.archiveMany', { count: selected.length })}
                  onSubmit={(v, k) => each(selected, (id, i) => biz.post(`/assets/${id}:archive`, { reason: v.reason }, `${k}-${i}`))}
                  onDone={(r) => done(r as Outcome, 'analysis.archiveDone')} />
              )}
            </Can>
            <Can perm="me.job:reprocess" write>
              <ActionButton label={t('analysis.reprocess')} reason="none" description={t('analysis.reprocessMany', { count: selected.length })}
                onSubmit={() => api.post<{ jobs: string[]; skipped: unknown[] }>('/api/model/jobs:reprocess', { asset_ids: selected })}
                onDone={(r) => {
                  const res = r as { jobs: string[]; skipped: unknown[] };
                  void message.success(t('analysis.reprocessDone', { jobs: res.jobs.length, skipped: res.skipped.length }));
                  setSelected([]);
                  void list.refetch();
                }} />
            </Can>
          </>
        )}
      </Space>
      <Table<AssetRow>
        rowKey="id"
        loading={list.isLoading}
        dataSource={items}
        pagination={false}
        rowSelection={{ selectedRowKeys: selected, onChange: (k) => setSelected(k as string[]) }}
        onRow={(a) => ({ onDoubleClick: () => nav(`/documents/${a.id}`) })}
        locale={{ emptyText: q || status || classification || language ? t('analysis.noMatch') : t('analysis.document.empty') }}
        columns={[
          {
            title: t('analysis.document.file'),
            render: (_, a) => (
              <Space direction="vertical" size={0}>
                <Typography.Link onClick={() => nav(`/documents/${a.id}`)}><span dir="auto">{a.title || a.id}</span></Typography.Link>
                {a.description && <Typography.Text type="secondary" ellipsis style={{ maxWidth: 420 }} dir="auto">{a.description}</Typography.Text>}
              </Space>
            ),
          },
          { title: t('common:field.type'), width: 80, render: (_, a) => formatOf(a.mime_type) },
          { title: t('search.language'), width: 110, render: (_, a) => languageName(a.language, f.lang) || '—' },
          { title: t('common:field.classification'), width: 120, render: (_, a) => <ClassificationTag value={a.classification ?? undefined} /> },
          {
            title: t('common:field.status'),
            width: 170,
            render: (_, a) => (
              <Space direction="vertical" size={0}>
                <StatusTag value={a.status} />
                {a.status === 'FAILED' && a.status_reason && <Typography.Text type="danger" style={{ fontSize: 12 }}>{t(reasonKey(a.status_reason).key, { code: a.status_reason })}</Typography.Text>}
              </Space>
            ),
          },
          { title: t('upload.size'), width: 100, render: (_, a) => (a.size_bytes ? formatBytes(a.size_bytes) : '—') },
          { title: t('asset.ingested'), width: 170, render: (_, a) => <DateTime value={a.ingested_at ?? a.captured_at} /> },
          { title: '', width: 90, render: (_, a) => <Button size="small" onClick={() => nav(`/documents/${a.id}`)}>{t('analysis.document.review')}</Button> },
        ]}
      />
      {list.hasNextPage && (
        <div style={{ textAlign: 'center', marginBlockStart: 12 }}>
          <Button onClick={() => void list.fetchNextPage()} loading={list.isFetchingNextPage}>{t('news.more')}</Button>
        </div>
      )}
      <Typography.Paragraph type="secondary" style={{ marginBlockStart: 16 }}>{t('analysis.document.connectors')}</Typography.Paragraph>
      <Drawer open={uploading} onClose={() => setUploading(false)} title={t('analysis.document.upload')} width={560} destroyOnClose>
        <Uploader kind="document" onUploaded={() => void list.refetch()} />
      </Drawer>
    </>
  );
}
