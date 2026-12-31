import { ApiError, type Row } from '@basira/api';
import { ClassificationTag, DateTime, PageHeader, StatusTag, useErrorMessage } from '@basira/ui';
import { useMutation } from '@tanstack/react-query';
import { Alert, Button, Card, DatePicker, Form, Input, Segmented, Select, Space, Table, Typography } from 'antd';
import type { Dayjs } from 'dayjs';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';
import { useState } from 'react';
import { newSessionLink } from '../fusion';
import { Can } from '@basira/auth';
import { biz, itemsOf } from '../biz';
import { ExternalSearch } from '../components/ExternalSearch';
import { CorrelationPanel } from '../components/Correlations';
import { translationFor, useUiLang } from '../translation';

const SOURCE_TYPES = ['news', 'social', 'ais', 'adsb', 'audio', 'video', 'document', 'image', 'upload', 'search'];

type Mode = 'keyword' | 'semantic' | 'hybrid';
const MODES: Mode[] = ['hybrid', 'semantic', 'keyword'];
/** 向量模型不可用时数据服务返回的错误码：自动改用关键词检索。 */
const SEMANTIC_UNAVAILABLE = 'DATA-UNAVAIL-0003';

interface Filters {
  mode?: Mode;
  q?: string;
  source_types?: string[];
  language?: string;
  range?: [Dayjs, Dayjs];
}

/**
 * 检索（6.1）。三种方式：关键词（标题和文本的子串匹配）、语义（按向量相似度，跨语言）、混合（两组结果按 RRF 融合）。
 * 语义检索不可用（未配置向量模型）时自动改用关键词检索并提示。
 */
export default function Search() {
  const { t } = useTranslation('wb');
  const uiLang = useUiLang();
  const err = useErrorMessage();
  const [form] = Form.useForm<Filters>();
  const nav = useNavigate();
  const [picked, setPicked] = useState<string[]>([]);
  const mode = Form.useWatch('mode', form) ?? 'hybrid';
  const m = useMutation({
    mutationFn: async (f: Filters): Promise<{ data: unknown; mode: Mode; fellBack: boolean }> => {
      const want = f.mode ?? 'hybrid';
      const send = (md: Mode) =>
        biz.post<unknown>('/search', {
          q: f.q?.trim() || undefined,
          mode: md,
          source_types: f.source_types?.length ? f.source_types : undefined,
          language: f.language || undefined,
          from: f.range?.[0]?.toISOString(),
          to: f.range?.[1]?.toISOString(),
          limit: 50,
        });
      try {
        return { data: await send(want), mode: want, fellBack: false };
      } catch (e) {
        if (want !== 'keyword' && e instanceof ApiError && e.code === SEMANTIC_UNAVAILABLE) {
          return { data: await send('keyword'), mode: 'keyword', fellBack: true };
        }
        throw e;
      }
    },
    onError: err,
  });
  const rows = itemsOf<Row>(m.data?.data);
  const used = m.data?.mode;
  const q = (m.variables?.q ?? '').trim();

  const highlight = (text: string) => {
    // 语义检索按意思匹配，命中的文本里不一定有查询词，不做高亮
    if (!q || used === 'semantic') return text;
    const i = text.toLowerCase().indexOf(q.toLowerCase());
    if (i < 0) return text;
    return (
      <>
        {text.slice(0, i)}
        <mark>{text.slice(i, i + q.length)}</mark>
        {text.slice(i + q.length)}
      </>
    );
  };

  return (
    <>
      <PageHeader title={t('search.title')} sub={t(`search.modeHint.${mode}`)} />
      <Card size="small">
        <Form<Filters> form={form} layout="inline" initialValues={{ mode: 'hybrid' }} onFinish={(f) => m.mutate(f)}>
          <Form.Item name="mode">
            <Segmented<Mode> aria-label={t('search.mode')} options={MODES.map((v) => ({ value: v, label: t(`search.modes.${v}`) }))} />
          </Form.Item>
          <Form.Item name="q" rules={[{ required: true, whitespace: true, min: 2, message: t('search.qRequired') }]}>
            <Input.Search placeholder={t('search.placeholder')} allowClear style={{ width: 320 }} dir="auto" enterButton onSearch={() => form.submit()} aria-label={t('search.placeholder')} />
          </Form.Item>
          <Form.Item name="source_types">
            <Select mode="multiple" aria-label={t('search.sourceType')} placeholder={t('search.sourceType')} style={{ minWidth: 180 }} options={SOURCE_TYPES.map((s) => ({ value: s, label: s }))} />
          </Form.Item>
          <Form.Item name="language">
            <Select allowClear aria-label={t('search.language')} placeholder={t('search.language')} style={{ width: 120 }} options={['zh', 'en', 'ar', 'ru'].map((s) => ({ value: s, label: s }))} />
          </Form.Item>
          <Form.Item name="range">
            <DatePicker.RangePicker showTime aria-label={t('search.timeRange')} />
          </Form.Item>
          <Button type="primary" htmlType="submit" loading={m.isPending}>
            {t('search.submit')}
          </Button>
        </Form>
      </Card>
      <CorrelationPanel resultIds={[...new Set(rows.map((r) => String(r.asset_id ?? r.id)))]} />
      {m.data?.fellBack && (
        <Alert style={{ marginBlockStart: 16 }} type="info" showIcon message={t('search.fellBack')} />
      )}
      {rows.length > 0 && (
        <Can perm="biz.fusion-session:edit" write>
          <Space style={{ marginBlockStart: 16 }}>
            <Button disabled={picked.length === 0 || picked.length > 20} onClick={() => nav(newSessionLink({ asset: picked }))}>
              {t('fusionWb.sendAssets', { count: picked.length })}
            </Button>
            <Typography.Text type="secondary">{t('fusionWb.sendAssetsHint')}</Typography.Text>
          </Space>
        </Can>
      )}
      <Table<Row>
        style={{ marginBlockStart: 16 }}
        rowKey={(r) => String(r.asset_id ?? r.id)}
        rowSelection={{ selectedRowKeys: picked, onChange: (keys) => setPicked(keys.map(String)) }}
        loading={m.isPending}
        dataSource={rows}
        columns={[
          {
            title: t('search.titleCol'),
            // 原文标题 → 译文标题（原文语种与界面语言不同时）→ 原文摘要
            render: (_, r) => {
              const titleTr = translationFor({ translations: r.title_translations as Record<string, string> | null }, uiLang,
                r.language as string | null);
              return (
                <Space direction="vertical" size={0}>
                  <Link to={`/assets/${String(r.asset_id ?? r.id)}`}>
                    <span dir="auto" lang={(r.language as string) ?? undefined}>{highlight(String(r.title ?? r.asset_id))}</span>
                  </Link>
                  {titleTr && (
                    <span className="basira-tr-title" dir="auto" lang={uiLang}>{highlight(titleTr)}</span>
                  )}
                  {typeof r.snippet === 'string' && (
                    <Typography.Text type="secondary" dir="auto" lang={(r.language as string) ?? undefined}>
                      {highlight(r.snippet)}
                    </Typography.Text>
                  )}
                </Space>
              );
            },
          },
          ...(used === 'semantic'
            ? [{ title: t('search.relevance'), width: 90, render: (_: unknown, r: Row) => (typeof r.score === 'number' ? `${Math.round(r.score * 100)}%` : null) }]
            : []),
          { title: t('search.sourceType'), dataIndex: 'source_type', width: 110 },
          { title: t('search.language'), dataIndex: 'language', width: 80 },
          { title: t('common:field.classification'), width: 120, render: (_, r) => <ClassificationTag value={r.classification as string} /> },
          { title: t('search.captured'), width: 170, render: (_, r) => <DateTime value={r.captured_at as string} /> },
          { title: t('common:field.org'), width: 100, render: (_, r) => (r.org_id === 'PUBLIC' ? <StatusTag value="PUBLIC" color="purple" /> : null) },
        ]}
      />
      <Can perm="source.search:execute">
        <ExternalSearch />
      </Can>
    </>
  );
}
