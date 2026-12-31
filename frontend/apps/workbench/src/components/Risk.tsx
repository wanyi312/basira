import { DateTime } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Popover, Space, Tag, Typography } from 'antd';
import { CheckOutlined, CloseOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';

/** 风险分（doc/风险分制设计.md）：命中的带权重内容规则的权重之和，0–100，按组织计算。 */
export interface RiskCondition {
  field: string;
  op: string;
  value: unknown;
  passed: boolean;
}

export interface RiskRule {
  rule_id: string;
  version: number;
  name: string;
  weight: number;
  severity: string;
  match: 'all' | 'any';
  conditions: RiskCondition[];
}

export interface RiskScore {
  asset_id: string;
  title?: string | null;
  source_type?: string | null;
  captured_at?: string | null;
  score: number;
  level: RiskLevel;
  rules: RiskRule[];
  evaluated_at: string;
}

export type RiskLevel = 'low' | 'medium' | 'high' | 'critical';

export const RISK_LEVELS: RiskLevel[] = ['critical', 'high', 'medium', 'low'];

const COLOR: Record<RiskLevel, string> = { low: 'default', medium: 'blue', high: 'orange', critical: 'red' };

/** 一批素材的风险分（每次最多 200 个），按素材 ID 索引；没有分数的素材不在结果中。 */
export function useRisk(assetIds: string[]) {
  const ids = [...new Set(assetIds)].sort();
  const q = useQuery({
    queryKey: ['risk', ids],
    enabled: ids.length > 0,
    queryFn: async () => {
      const out: RiskScore[] = [];
      for (let i = 0; i < ids.length; i += 200) {
        out.push(...(await biz.get<RiskScore[]>('/risk', { asset_ids: ids.slice(i, i + 200).join(',') })));
      }
      return out;
    },
    staleTime: 30_000,
  });
  return { byId: new Map((q.data ?? []).map((r) => [r.asset_id, r])), query: q };
}

/** 条件的值显示为一行文字。 */
export function conditionValue(v: unknown): string {
  if (v == null) return '';
  if (Array.isArray(v)) return v.map(conditionValue).join(', ');
  if (typeof v === 'object') {
    const o = v as Record<string, unknown>;
    if ('radius_km' in o) return `${conditionValue(o.center)} · ${String(o.radius_km)} km`;
    return JSON.stringify(v);
  }
  return String(v);
}

/** 风险构成：每条规则的权重，以及各条件是否满足。 */
export function RiskBreakdown({ risk }: { risk: RiskScore }) {
  const { t } = useTranslation('wb');
  return (
    <div style={{ maxWidth: 420 }}>
      <Typography.Paragraph type="secondary" style={{ marginBlockEnd: 8 }}>
        {t('risk.formula', { score: risk.score })}
      </Typography.Paragraph>
      <ul className="basira-risk-rules">
        {risk.rules.map((r) => (
          <li key={`${r.rule_id}:${r.version}`}>
            <Space size={6} wrap>
              <Typography.Text strong dir="auto">{r.name}</Typography.Text>
              <Tag bordered={false}>{t('risk.weight', { weight: r.weight })}</Tag>
              <Typography.Text type="secondary">{t(r.match === 'any' ? 'rules.matchAny' : 'rules.matchAll')}</Typography.Text>
            </Space>
            <ul className="basira-risk-conds">
              {r.conditions.map((c, i) => (
                <li key={i} className={c.passed ? 'is-passed' : 'is-failed'}>
                  {c.passed ? <CheckOutlined aria-label={t('risk.passed')} /> : <CloseOutlined aria-label={t('risk.failed')} />}
                  <span>
                    {t(`rules.field.${c.field}`, { defaultValue: c.field })} {t(`rules.op.${c.op}`, { defaultValue: c.op })}{' '}
                    <span dir="auto">{conditionValue(c.value)}</span>
                  </span>
                </li>
              ))}
            </ul>
          </li>
        ))}
      </ul>
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
        {t('risk.evaluatedAt')} <DateTime value={risk.evaluated_at} />
      </Typography.Text>
    </div>
  );
}

/** 风险级别和分数；点开显示构成。plain：不可点（放在列表行这类本身可点的元素里），构成在详情中看。 */
export function RiskTag({ risk, plain }: { risk?: RiskScore | null; plain?: boolean }) {
  const { t } = useTranslation('wb');
  if (!risk) return null;
  if (plain) {
    return <Tag color={COLOR[risk.level]} style={{ marginInlineEnd: 0 }}>{t(`risk.level.${risk.level}`)} {risk.score}</Tag>;
  }
  return (
    <Popover title={t('risk.breakdown')} content={<RiskBreakdown risk={risk} />} trigger={['click', 'hover']}>
      <Tag color={COLOR[risk.level]} style={{ cursor: 'pointer', marginInlineEnd: 0 }}
        onClick={(e) => e.stopPropagation()} tabIndex={0} role="button" aria-label={t('risk.tagLabel', { level: t(`risk.level.${risk.level}`), score: risk.score })}>
        {t(`risk.level.${risk.level}`)} {risk.score}
      </Tag>
    </Popover>
  );
}
