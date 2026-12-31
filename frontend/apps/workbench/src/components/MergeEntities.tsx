import { resolvedEntities, type Entity, type ResolveHit, type Row } from '@basira/api';
import { useOntology } from '@basira/ontology';
import { ActionButton, useFormat } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { App, Form, Radio, Select } from 'antd';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';
import { biz } from '../biz';

/** 一次最多合并的实体数（保留实体之外），与业务服务一致。 */
const MAX_MERGE = 5;

/**
 * 人工发起合并（doc/实体手工合并设计.md）：分析员判断几个实体是同一目标（如同一人的多个化名），
 * 选出实体和保留哪一个、写明依据，提交后进入实体合并审批。
 */
export function MergeEntitiesButton({ entity }: { entity: Entity }) {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const nav = useNavigate();
  const o = useOntology();
  const f = useFormat();
  const [text, setText] = useState('');
  const [q, setQ] = useState('');
  const [known, setKnown] = useState<Map<string, Entity>>(() => new Map([[entity.id, entity]]));
  useEffect(() => {
    const h = setTimeout(() => setQ(text.trim()), 250);
    return () => clearTimeout(h);
  }, [text]);
  const r = useQuery({
    queryKey: ['merge-picker', q],
    queryFn: () => biz.get<ResolveHit[]>('/graph/resolve', { names: q }).then(resolvedEntities),
    enabled: q.length >= 2,
  });
  // 只列本组织、未被合并、类型相同或互为上下级的实体
  const family = (type: string) => !o || o.ancestors(type).includes(entity.type) || o.ancestors(entity.type).includes(type);
  const hits = (r.data ?? []).filter((e) => e.id !== entity.id && e.org_id === entity.org_id && !e.merged_into && family(e.type));
  const name = (id: string) => {
    const e = known.get(id);
    return e ? `${e.label}（${o?.typeName(e.type, f.lang) ?? e.type}，${id}）` : id;
  };

  return (
    <ActionButton
      label={t('mergeManual.button')}
      title={t('mergeManual.title', { name: entity.label })}
      description={t('mergeManual.desc')}
      reason="required"
      reasonLabel={t('mergeManual.reason')}
      width={640}
      initialValues={{ keep: entity.id, merge: [] }}
      fields={(form) => (
        <>
          <Form.Item
            name="merge"
            label={t('mergeManual.others')}
            extra={t('mergeManual.othersHint', { max: MAX_MERGE })}
            rules={[{ required: true, type: 'array', min: 1, max: MAX_MERGE, message: t('mergeManual.othersRequired', { max: MAX_MERGE }) }]}
          >
            <Select
              mode="multiple"
              showSearch
              filterOption={false}
              onSearch={setText}
              loading={r.isFetching}
              placeholder={t('picker.entity')}
              notFoundContent={r.isFetching ? null : t('picker.noMatch')}
              options={hits.map((e) => ({ value: e.id, label: `${e.label}（${o?.typeName(e.type, f.lang) ?? e.type}）` }))}
              onChange={(ids: string[]) => {
                setKnown((m) => {
                  const next = new Map(m);
                  hits.filter((e) => ids.includes(e.id)).forEach((e) => next.set(e.id, e));
                  return next;
                });
                if (!ids.includes(form.getFieldValue('keep') as string)) form.setFieldValue('keep', entity.id);
              }}
            />
          </Form.Item>
          <Form.Item noStyle shouldUpdate={(a, b) => a.merge !== b.merge}>
            {() => {
              const ids = [entity.id, ...((form.getFieldValue('merge') as string[] | undefined) ?? [])];
              return (
                <Form.Item name="keep" label={t('mergeManual.keep')} extra={t('mergeManual.keepHint')} rules={[{ required: true }]}>
                  <Radio.Group style={{ display: 'flex', flexDirection: 'column', gap: 4 }} options={ids.map((id) => ({ value: id, label: <bdi>{name(id)}</bdi> }))} />
                </Form.Item>
              );
            }}
          </Form.Item>
        </>
      )}
      onSubmit={(v, key) => {
        const keep = v.keep as string;
        const ids = [entity.id, ...((v.merge as string[]) ?? [])];
        return biz.post<Row>('/merge-suggestions', { keep_id: keep, merge_ids: ids.filter((x) => x !== keep), reason: v.reason }, key);
      }}
      onDone={(res) => {
        const s = res as Row;
        void message.success(s.status === 'PENDING_APPROVAL' ? t('common:submittedForApproval') : t('common:done'));
        nav(`/merge-suggestions?id=${String(s.id)}&status=ALL`);
      }}
    />
  );
}
