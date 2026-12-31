import { api, resolvedEntities, type Entity, type ResolveHit, type Row, type Subgraph } from '@basira/api';
import { useOntology } from '@basira/ontology';
import { useFormat } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Select, Space } from 'antd';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';

/** 按名称查找、选中后得到编号的选择框（代替手工输入 ENT-…、ACC-… 等内部编号）。 */

interface PickerProps {
  value?: string;
  onChange?: (v: string | undefined) => void;
  id?: string;
  'aria-label'?: string;
  style?: React.CSSProperties;
}

type Option = { value: string; label: string };

/** 输入停顿 250ms 后再查询。 */
function useDebounced(text: string): string {
  const [v, setV] = useState(text);
  useEffect(() => {
    const id = setTimeout(() => setV(text.trim()), 250);
    return () => clearTimeout(id);
  }, [text]);
  return v;
}

function SearchSelect(p: PickerProps & { options: Option[]; loading: boolean; onSearch: (s: string) => void; placeholder: string }) {
  const { t } = useTranslation('wb');
  return (
    <Select
      id={p.id}
      aria-label={p['aria-label']}
      style={{ minWidth: 260, ...p.style }}
      showSearch
      allowClear
      filterOption={false}
      value={p.value}
      onChange={(v) => p.onChange?.(v ?? undefined)}
      onSearch={p.onSearch}
      loading={p.loading}
      placeholder={p.placeholder}
      notFoundContent={p.loading ? null : t('picker.noMatch')}
      options={p.options}
    />
  );
}

/**
 * 本组织和公共图谱中的实体，按名称或别名查找（至少 2 个字，整名匹配）。extra：已知实体（如画布上的节点）先列出。
 * ownOnly：只列本组织的实体（如登记声纹）。
 */
export function EntitySelect(p: PickerProps & { extra?: Entity[]; ownOnly?: boolean }) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const [text, setText] = useState('');
  const q = useDebounced(text);
  const r = useQuery({ queryKey: ['picker-entity', q], queryFn: () => biz.get<ResolveHit[]>('/graph/resolve', { names: q }).then(resolvedEntities), enabled: q.length >= 2 });
  const seen = new Map<string, Entity>();
  [...(q.length >= 2 ? (r.data ?? []) : (p.extra ?? []))].filter((e) => !p.ownOnly || e.org_id !== 'PUBLIC').forEach((e) => seen.set(e.id, e));
  const options = [...seen.values()].map((e) => ({ value: e.id, label: `${e.label}（${o?.typeName(e.type, f.lang) ?? e.type}）` }));
  return <SearchSelect {...p} options={options} loading={r.isFetching} onSearch={setText} placeholder={t('picker.entity')} />;
}

/** 先选实体，再从它的关系中选一条。 */
export function RelationSelect(p: PickerProps) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const [entity, setEntity] = useState<string | undefined>();
  const g = useQuery({
    queryKey: ['picker-relations', entity],
    queryFn: () => biz.post<Subgraph>('/graph/subgraph', { seed_ids: [entity], depth: 1 }),
    enabled: !!entity,
  });
  const names = new Map((g.data?.nodes ?? []).map((n) => [n.id, n.label]));
  const options = (g.data?.edges ?? []).map((e) => ({
    value: e.id,
    label: `${names.get(e.source_entity_id) ?? e.source_entity_id} — ${o?.relationName(e.type, f.lang) ?? e.type} — ${names.get(e.target_entity_id) ?? e.target_entity_id}`,
  }));
  if (p.value && !options.some((x) => x.value === p.value)) options.unshift({ value: p.value, label: p.value });
  return (
    <Space.Compact style={p.style}>
      <EntitySelect value={entity} onChange={setEntity} aria-label={t('picker.entity')} style={{ minWidth: 220 }} />
      <Select
        id={p.id}
        aria-label={p['aria-label']}
        style={{ minWidth: 320 }}
        showSearch
        optionFilterProp="label"
        disabled={!entity && !p.value}
        loading={g.isFetching}
        value={p.value}
        onChange={(v) => p.onChange?.(v)}
        placeholder={t('picker.relation')}
        notFoundContent={t('picker.noRelation')}
        options={options}
      />
    </Space.Compact>
  );
}

/** 本组织的研判结论，按标题查找；不输入时列出最近更新的。 */
export function AssessmentSelect(p: PickerProps) {
  const { t } = useTranslation('wb');
  const [text, setText] = useState('');
  const q = useDebounced(text);
  const r = useQuery({ queryKey: ['picker-assessment', q], queryFn: () => biz.get<Row[]>('/assessments', { q: q || undefined }) });
  const options = (r.data ?? []).map((a) => ({ value: String(a.id), label: `${String(a.title)}（${t(`common:status.${String(a.state)}`, { defaultValue: String(a.state) })}）` }));
  return <SearchSelect {...p} options={options} loading={r.isFetching} onSearch={setText} placeholder={t('picker.assessment')} />;
}

/** 本组织的同事，按姓名或工号查找；role 为角色代码时只列有该角色的人。 */
export function ColleagueSelect(p: PickerProps & { role?: string }) {
  const { t } = useTranslation('wb');
  const [text, setText] = useState('');
  const q = useDebounced(text);
  const r = useQuery({
    queryKey: ['picker-colleague', q, p.role],
    queryFn: () => api.get<Row[]>('/api/iam/me/colleagues', { q: q || undefined, role: p.role }),
  });
  const options = (r.data ?? []).map((a) => ({ value: String(a.id), label: `${String(a.display_name)}（${String(a.employee_no)}）` }));
  return <SearchSelect {...p} options={options} loading={r.isFetching} onSearch={setText} placeholder={t('picker.colleague')} />;
}

/** 跨组织共享报告的接收组织。 */
export function OrgSelect(p: PickerProps) {
  const { t } = useTranslation('wb');
  const r = useQuery({ queryKey: ['picker-share-orgs'], queryFn: () => api.get<Row[]>('/api/iam/me/share-orgs') });
  return (
    <Select
      id={p.id}
      aria-label={p['aria-label']}
      style={{ minWidth: 260, ...p.style }}
      showSearch
      optionFilterProp="label"
      value={p.value}
      onChange={(v) => p.onChange?.(v)}
      loading={r.isLoading}
      placeholder={t('picker.org')}
      notFoundContent={t('picker.noMatch')}
      options={(r.data ?? []).map((o) => ({ value: String(o.id), label: String(o.name) }))}
    />
  );
}
