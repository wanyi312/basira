import { ClassificationTag, DateTime, StatusTag, useUrlParam } from '@basira/ui';
import { useInfiniteQuery } from '@tanstack/react-query';
import { Button, Empty, Input, Select, Space, Spin, Typography } from 'antd';
import { useEffect, useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';
import { type AnalysisKind, type AssetPage, formatOf, IN_PROGRESS, timecode } from './model';

export const ASSET_STATUSES = ['STORED', 'PROCESSING', 'PROCESSED', 'FAILED', 'ARCHIVED'];

/** 素材列表查询（文档、音频）。处理中的素材存在时每 10 秒刷新。 */
export function useAssetList(kind: AnalysisKind, f: { q?: string; status?: string; classification?: string; language?: string }, limit = 50) {
  return useInfiniteQuery({
    queryKey: ['analysis-list', kind, f],
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam }) =>
      biz.get<AssetPage>('/assets', {
        source_type: kind, q: f.q, status: f.status, classification: f.classification, language: f.language, before: pageParam, limit,
      }),
    getNextPageParam: (p) => (p.has_more ? p.next_before ?? undefined : undefined),
    refetchInterval: (q) => (q.state.data?.pages.some((p) => p.items.some((a) => IN_PROGRESS.includes(a.status))) ? 10_000 : false),
  });
}

/** 研判工作台左栏：本类素材的列表，可搜索、按状态筛选。 */
export function AssetList({ kind, selected, onSelect, onDefault, header }: {
  kind: AnalysisKind;
  selected?: string;
  onSelect: (id: string) => void;
  /** 未选中任何素材时，列表加载完成后以第一条调用（用于默认打开第一条）。 */
  onDefault?: (id: string) => void;
  header?: React.ReactNode;
}) {
  const { t } = useTranslation('wb');
  const [q, setQ] = useUrlParam('lq');
  const [status, setStatus] = useUrlParam('ls');
  const list = useAssetList(kind, { q, status });
  const items = useMemo(() => (list.data?.pages ?? []).flatMap((p) => p.items), [list.data]);
  const first = items[0]?.id;
  useEffect(() => {
    if (!selected && first && onDefault) onDefault(first);
  }, [selected, first, onDefault]);
  return (
    <div className="basira-wb-left">
      {header}
      <Space direction="vertical" style={{ width: '100%', marginBlockEnd: 8 }} size={6}>
        <Input.Search allowClear size="small" aria-label={t('analysis.searchFiles')} placeholder={t('analysis.searchFiles')}
          defaultValue={q} onSearch={(v) => setQ(v.trim() || undefined)} />
        <Select allowClear size="small" aria-label={t('common:field.status')} placeholder={t('analysis.allStatuses')} value={status} onChange={setStatus}
          style={{ width: '100%' }} options={ASSET_STATUSES.map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />
      </Space>
      {list.isLoading ? (
        <Spin />
      ) : items.length === 0 ? (
        <Empty description={t(`analysis.${kind}.empty`)} image={Empty.PRESENTED_IMAGE_SIMPLE} />
      ) : (
        <ul className="basira-file-list" aria-label={t(`analysis.${kind}.list`)}>
          {items.map((a) => (
            <li key={a.id}>
              <button type="button" className="basira-file-row" aria-current={a.id === selected ? 'true' : undefined} onClick={() => onSelect(a.id)}>
                <span className="basira-file-name" dir="auto">{a.title || a.id}</span>
                <span className="basira-file-meta">
                  <StatusTag value={a.status} />
                  <ClassificationTag value={a.classification ?? undefined} />
                  <span>{formatOf(a.mime_type)}</span>
                  {kind === 'audio' && a.duration_ms ? <span dir="ltr">{timecode(a.duration_ms)}</span> : null}
                </span>
                <Typography.Text type="secondary" style={{ fontSize: 12 }}><DateTime value={a.ingested_at ?? a.captured_at} /></Typography.Text>
              </button>
            </li>
          ))}
        </ul>
      )}
      {list.hasNextPage && (
        <Button block size="small" onClick={() => void list.fetchNextPage()} loading={list.isFetchingNextPage}>{t('news.more')}</Button>
      )}
    </div>
  );
}
