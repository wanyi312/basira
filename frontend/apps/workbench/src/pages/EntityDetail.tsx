import { type Entity, type Row, type Subgraph } from '@basira/api';
import { Can } from '@basira/auth';
import { useOntology } from '@basira/ontology';
import { ActionButton, DateTime, JsonView, PageHeader, TierTag, useFormat } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { Alert, App, Button, Card, Col, Descriptions, Row as AntRow, Space, Table, Tabs, Tag, Timeline, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router';
import { biz, itemsOf } from '../biz';
import { ReportIssueButton } from '../components/GraphSide';
import { newSessionLink } from '../fusion';
import { PropertySources } from '../components/PropertySources';
import { GeoCard } from '../components/GeoCard';
import { DemoteButton } from '../components/DemoteButton';
import { MergeEntitiesButton } from '../components/MergeEntities';
import { SnippetCheck } from '../components/SnippetCheck';

/** 实体详情（6.1）：属性按本体分组、强识别码突出；关系；时间线；版本历史。 */
export default function EntityDetail() {
  const { id = '' } = useParams();
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const nav = useNavigate();
  const e = useQuery({ queryKey: ['entity', id], queryFn: () => biz.get<Entity>(`/graph/entities/${id}`) });
  const sub = useQuery({ queryKey: ['entity', id, 'sub'], queryFn: () => biz.post<Subgraph>('/graph/subgraph', { seed_ids: [id], depth: 1 }) });
  const versions = useQuery({ queryKey: ['entity', id, 'versions'], queryFn: () => biz.get<unknown>(`/graph/entities/${id}/versions`) });
  const timeline = useQuery({ queryKey: ['entity', id, 'timeline'], queryFn: () => biz.get<Row[]>('/graph/timeline', { entity_id: id }) });
  // 合并记录（评审 Z11）：本组织实体才有；公共实体的拆分在管理台
  const own = !!e.data && e.data.org_id !== 'PUBLIC';
  const merges = useQuery({ queryKey: ['entity', id, 'merges'], enabled: own, queryFn: () => biz.get<Row[]>(`/graph/entities/${id}/merges`) });
  const [tab, setTab] = useState('rel');

  if (e.isError) return <Alert type="error" message={t('common:loadFailed')} />;
  const ent = e.data;
  const strong = ent ? (o?.strongIdentifiers(ent.type) ?? new Set<string>()) : new Set<string>();
  const nodes = new Map((sub.data?.nodes ?? []).map((n) => [n.id, n]));

  return (
    <>
      <PageHeader
        title={<span dir="auto">{ent?.label ?? id}</span>}
        sub={ent && (o?.ancestors(ent.type).map((c) => o.typeName(c, f.lang)).join(' ‹ ') ?? ent.type)}
        extra={
          ent && (
            <>
              <TierTag tier={ent.tier} orgId={ent.org_id} curated={ent.curated} />
              {ent.tier === 'TRUSTED' && <DemoteButton type="entities" id={ent.id} version={ent.version} onDone={() => void e.refetch()} />}
              <Button onClick={() => nav(`/graph?entity=${id}`)}>{t('entity.openGraph')}</Button>
              <Can perm="biz.fusion-session:edit" write>
                <Button onClick={() => nav(newSessionLink({ entity: [id], title: ent.label }))}>{t('fusionWb.openIn')}</Button>
              </Can>
              {ent.org_id !== 'PUBLIC' && (
                <Can perm="biz.assessment:edit" write>
                  <Button onClick={() => nav(`/assessments?basis=entity:${id}:${ent.version}`)}>{t('graph.writeAssessment')}</Button>
                </Can>
              )}
              {ent.org_id !== 'PUBLIC' && !ent.merged_into && (
                <Can perm="biz.merge:submit" write>
                  <MergeEntitiesButton entity={ent} />
                </Can>
              )}
              {ent.org_id === 'PUBLIC' && <ReportIssueButton type="entity" id={id} name={ent.label} />}
            </>
          )
        }
      />
      {ent?.merged_into && <Alert type="info" showIcon message={<Link to={`/entities/${ent.merged_into}`}>{t('entity.mergedInto', { id: ent.merged_into })}</Link>} />}
      {ent?.public_entity_id && (
        <Alert type="info" showIcon message={<Link to={`/entities/${ent.public_entity_id}`}>{t('entity.linkedPublic')}</Link>} style={{ marginBlockStart: 8 }} />
      )}
      <AntRow gutter={16} style={{ marginBlockStart: 12 }}>
        <Col xs={24} lg={10}>
          <Card size="small" title={t('entity.identifiers')}>
            <Descriptions size="small" column={1} bordered>
              {Object.entries(ent?.identifiers ?? {}).map(([k, v]) => (
                <Descriptions.Item key={k} label={o?.propertyName(ent!.type, k, f.lang) ?? k}>
                  <bdi style={{ fontWeight: strong.has(k) ? 700 : undefined }}>{String(v)}</bdi>
                  {strong.has(k) && <Tag color="blue" style={{ marginInlineStart: 6 }}>{t('entity.strong')}</Tag>}
                </Descriptions.Item>
              ))}
              {(ent?.aliases ?? []).length > 0 && (
                <Descriptions.Item label={t('entity.aliases')}>
                  <span dir="auto">{ent!.aliases!.join('，')}</span>
                </Descriptions.Item>
              )}
            </Descriptions>
          </Card>
          <Card size="small" title={t('entity.properties')} style={{ marginBlockStart: 12 }}>
            <Descriptions size="small" column={1} bordered>
              {Object.entries(ent?.properties ?? {}).map(([k, v]) => (
                <Descriptions.Item key={k} label={o?.propertyName(ent!.type, k, f.lang) ?? k}>
                  <span dir="auto">{o?.propertyValue(ent!.type, k, v, f.lang) ?? (typeof v === 'object' ? JSON.stringify(v) : String(v))}</span>
                  {(ent?.property_conflicts?.[k] ?? 0) > 1 && (
                    <Tag color="warning" style={{ marginInlineStart: 6, cursor: 'pointer' }} onClick={() => setTab('props')}>
                      {t('entity.props.conflict', { count: ent!.property_conflicts![k] })}
                    </Tag>
                  )}
                </Descriptions.Item>
              ))}
              <Descriptions.Item label={t('entity.firstSeen')}>
                <DateTime value={ent?.first_seen} />
              </Descriptions.Item>
              <Descriptions.Item label={t('graph.lastSeen')}>
                <DateTime value={ent?.last_seen} />
              </Descriptions.Item>
            </Descriptions>
          </Card>
          {ent && o?.ancestors(ent.type).includes('location') && <GeoCard entity={ent} onChanged={() => void e.refetch()} />}
        </Col>
        <Col xs={24} lg={14}>
          <Tabs
            activeKey={tab}
            onChange={setTab}
            items={[
              {
                key: 'rel',
                label: t('entity.relations'),
                children: (
                  <Table
                    size="small"
                    rowKey="id"
                    loading={sub.isLoading}
                    dataSource={sub.data?.edges ?? []}
                    columns={[
                      {
                        title: t('graph.subject'),
                        render: (_, r) => <Link to={`/entities/${r.source_entity_id}`}><span dir="auto">{nodes.get(r.source_entity_id)?.label ?? r.source_entity_id}</span></Link>,
                      },
                      { title: t('common:field.type'), render: (_, r) => o?.relationName(r.type, f.lang) ?? r.type },
                      {
                        title: t('graph.object'),
                        render: (_, r) => <Link to={`/entities/${r.target_entity_id}`}><span dir="auto">{nodes.get(r.target_entity_id)?.label ?? r.target_entity_id}</span></Link>,
                      },
                      { title: t('common:field.tier'), render: (_, r) => <TierTag tier={r.tier} orgId={r.org_id} curated={r.curated} /> },
                      { title: '', render: (_, r) => <Link to={`/graph?relation=${r.id}`}>{t('entity.trace')}</Link> },
                    ]}
                  />
                ),
              },
              {
                key: 'timeline',
                label: t('entity.timeline'),
                children: (
                  <div dir="ltr">
                    <Timeline
                      items={(timeline.data ?? []).map((x) => ({
                        children: (
                          <div dir="auto">
                            <DateTime value={x.at as string} /> {String(x.relation_type ?? x.type ?? '')} {String(x.snippet ?? x.text ?? '')}
                            <SnippetCheck verified={x.snippet_verified} />
                          </div>
                        ),
                      }))}
                    />
                  </div>
                ),
              },
              ...(ent
                ? [
                    {
                      key: 'props',
                      label: t('entity.props.tab'),
                      children: <PropertySources entity={ent} onChanged={() => void e.refetch()} />,
                    },
                  ]
                : []),
              ...(own && (merges.data ?? []).length > 0
                ? [
                    {
                      key: 'merges',
                      label: t('entity.merges.tab', { n: merges.data!.length }),
                      children: <Merges keep={ent!} rows={merges.data!} onDone={() => { void merges.refetch(); void e.refetch(); void sub.refetch(); }} />,
                    },
                  ]
                : []),
              {
                key: 'versions',
                label: t('entity.versions'),
                children: (
                  <Table<Row>
                    size="small"
                    rowKey={(r) => String(r.version)}
                    dataSource={itemsOf<Row>(versions.data)}
                    expandable={{ expandedRowRender: (r) => <JsonView value={r.diff ?? r} /> }}
                    columns={[
                      { title: t('common:field.version'), dataIndex: 'version', width: 80 },
                      { title: t('entity.changedAt'), render: (_, r) => <DateTime value={r.changed_at as string} /> },
                      { title: t('entity.changedBy'), render: (_, r) => <bdi>{String(r.changed_by ?? '')}</bdi> },
                      { title: t('common:action.reason'), render: (_, r) => <span dir="auto">{String(r.reason ?? '')}</span> },
                    ]}
                  />
                ),
              },
            ]}
          />
        </Col>
      </AntRow>
    </>
  );
}

/** 并入本实体的实体：逐条显示合并时并入的别名、识别码，合并之后新增的证据、关系数量；可以拆分（评审 Z11）。 */
function Merges({ keep, rows, onDone }: { keep: Entity; rows: Row[]; onDone: () => void }) {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const [left, setLeft] = useState<{ evidence: Row[]; relations: Row[] } | null>(null);
  return (
    <>
      {left && (left.evidence.length > 0 || left.relations.length > 0) && (
        <Alert
          type="warning"
          showIcon
          closable
          onClose={() => setLeft(null)}
          style={{ marginBlockEnd: 12 }}
          message={t('entity.merges.leftBehind', { e: left.evidence.length, r: left.relations.length })}
          description={
            <Space wrap>
              {left.relations.map((r) => (
                <Link key={String(r.id)} to={`/graph?relation=${String(r.id)}`}><bdi>{String(r.id)}</bdi></Link>
              ))}
              {left.evidence.map((x) => (
                <Link key={String(x.id)} to={`/assets/${String(x.asset_id)}`}><bdi>{String(x.asset_id)}</bdi></Link>
              ))}
            </Space>
          }
        />
      )}
      <Table<Row>
        size="small"
        rowKey={(r) => String(r.id)}
        dataSource={rows}
        columns={[
          {
            title: t('entity.merges.merged'),
            render: (_, r) => (
              <Link to={`/entities/${String(r.merged_id)}`}>
                <span dir="auto">{String(r.merged_label ?? r.merged_id)}</span>
              </Link>
            ),
          },
          { title: t('entity.merges.at'), render: (_, r) => <DateTime value={r.merged_at as string} /> },
          { title: t('common:action.reason'), render: (_, r) => <span dir="auto">{String(r.reason ?? '')}</span> },
          {
            title: t('entity.merges.brought'),
            render: (_, r) => (
              <Space size={4} wrap>
                {((r.aliases_added as string[] | undefined) ?? []).map((a) => <Tag key={a}><span dir="auto">{a}</span></Tag>)}
                {Object.entries((r.identifiers_added as Record<string, string> | undefined) ?? {}).map(([k, v]) => (
                  <Tag key={k} color="blue"><bdi>{k}: {v}</bdi></Tag>
                ))}
              </Space>
            ),
          },
          {
            title: t('entity.merges.after'),
            render: (_, r) => (
              <Typography.Text type={Number(r.evidence_after) + Number(r.relations_after) > 0 ? 'warning' : 'secondary'}>
                {t('entity.merges.afterCount', { e: Number(r.evidence_after ?? 0), r: Number(r.relations_after ?? 0) })}
              </Typography.Text>
            ),
          },
          {
            title: '',
            render: (_, r) => (
              <Can perm="biz.merge:submit" write>
                <ActionButton
                  label={t('entity.merges.split')}
                  reason="required"
                  button={{ size: 'small', danger: true }}
                  description={
                    (keep.tier === 'TRUSTED' ? t('entity.merges.splitTrusted') + ' ' : '') +
                    t('entity.merges.splitDesc', { e: Number(r.evidence_after ?? 0), r: Number(r.relations_after ?? 0) })
                  }
                  onSubmit={(v, key) =>
                    biz.post<Row>(`/graph/entities/${keep.id}:split`, { merged_id: r.merged_id, expected_version: keep.version, reason: v.reason }, key)
                  }
                  onDone={(res) => {
                    const out = res as Row;
                    if (out.status === 'PENDING_APPROVAL') {
                      void message.success(t('common:submittedForApproval'));
                    } else {
                      void message.success(t('entity.merges.done'));
                      setLeft((out.left_behind as { evidence: Row[]; relations: Row[] } | undefined) ?? null);
                    }
                    onDone();
                  }}
                />
              </Can>
            ),
          },
        ]}
      />
    </>
  );
}
