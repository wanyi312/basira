import { type Entity, type Row } from '@basira/api';
import { useOntology } from '@basira/ontology';
import { ActionButton, DateTime, OpenButton, PageHeader, StatusTag, TierTag, useFormat, useUrlParam } from '@basira/ui';
import { useQueries, useQuery } from '@tanstack/react-query';
import { Alert, App, Card, Checkbox, Col, Descriptions, Drawer, Form, List, Radio, Row as AntRow, Segmented, Space, Table, Tag, Typography } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router';
import { biz } from '../biz';

interface Suggestion {
  id: string;
  kind: 'MERGE' | 'PUBLIC_LINK';
  entity_id: string;
  candidate_ids: string[];
  reason: Row;
  status: string;
  asset_id?: string;
  created_at: string;
  version: number;
}

/** 识别码冲突（评审 Z10）：候选实体 → 类型 → [提及中的值, 实体的值]。 */
type Conflicts = Record<string, Record<string, [string, string]>>;
const conflictsOf = (s: Suggestion) => (s.reason?.identifier_conflicts as Conflicts | undefined) ?? {};
/** 同名歧义（评审 Z47）：本组织多个同名候选，系统无法判断是哪一个；后续同名提及都挂在待消歧实体上，等审核员处理。 */
const isManual = (s: Suggestion) => s.reason?.manual === true;
const isAlias = (s: Suggestion) => s.reason?.alias_statement != null;
/** 可能同一目标（实体手工合并设计第 10 节）：属性相同或关系高度重合。 */
const similarOf = (s: Suggestion) => (s.reason?.similar as Row[] | undefined) ?? [];
const isAmbiguous = (s: Suggestion) =>
  s.kind === 'MERGE' && !isManual(s) && !isAlias(s) && similarOf(s).length === 0 && Object.keys(conflictsOf(s)).length === 0;

/** 待消歧实体上挂着的素材（实体证据）：审核员据此判断这些提及指的是哪个候选。 */
function PendingMentions({ entityId }: { entityId: string }) {
  const { t } = useTranslation('wb');
  const q = useQuery({ queryKey: ['lineage', 'entity', entityId], queryFn: () => biz.get<Row>(`/lineage/entity/${entityId}`) });
  const evidence = ((q.data?.evidence as Row[]) ?? []).slice(0, 50);
  return (
    <Card size="small" style={{ marginBlockStart: 12 }} title={t('merge.ambiguous.mentions', { count: evidence.length })}>
      <Typography.Paragraph type="secondary" style={{ marginBlockEnd: 8 }}>{t('merge.ambiguous.hint')}</Typography.Paragraph>
      <List
        size="small"
        loading={q.isLoading}
        dataSource={evidence}
        renderItem={(e) => (
          <List.Item>
            <Space direction="vertical" size={0}>
              <span dir="auto">{String(e.snippet ?? '')}</span>
              <Space size={8}>
                {e.asset_id != null && <Link to={`/assets/${String(e.asset_id)}${e.segment_id ? `#seg-${String(e.segment_id)}` : ''}`}><bdi>{String(e.asset_id)}</bdi></Link>}
                <DateTime value={e.captured_at as string} />
              </Space>
            </Space>
          </List.Item>
        )}
      />
    </Card>
  );
}

function EntityCard({ e, conflict }: { e?: Entity; conflict?: Record<string, [string, string]> }) {
  const o = useOntology();
  const f = useFormat();
  if (!e) return <Card size="small" loading />;
  const props = { ...(e.identifiers ?? {}), ...(e.properties ?? {}) };
  return (
    <Card
      size="small"
      title={
        <Link to={`/entities/${e.id}`}>
          <span dir="auto">{e.label}</span>
        </Link>
      }
      extra={<TierTag tier={e.tier} orgId={e.org_id} curated={e.curated} />}
    >
      <Descriptions size="small" column={1}>
        <Descriptions.Item label="ID"><bdi>{e.id}</bdi></Descriptions.Item>
        <Descriptions.Item label={o?.typeName(e.type, f.lang) ?? e.type}>{(e.aliases ?? []).join('，')}</Descriptions.Item>
        {Object.entries(props).map(([k, v]) => (
          <Descriptions.Item key={k} label={o?.propertyName(e.type, k, f.lang) ?? k}>
            <bdi style={conflict?.[k] ? { color: 'var(--ant-color-error, #cf1322)', fontWeight: 700 } : undefined}>
              {o?.propertyValue(e.type, k, v, f.lang) ?? (typeof v === 'object' ? JSON.stringify(v) : String(v))}
            </bdi>
          </Descriptions.Item>
        ))}
        <Descriptions.Item label="last_seen"><DateTime value={e.last_seen} /></Descriptions.Item>
      </Descriptions>
    </Card>
  );
}

function Compare({ s, onDone }: { s: Suggestion; onDone: () => void }) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const { message } = App.useApp();
  const ids = [s.entity_id, ...s.candidate_ids];
  const ents = useQueries({ queries: ids.map((id) => ({ queryKey: ['entity', id], queryFn: () => biz.get<Entity>(`/graph/entities/${id}`) })) });
  const conflicts = conflictsOf(s);
  return (
    <>
      {Object.keys(conflicts).length > 0 && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBlockEnd: 12 }}
          message={t('merge.conflict.title')}
          description={Object.entries(conflicts).flatMap(([eid, c]) =>
            Object.entries(c).map(([k, [mine, theirs]]) => (
              <div key={eid + k}>
                {t('merge.conflict.line', { entity: eid, type: k, mention: mine, existing: theirs })}
              </div>
            )),
          )}
        />
      )}
      <AntRow gutter={12}>
        {ents.map((q, i) => (
          <Col key={ids[i]} span={Math.max(6, Math.floor(24 / ids.length))}>
            <EntityCard e={q.data} conflict={conflicts[ids[i]]} />
          </Col>
        ))}
      </AntRow>
      {isAmbiguous(s) && <PendingMentions entityId={s.entity_id} />}
      {s.reason?.alias_statement != null && (
        <Alert
          type="info"
          showIcon
          style={{ marginBlockStart: 12 }}
          message={t('mergeAlias.title', { aliases: String((s.reason.alias_statement as Row).aliases ?? '') })}
          description={<div dir="auto" style={{ whiteSpace: 'pre-wrap' }}>{String((s.reason.alias_statement as Row).snippet ?? '')}</div>}
        />
      )}
      {similarOf(s).length > 0 && (
        <Alert
          type="info"
          showIcon
          style={{ marginBlockStart: 12 }}
          message={t('mergeSimilar.title')}
          description={similarOf(s).map((c) => (
            <div key={String(c.entity_id)}>
              <bdi>{String(c.label ?? c.entity_id)}</bdi>
              {'：'}
              {Object.entries((c.shared_properties as Record<string, string> | undefined) ?? {}).map(([k, v]) => (
                <Tag key={k}>{t('mergeSimilar.property', { name: o?.propertyName('person', k, f.lang) ?? k, value: v })}</Tag>
              ))}
              {c.shared_neighbor_count != null && (
                <Tag>{t('mergeSimilar.neighbors', { count: Number(c.shared_neighbor_count), overlap: Math.round(Number(c.overlap ?? 0) * 100) })}</Tag>
              )}
            </div>
          ))}
        />
      )}
      {isManual(s) && (
        <Alert
          type="info"
          showIcon
          style={{ marginBlockStart: 12 }}
          message={t('mergeManual.proposedBy', { who: String(s.reason.proposed_by ?? ''), keep: s.entity_id })}
          description={
            <>
              <div dir="auto" style={{ whiteSpace: 'pre-wrap' }}>{String(s.reason.note ?? '')}</div>
              {((s.reason.previously_rejected as string[] | undefined) ?? []).length > 0 && (
                <Typography.Text type="warning">{t('mergeManual.previouslyRejected', { ids: (s.reason.previously_rejected as string[]).join(', ') })}</Typography.Text>
              )}
            </>
          }
        />
      )}
      <Card size="small" style={{ marginBlockStart: 12 }} title={t('merge.reason')}>
        <pre dir="auto" style={{ whiteSpace: 'pre-wrap', margin: 0 }}>{JSON.stringify(s.reason, null, 2)}</pre>
      </Card>
      {s.status === 'OPEN' && (
        <Space style={{ marginBlockStart: 12 }}>
          <ActionButton
            label={s.kind === 'PUBLIC_LINK' ? t('merge.link') : t('merge.accept')}
            button={{ type: 'primary' }}
            description={s.kind === 'PUBLIC_LINK' ? t('merge.linkDesc') : t('merge.acceptDesc')}
            initialValues={{ keep: s.entity_id, pub: s.candidate_ids[0] }}
            fields={() =>
              s.kind === 'PUBLIC_LINK' ? (
                <Form.Item name="pub" label={t('merge.publicEntity')} rules={[{ required: true }]}>
                  <Radio.Group options={s.candidate_ids.map((x) => ({ value: x, label: x }))} />
                </Form.Item>
              ) : (
                <Form.Item name="keep" label={t('merge.keep')} rules={[{ required: true }]}>
                  <Radio.Group options={ids.map((x, i) => ({ value: x, label: ents[i].data?.label ? `${ents[i].data!.label} (${x})` : x }))} />
                </Form.Item>
              )
            }
            onSubmit={(v, key) =>
              biz.post<Row>(`/merge-suggestions/${s.id}:accept`, s.kind === 'PUBLIC_LINK' ? { public_entity_id: v.pub } : { keep_id: v.keep }, key)
            }
            onDone={(r) => {
              void message.success((r as Row).status === 'PENDING_APPROVAL' ? t('common:submittedForApproval') : t('common:done'));
              onDone();
            }}
          />
          <ActionButton label={t('merge.reject')} reason="required" button={{ danger: true }} onSubmit={(v, key) => biz.post(`/merge-suggestions/${s.id}:reject`, { reason: v.reason }, key)} onDone={onDone} />
        </Space>
      )}
    </>
  );
}

/** 合并建议（6.1）：两个实体并排对比，接受（选择保留哪个）或拒绝。 */
export default function MergeSuggestions() {
  const { t } = useTranslation('wb');
  const [params] = useSearchParams();
  const [status = 'OPEN', setStatus] = useUrlParam('status', 'OPEN');
  const q = useQuery({ queryKey: ['merge', status], queryFn: () => biz.get<Suggestion[]>('/merge-suggestions', { status: status === 'ALL' ? undefined : status }) });
  const [open, setOpen] = useState<Suggestion | null>(null);
  const [onlyAmbiguous, setOnlyAmbiguous] = useUrlParam('ambiguous', '');
  const focus = params.get('id');
  return (
    <>
      <PageHeader
        title={t('merge.title')}
        extra={
          <Space>
            <Checkbox checked={onlyAmbiguous === '1'} onChange={(e) => setOnlyAmbiguous(e.target.checked ? '1' : '')}>
              {t('merge.ambiguous.only')}
            </Checkbox>
            <Segmented value={status} onChange={(v) => setStatus(String(v))} options={['OPEN', 'PENDING_APPROVAL', 'ACCEPTED', 'REJECTED', 'ALL'].map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />
          </Space>
        }
      />
      <Table<Suggestion>
        rowKey="id"
        loading={q.isLoading}
        dataSource={(q.data ?? []).filter((s) => (!focus || s.id === focus) && (onlyAmbiguous !== '1' || isAmbiguous(s)))}
        onRow={(s) => ({ onClick: () => setOpen(s), style: { cursor: 'pointer' } })}
        columns={[
          { title: 'ID', render: (_, s) => <OpenButton onOpen={() => setOpen(s)}><bdi>{s.id}</bdi></OpenButton> },
          {
            title: t('common:field.type'),
            render: (_, s) => (
              <>
                <Tag>{t(`merge.kind.${s.kind}`)}</Tag>
                {Object.keys(conflictsOf(s)).length > 0 && <Tag color="warning">{t('merge.conflict.tag')}</Tag>}
                {isAmbiguous(s) && <Tag color="processing">{t('merge.ambiguous.tag')}</Tag>}
                {isManual(s) && <Tag color="purple">{t('mergeManual.tag')}</Tag>}
                {isAlias(s) && <Tag color="cyan">{t('mergeAlias.tag')}</Tag>}
                {similarOf(s).length > 0 && <Tag color="gold">{t('mergeSimilar.tag')}</Tag>}
              </>
            ),
          },
          { title: t('merge.entity'), render: (_, s) => <bdi>{s.entity_id}</bdi> },
          { title: t('merge.candidates'), render: (_, s) => <bdi>{s.candidate_ids.join(', ')}</bdi> },
          { title: t('common:field.status'), render: (_, s) => <StatusTag value={s.status} /> },
          { title: t('common:field.createdAt'), render: (_, s) => <DateTime value={s.created_at} /> },
        ]}
      />
      <Drawer open={!!open} width={1000} title={open?.id} onClose={() => setOpen(null)} destroyOnHidden>
        {open && (
          <Compare
            s={open}
            onDone={() => {
              setOpen(null);
              void q.refetch();
            }}
          />
        )}
      </Drawer>
    </>
  );
}
