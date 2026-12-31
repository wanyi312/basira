import { Can } from '@basira/auth';
import { useOntology } from '@basira/ontology';
import { ActionButton, useFormat } from '@basira/ui';
import { EditOutlined, PlusOutlined } from '@ant-design/icons';
import { App, DatePicker, Form, Input, Select, TreeSelect } from 'antd';
import dayjs, { type Dayjs } from 'dayjs';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';
import type { GraphEntity, GraphRelation, Segment } from './model';

/**
 * 在研判工作台中手工新增、修改实体和关系（候选图谱，《业务服务详细设计》图谱变更）。新增时可选一段原文作为依据：
 * 写入一条指向这份素材、这一段的手工证据，实体、关系才会出现在这份素材的图谱中；手工证据在重新处理时保留。
 */

type Tree = { value: string; title: string; children?: Tree[] };

function useTypeTree(): Tree[] {
  const o = useOntology();
  const f = useFormat();
  return useMemo(() => {
    if (!o) return [];
    const build = (code: string): Tree => {
      const kids = o.children(code).map((c) => build(c.code));
      return { value: code, title: o.typeName(code, f.lang), children: kids.length ? kids : undefined };
    };
    return o.roots().map((r) => build(r.code));
  }, [o, f.lang]);
}

/** 原文段落的下拉项：序号、时间或页码、开头的文字。 */
function segmentOptions(segments: Segment[]) {
  return segments.map((s) => ({ value: s.id, label: `#${s.seq + 1} ${s.text.length > 60 ? `${s.text.slice(0, 60)}…` : s.text}` }));
}

function evidenceOf(assetId: string, segments: Segment[], segmentId: unknown, target: Record<string, unknown>) {
  const seg = segments.find((s) => s.id === segmentId);
  return {
    ...target,
    asset_id: assetId,
    segment_id: seg?.id,
    snippet: seg ? seg.text.slice(0, 500) : undefined,
  };
}

const aliasesOf = (v: unknown) => ((v as string[] | undefined) ?? []).map((a) => a.trim()).filter(Boolean);

export function AddEntityButton({ assetId, segments, focus, onDone }: {
  assetId: string; segments: Segment[]; focus?: string | null; onDone: () => void;
}) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const tree = useTypeTree();
  return (
    <Can perm="biz.graph:edit" write>
      <ActionButton
        label={t('analysis.graphEdit.addEntity')}
        button={{ size: 'small', icon: <PlusOutlined /> }}
        description={t('analysis.graphEdit.addEntityDesc')}
        reason="required"
        width={560}
        initialValues={{ type: o?.type('person') ? 'person' : undefined, segment: focus ?? undefined }}
        fields={() => (
          <>
            <Form.Item name="type" label={t('common:field.type')} rules={[{ required: true }]}>
              <TreeSelect treeData={tree} treeDefaultExpandAll showSearch treeNodeFilterProp="title" />
            </Form.Item>
            <Form.Item name="label" label={t('graph.entityName')} rules={[{ required: true, whitespace: true, max: 500 }]}>
              <Input dir="auto" />
            </Form.Item>
            <Form.Item name="aliases" label={t('graph.aliases')} extra={t('graph.aliasesHint')}>
              <Select mode="tags" open={false} tokenSeparators={[',', '，']} />
            </Form.Item>
            <Form.Item name="segment" label={t('analysis.graphEdit.basis')} extra={t('analysis.graphEdit.basisHint')}>
              <Select allowClear showSearch optionFilterProp="label" options={segmentOptions(segments)} />
            </Form.Item>
          </>
        )}
        onSubmit={(v, key) =>
          biz.post('/graph/changes', {
            reason: v.reason,
            entities: [{ ref: 'new', type: v.type, label: String(v.label).trim(), aliases: aliasesOf(v.aliases), origin: 'MANUAL' }],
            evidence: [evidenceOf(assetId, segments, v.segment, { entity: { ref: 'new' } })],
          }, key)
        }
        onDone={onDone}
      />
    </Can>
  );
}

export function EditEntityButton({ entity, onDone }: { entity: GraphEntity; onDone: () => void }) {
  const { t } = useTranslation('wb');
  const tree = useTypeTree();
  return (
    <Can perm="biz.graph:edit" write>
      <ActionButton
        label={<EditOutlined />}
        title={t('analysis.graphEdit.editEntity', { name: entity.label })}
        button={{ size: 'small', type: 'link', 'aria-label': t('analysis.graphEdit.editEntity', { name: entity.label }) }}
        reason="required"
        width={520}
        initialValues={{ type: entity.type, label: entity.label, aliases: entity.aliases ?? [] }}
        fields={() => (
          <>
            <Form.Item name="type" label={t('common:field.type')} rules={[{ required: true }]}>
              <TreeSelect treeData={tree} treeDefaultExpandAll showSearch treeNodeFilterProp="title" />
            </Form.Item>
            <Form.Item name="label" label={t('graph.entityName')} rules={[{ required: true, whitespace: true, max: 500 }]}>
              <Input dir="auto" />
            </Form.Item>
            <Form.Item name="aliases" label={t('graph.aliases')} extra={t('graph.aliasesHint')}>
              <Select mode="tags" open={false} tokenSeparators={[',', '，']} />
            </Form.Item>
          </>
        )}
        onSubmit={(v, key) =>
          biz.post('/graph/changes', {
            reason: v.reason,
            entities: [{ id: entity.id, expected_version: entity.version, type: v.type, label: String(v.label).trim(), aliases: aliasesOf(v.aliases) }],
          }, key)
        }
        onDone={onDone}
      />
    </Can>
  );
}

function RelationFields({ entities }: { entities: GraphEntity[] }) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const ents = entities.map((e) => ({ value: e.id, label: `${e.label}（${o?.typeName(e.type, f.lang) ?? e.type}）` }));
  return (
    <>
      <Form.Item name="source" label={t('graph.subject')} rules={[{ required: true }]}>
        <Select showSearch optionFilterProp="label" options={ents} />
      </Form.Item>
      <Form.Item name="type" label={t('common:field.type')} rules={[{ required: true }]}>
        <Select showSearch optionFilterProp="label"
          options={(o?.relationTypes() ?? []).map((r) => ({ value: r.code, label: o!.relationName(r.code, f.lang) }))} />
      </Form.Item>
      <Form.Item name="target" label={t('graph.object')} dependencies={['source']}
        rules={[{ required: true }, ({ getFieldValue }) => ({
          validator: (_, v) => (v && v === getFieldValue('source') ? Promise.reject(new Error(t('analysis.graphEdit.sameEntity'))) : Promise.resolve()),
        })]}>
        <Select showSearch optionFilterProp="label" options={ents} />
      </Form.Item>
      <Form.Item noStyle dependencies={['type']}>
        {({ getFieldValue }) => (o?.relationTypes().find((r) => r.code === getFieldValue('type'))?.temporal ? (
          <Form.Item label={t('analysis.graphEdit.validPeriod')} extra={t('analysis.graphEdit.validPeriodHint')}>
            <Form.Item name="valid_from" noStyle><DatePicker placeholder={t('analysis.graphEdit.validFrom')} /></Form.Item>
            {' '}
            <Form.Item name="valid_to" noStyle dependencies={['valid_from']}
              rules={[({ getFieldValue: g }) => ({
                validator: (_, v?: Dayjs) => (v && g('valid_from') && v.isBefore(g('valid_from'))
                  ? Promise.reject(new Error(t('analysis.graphEdit.validOrder'))) : Promise.resolve()),
              })]}>
              <DatePicker placeholder={t('analysis.graphEdit.validTo')} />
            </Form.Item>
          </Form.Item>
        ) : null)}
      </Form.Item>
      <Form.Item name="description" label={t('common:field.description')}>
        <Input.TextArea rows={2} dir="auto" maxLength={2000} />
      </Form.Item>
    </>
  );
}

type ChangeResult = { relations?: { id: string; possibly_changed?: string[] }[] };

/** 新建了有时效的关系、而同一主体还有仍有效的同类关系指向其他对象时，提醒分析员核对旧关系是否已结束（评审 Z48）。 */
function usePossiblyChanged() {
  const { message } = App.useApp();
  const { t } = useTranslation('wb');
  return (r: ChangeResult) => {
    const n = (r?.relations ?? []).reduce((k, x) => k + (x.possibly_changed?.length ?? 0), 0);
    if (n > 0) message.warning(t('analysis.graphEdit.possiblyChanged', { count: n }), 8);
    return r;
  };
}

/** 有效时间：只有有时效的关系类型才提交（其他类型数据服务会拒绝）。 */
function validPeriod(v: Record<string, unknown>, temporal: boolean) {
  if (!temporal) return {};
  const from = v.valid_from as Dayjs | null | undefined;
  const to = v.valid_to as Dayjs | null | undefined;
  return { valid_from: from ? from.startOf('day').toISOString() : null, valid_to: to ? to.endOf('day').toISOString() : null };
}

/** 关系的两端只能是本组织未被否认的实体（公共实体先在图谱页采纳）。 */
const usable = (entities: GraphEntity[], myOrg: string) => entities.filter((e) => e.org_id === myOrg && e.state !== 'denied' && e.state !== 'merged');

export function AddRelationButton({ assetId, segments, entities, myOrg, focus, onDone }: {
  assetId: string; segments: Segment[]; entities: GraphEntity[]; myOrg: string; focus?: string | null; onDone: () => void;
}) {
  const { t } = useTranslation('wb');
  const own = usable(entities, myOrg);
  const o = useOntology();
  const isTemporal = (type: unknown) => !!o?.relationTypes().find((r) => r.code === type)?.temporal;
  const warnChanged = usePossiblyChanged();
  return (
    <Can perm="biz.graph:edit" write>
      <ActionButton
        label={t('analysis.graphEdit.addRelation')}
        button={{ size: 'small', icon: <PlusOutlined /> }}
        description={t('analysis.graphEdit.addRelationDesc')}
        disabledReason={own.length < 2 ? t('analysis.graphEdit.needTwo') : null}
        reason="required"
        width={560}
        initialValues={{ segment: focus ?? undefined }}
        fields={() => (
          <>
            <RelationFields entities={own} />
            <Form.Item name="segment" label={t('analysis.graphEdit.basis')} extra={t('analysis.graphEdit.basisHint')}>
              <Select allowClear showSearch optionFilterProp="label" options={segmentOptions(segments)} />
            </Form.Item>
          </>
        )}
        onSubmit={(v, key) =>
          biz.post<ChangeResult>('/graph/changes', {
            reason: v.reason,
            relations: [{ ref: 'new', source: { id: v.source }, target: { id: v.target }, type: v.type, description: v.description || undefined,
              ...validPeriod(v, isTemporal(v.type)) }],
            evidence: [evidenceOf(assetId, segments, v.segment, { relation: { ref: 'new' } })],
          }, key).then(warnChanged)
        }
        onDone={onDone}
      />
    </Can>
  );
}

/**
 * 修改关系：主体、类型、客体建立后不能改（数据服务的约束），改了任何一项就按新内容建立（或沿用）一条关系，
 * 只把这份素材的依据移过去，原关系和其他素材的依据不动（评审 R5-P08）；只改描述、有效时间时原地修改。
 */
export function EditRelationButton({ assetId, relation, entities, myOrg, onDone }: {
  assetId: string; relation: GraphRelation; entities: GraphEntity[]; myOrg: string; onDone: () => void;
}) {
  const { t } = useTranslation('wb');
  const own = usable(entities, myOrg);
  const o = useOntology();
  const isTemporal = (type: unknown) => !!o?.relationTypes().find((r) => r.code === type)?.temporal;
  const warnChanged = usePossiblyChanged();
  return (
    <Can perm="biz.graph:edit" write>
      <ActionButton
        label={t('analysis.graphEdit.edit')}
        title={t('analysis.graphEdit.editRelation')}
        button={{ size: 'small', type: 'link' }}
        description={t('analysis.graphEdit.editRelationDesc')}
        reason="required"
        width={560}
        initialValues={{
          source: relation.source_entity_id, target: relation.target_entity_id, type: relation.type,
          valid_from: relation.valid_from ? dayjs(relation.valid_from) : undefined, valid_to: relation.valid_to ? dayjs(relation.valid_to) : undefined,
        }}
        fields={() => <RelationFields entities={own} />}
        onSubmit={(v, key) => {
          const same = v.source === relation.source_entity_id && v.target === relation.target_entity_id && v.type === relation.type;
          if (same) {
            return biz.post('/graph/changes', {
              reason: v.reason,
              relations: [{ id: relation.id, expected_version: relation.version, ...(v.description ? { description: v.description } : {}),
                ...validPeriod(v, isTemporal(v.type)) }],
            }, key);
          }
          // 只把本素材的证据移到新关系；原关系和其他素材的证据不动（评审 R5-P08）
          return biz.post<ChangeResult>('/graph/changes', {
            reason: v.reason,
            relations: [
              { ref: 'new', source: { id: v.source }, target: { id: v.target }, type: v.type, description: v.description || undefined,
                ...validPeriod(v, isTemporal(v.type)) },
            ],
            move_evidence: [{ from: { id: relation.id }, asset_id: assetId, to: { ref: 'new' } }],
          }, key).then(warnChanged);
        }}
        onDone={onDone}
      />
    </Can>
  );
}
