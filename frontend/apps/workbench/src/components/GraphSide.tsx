import { type Entity, type Relation, type Row } from '@basira/api';
import { Can } from '@basira/auth';
import { useOntology } from '@basira/ontology';
import { ActionButton, DateTime, TierTag, useFormat } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { App, Button, Descriptions, Empty, Form, Input, List, Space, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';
import { biz } from '../biz';
import { newSessionLink } from '../fusion';
import { DemoteButton } from './DemoteButton';
import { SnippetCheck } from './SnippetCheck';

/** 公共对象错误报告（组织提交，公共数据管理员处理）。 */
export function ReportIssueButton({ type, id, name }: { type: 'entity' | 'relation'; id: string; name: string }) {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  return (
    <Can perm="biz.public-graph:report-issue" write>
      <ActionButton
        label={t('graph.reportIssue')}
        reason="none"
        fields={() => (
          <Form.Item name="description" label={t('graph.issueDesc')} rules={[{ required: true, message: t('common:form.required') }]}>
            <Input.TextArea rows={4} maxLength={4000} dir="auto" />
          </Form.Item>
        )}
        onSubmit={(v, key) =>
          biz.post('/public-graph/issues', { object_type: type, object_id: id, object_name: name, description: v.description }, key)
        }
        onDone={() => void message.success(t('graph.issueSent'))}
      />
    </Can>
  );
}

export function EntityPanel({ entity }: { entity: Entity }) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const strong = o?.strongIdentifiers(entity.type) ?? new Set<string>();
  const props = { ...(entity.identifiers ?? {}), ...(entity.properties ?? {}) };
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Typography.Title level={5} style={{ margin: 0 }}>
        <Link to={`/entities/${entity.id}`}>
          <span dir="auto">{entity.label}</span>
        </Link>
      </Typography.Title>
      <Space wrap>
        <span>{o?.typeName(entity.type, f.lang) ?? entity.type}</span>
        <TierTag tier={entity.tier} orgId={entity.org_id} curated={entity.curated} />
      </Space>
      <Descriptions size="small" column={1} bordered>
        {Object.entries(props).map(([k, v]) => (
          <Descriptions.Item key={k} label={o?.propertyName(entity.type, k, f.lang) ?? k}>
            <bdi style={{ fontWeight: strong.has(k) ? 600 : undefined }}>{o?.propertyValue(entity.type, k, v, f.lang) ?? (typeof v === 'object' ? JSON.stringify(v) : String(v))}</bdi>
          </Descriptions.Item>
        ))}
        <Descriptions.Item label={t('graph.lastSeen')}>
          <DateTime value={entity.last_seen} />
        </Descriptions.Item>
      </Descriptions>
      {entity.org_id === 'PUBLIC' && <ReportIssueButton type="entity" id={entity.id} name={entity.label} />}
    </Space>
  );
}

export function RelationPanel({
  relation,
  nodes,
  onChanged,
  fusionLink = true,
}: {
  relation: Relation;
  nodes: Map<string, Entity>;
  onChanged: () => void;
  /** 显示“融合研判”入口（工作台内部的侧栏不显示）。 */
  fusionLink?: boolean;
}) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const nav = useNavigate();
  const { message } = App.useApp();
  const lineage = useQuery({ queryKey: ['lineage', relation.id], queryFn: () => biz.get<Row>(`/lineage/relation/${relation.id}`) });
  const evidence = ((lineage.data?.evidence as Row[]) ?? []).slice(0, 50);
  const s = nodes.get(relation.source_entity_id);
  const tg = nodes.get(relation.target_entity_id);
  const isPublic = relation.org_id === 'PUBLIC';
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Typography.Text strong>
        <span dir="auto">{s?.label ?? relation.source_entity_id}</span> → {o?.relationName(relation.type, f.lang) ?? relation.type} →{' '}
        <span dir="auto">{tg?.label ?? relation.target_entity_id}</span>
      </Typography.Text>
      <Space wrap>
        <TierTag tier={relation.tier} orgId={relation.org_id} curated={relation.curated} />
        {relation.corroboration_strength && <span>{t('graph.strength', { value: t(`strength.${relation.corroboration_strength}`) })}</span>}
      </Space>
      <Space wrap>
        {!isPublic && relation.tier === 'CANDIDATE' && (
          <Can perm="biz.assessment:submit" write>
            <ActionButton
              label={t('graph.verify')}
              description={t('graph.verifyDesc')}
              reason="required"
              onSubmit={(v, key) => biz.post(`/graph/relations/${relation.id}:verify`, { reason: v.reason, expected_version: relation.version }, key)}
              onDone={() => {
                void message.success(t('graph.verifySubmitted'));
                onChanged();
              }}
            />
          </Can>
        )}
        {!isPublic && relation.tier === 'TRUSTED' && <DemoteButton type="relations" id={relation.id} version={relation.version} onDone={onChanged} />}
        {!isPublic && (
          <Can perm="biz.assessment:edit" write>
            <Button onClick={() => nav(`/assessments?basis=relation:${relation.id}:${relation.version}`)}>{t('graph.writeAssessment')}</Button>
          </Can>
        )}
        {fusionLink && (
          <Can perm="biz.fusion-session:edit" write>
            <Button onClick={() => nav(newSessionLink({ relation: [relation.id] }))}>{t('fusionWb.openIn')}</Button>
          </Can>
        )}
        <Link to={`/corroborations?type=relation&id=${relation.id}`}>{t('graph.corroboration')}</Link>
        {isPublic && <ReportIssueButton type="relation" id={relation.id} name={relation.type} />}
      </Space>
      <Typography.Text type="secondary">{t('graph.evidence', { count: evidence.length })}</Typography.Text>
      <List
        size="small"
        loading={lineage.isLoading}
        locale={{ emptyText: <Empty description={t('graph.noEvidence')} /> }}
        dataSource={evidence}
        renderItem={(e) => {
          const seg = (e.segment as Row) ?? {};
          const assetId = String(e.asset_id ?? (e.asset as Row)?.id ?? '');
          return (
            <List.Item>
              <Space direction="vertical" size={0}>
                <span dir="auto">{String(e.snippet ?? seg.text ?? '')}<SnippetCheck verified={e.snippet_verified} /></span>
                <Space size={8}>
                  {assetId && <Link to={`/assets/${assetId}${seg.id ? `#seg-${String(seg.id)}` : ''}`}>{t('graph.openAsset')}</Link>}
                  {e.source_family != null && <Typography.Text type="secondary">{String(e.source_family)}</Typography.Text>}
                  <DateTime value={(e.captured_at ?? e.at) as string} />
                </Space>
              </Space>
            </List.Item>
          );
        }}
      />
    </Space>
  );
}
