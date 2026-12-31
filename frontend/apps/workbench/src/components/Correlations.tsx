import { DateTime, StatusTag, useErrorMessage, useFormat } from '@basira/ui';
import { useOntology } from '@basira/ontology';
import { useMutation } from '@tanstack/react-query';
import { Button, Card, Empty, Space, Tag, Typography } from 'antd';
import { ApartmentOutlined, NodeIndexOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';
import { biz } from '../biz';
import { Can } from '@basira/auth';
import { newSessionLink } from '../fusion';

/** 情报关联推荐（doc/情报关联推荐设计.md）。 */
export interface CorrelationGroup {
  id: string;
  confidence: number;
  dimensions: ('entity' | 'relation' | 'time' | 'cross_source')[];
  span_hours: number;
  assets: { id: string; title: string | null; source_type: string; captured_at: string; org_id: string }[];
  shared_entities: { id: string; label: string; type: string | null; count: number }[];
  shared_relations: { id: string; type: string; source_label: string; target_label: string; count: number }[];
}

export interface CorrelationResult {
  analyzed: number;
  from?: string;
  /** 最近的情报超过上限（300 条）时只分析了最近的部分：实际覆盖的起始时间 */
  truncated?: boolean;
  covered_from?: string;
  groups: CorrelationGroup[];
}

/** 最近多少小时（不指定素材时）。 */
export const CORRELATION_HOURS = 72;

/** 在图谱中查看：以本组的共同实体为种子；没有共同实体时用共同关系。 */
export function graphLink(g: CorrelationGroup): string | null {
  if (g.shared_entities.length) return `/graph?entity=${g.shared_entities.map((e) => encodeURIComponent(e.id)).join(',')}`;
  if (g.shared_relations.length) return `/graph?relation=${encodeURIComponent(g.shared_relations[0].id)}`;
  return null;
}

/**
 * 情报库的“关联推荐”卡片：分析最近 72 小时的情报，或当前检索结果（最多 50 条）。
 * 每组列出依据（共同实体、共同关系、时间、跨来源），可在图谱中查看。
 */
export function CorrelationPanel({ resultIds }: { resultIds: string[] }) {
  const { t } = useTranslation('wb');
  const err = useErrorMessage();
  const nav = useNavigate();
  const o = useOntology();
  const f = useFormat();
  const m = useMutation({
    mutationFn: (ids: string[] | null) =>
      biz.post<CorrelationResult>('/assets/correlations', ids ? { asset_ids: ids.slice(0, 50) } : { hours: CORRELATION_HOURS }),
    onError: err,
  });
  const r = m.data;
  const scope = m.variables ? t('correlation.scopeResults', { count: Math.min(m.variables.length, 50) }) : t('correlation.scopeRecent', { hours: CORRELATION_HOURS });

  return (
    <Card size="small" style={{ marginBlockStart: 16 }}
      title={<Space><NodeIndexOutlined />{t('correlation.title')}</Space>}
      extra={
        <Space wrap>
          <Button onClick={() => m.mutate(null)} loading={m.isPending && m.variables === null}>
            {t('correlation.analyzeRecent', { hours: CORRELATION_HOURS })}
          </Button>
          <Button onClick={() => m.mutate(resultIds)} disabled={resultIds.length < 2} loading={m.isPending && m.variables !== null}>
            {t('correlation.analyzeResults')}
          </Button>
        </Space>
      }
    >
      {!r ? (
        <Typography.Text type="secondary">{t('correlation.hint')}</Typography.Text>
      ) : (
        <>
          <Typography.Paragraph type="secondary" style={{ marginBlockEnd: 12 }}>
            {t('correlation.summary', { scope, analyzed: r.analyzed, groups: r.groups.length })}
            {r.truncated && r.covered_from && <> {t('correlation.truncated')} <DateTime value={r.covered_from} /></>}
          </Typography.Paragraph>
          {r.groups.length === 0 ? (
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('correlation.none')} />
          ) : (
            <div className="basira-cor-groups">
              {r.groups.map((g) => {
                const link = graphLink(g);
                return (
                  <section key={g.id} className="basira-cor-group" aria-label={t('correlation.groupLabel', { confidence: g.confidence })}>
                    <Space size={4} wrap style={{ marginBlockEnd: 8 }}>
                      <Tag color={g.confidence >= 75 ? 'red' : g.confidence >= 60 ? 'orange' : 'blue'}>
                        {t('correlation.confidence', { value: g.confidence })}
                      </Tag>
                      {g.dimensions.map((d) => <Tag key={d} bordered={false}>{t(`correlation.dim.${d}`)}</Tag>)}
                      <Typography.Text type="secondary">{t('correlation.span', { hours: g.span_hours })}</Typography.Text>
                    </Space>
                    <ul className="basira-cor-assets">
                      {g.assets.map((a) => (
                        <li key={a.id}>
                          <Link to={`/assets/${a.id}`}><span dir="auto">{a.title || a.id}</span></Link>
                          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                            {' '}{a.source_type} · <DateTime value={a.captured_at} />
                          </Typography.Text>
                          {a.org_id === 'PUBLIC' && <> <StatusTag value="PUBLIC" color="purple" /></>}
                        </li>
                      ))}
                    </ul>
                    {g.shared_entities.length > 0 && (
                      <div className="basira-cor-row">
                        <Typography.Text type="secondary">{t('correlation.sharedEntities')}</Typography.Text>
                        {g.shared_entities.map((e) => (
                          <Link key={e.id} to={`/entities/${e.id}`} className="basira-chip">
                            <bdi>{e.label}</bdi>{e.count > 2 ? ` ×${e.count}` : ''}
                          </Link>
                        ))}
                      </div>
                    )}
                    {g.shared_relations.length > 0 && (
                      <div className="basira-cor-row">
                        <Typography.Text type="secondary">{t('correlation.sharedRelations')}</Typography.Text>
                        {g.shared_relations.map((x) => (
                          <Link key={x.id} to={`/graph?relation=${encodeURIComponent(x.id)}`} className="basira-chip">
                            <bdi>{x.source_label}</bdi> → {o?.relationName(x.type, f.lang) ?? x.type} → <bdi>{x.target_label}</bdi>
                          </Link>
                        ))}
                      </div>
                    )}
                    <Space style={{ marginBlockStart: 8 }}>
                      {link && (
                        <Button size="small" icon={<ApartmentOutlined />} onClick={() => nav(link)}>
                          {t('correlation.openGraph')}
                        </Button>
                      )}
                      <Can perm="biz.fusion-session:edit" write>
                        <Button size="small" onClick={() => nav(newSessionLink({ asset: g.assets.map((a) => a.id).slice(0, 20) }))}>
                          {t('fusionWb.openIn')}
                        </Button>
                      </Can>
                    </Space>
                  </section>
                );
              })}
            </div>
          )}
        </>
      )}
    </Card>
  );
}
