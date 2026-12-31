import { type Entity, type Relation, type Row } from '@basira/api';
import { useQueries, useQuery } from '@tanstack/react-query';
import { Alert, Checkbox, Form, Input, Space, Tag, Typography, type FormInstance } from 'antd';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';
import { ObjectLink } from './links';

/** 结论审批中逐条勾选要提升为可信的依据（决策 2 方案 C）。默认都不勾；印证不足 mid 的须写核实理由。 */
export interface BasisItem {
  type: 'relation' | 'entity';
  id: string;
  label: string;
  strength?: string | null;
  trusted: boolean;
  own: boolean;
}

/** 关系须印证 mid 及以上，或写明理由；实体没有印证强度，须写理由。 */
export function needsReason(b: Pick<BasisItem, 'type' | 'strength'>): boolean {
  return !(b.type === 'relation' && (b.strength === 'mid' || b.strength === 'strong'));
}

/** 表单值 → 请求中的 decision。 */
export function basisDecision(items: BasisItem[], v: Record<string, unknown>): { promote: { type: string; id: string; reason?: string }[] } {
  const promote = items
    .filter((b) => v[`pick_${b.id}`] === true)
    .map((b) => {
      const reason = String(v[`why_${b.id}`] ?? '').trim();
      return reason ? { type: b.type, id: b.id, reason } : { type: b.type, id: b.id };
    });
  return { promote };
}

export function useBasisItems(assessmentId: string | null): BasisItem[] | undefined {
  const a = useQuery({ queryKey: ['assessment', assessmentId], queryFn: () => biz.get<Row>(`/assessments/${assessmentId}`), enabled: !!assessmentId });
  const refs = ((a.data?.basis as Row[] | undefined) ?? []).filter((b) => b.type === 'relation' || b.type === 'entity');
  const objs = useQueries({
    queries: refs.map((b) => ({
      queryKey: ['basis-obj', b.type, b.id],
      queryFn: () => biz.get<Relation | Entity>(`/graph/${b.type === 'relation' ? 'relations' : 'entities'}/${String(b.id)}`).catch(() => null),
    })),
  });
  if (!a.data || objs.some((q) => q.isLoading)) return undefined;
  const org = a.data.org_id;
  return refs.map((b, i) => {
    const o = objs[i]?.data as (Relation & Entity) | null | undefined;
    return {
      type: b.type as 'relation' | 'entity',
      id: String(b.id),
      label: String(o?.label ?? (o ? `${o.type}` : b.id)),
      strength: o?.corroboration_strength ?? null,
      trusted: o?.tier === 'TRUSTED',
      own: !!o && o.org_id === org,
    };
  });
}

export function BasisPickerFields({ items, form }: { items: BasisItem[]; form: FormInstance }) {
  const { t } = useTranslation('wb');
  const pickable = items.filter((b) => b.own && !b.trusted);
  return (
    <div className="basira-basis-picker">
      <Alert type="info" showIcon style={{ marginBlockEnd: 8 }} message={t('approvals.basis.hint')} />
      {pickable.length === 0 && <Typography.Text type="secondary">{t('approvals.basis.none')}</Typography.Text>}
      {pickable.map((b) => (
        <div key={b.id} style={{ marginBlockEnd: 8 }}>
          <Space wrap>
            <Form.Item name={`pick_${b.id}`} valuePropName="checked" noStyle>
              <Checkbox aria-label={t('approvals.basis.pick', { name: b.label })} />
            </Form.Item>
            <span>{t(`common:object.${b.type}`)}</span>
            <ObjectLink type={b.type} id={b.id} label={b.label} />
            {b.type === 'relation' && (
              <Tag color={b.strength === 'strong' ? 'green' : b.strength === 'mid' ? 'gold' : 'default'}>
                {t('approvals.basis.strength', { value: b.strength ? t(`common:strength.${b.strength}`) : '—' })}
              </Tag>
            )}
          </Space>
          <Form.Item noStyle shouldUpdate={(x, y) => x[`pick_${b.id}`] !== y[`pick_${b.id}`]}>
            {() =>
              form.getFieldValue(`pick_${b.id}`) ? (
                <Form.Item
                  name={`why_${b.id}`}
                  style={{ marginBlock: 4, marginInlineStart: 24 }}
                  rules={needsReason(b) ? [{ required: true, whitespace: true, min: 4, message: t('approvals.basis.reasonRequired') }] : []}
                >
                  <Input placeholder={needsReason(b) ? t('approvals.basis.reasonRequired') : t('approvals.basis.reasonOptional')} maxLength={500} />
                </Form.Item>
              ) : null
            }
          </Form.Item>
        </div>
      ))}
      {items.some((b) => b.trusted) && (
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {t('approvals.basis.alreadyTrusted', { count: items.filter((b) => b.trusted).length })}
        </Typography.Text>
      )}
    </div>
  );
}
