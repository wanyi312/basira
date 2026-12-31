import { Tag, Tooltip } from 'antd';
import { useTranslation } from 'react-i18next';
import type { ReactNode } from 'react';

const CLASS_COLOR: Record<string, string> = {
  UNCLASSIFIED: 'default',
  INTERNAL: 'blue',
  CONFIDENTIAL: 'orange',
  SECRET: 'red',
};

/** 密级标签（5.4）。颜色和文字同时区分。 */
export function ClassificationTag({ value }: { value?: string | null }) {
  const { t } = useTranslation();
  if (!value) return null;
  return <Tag color={CLASS_COLOR[value] ?? 'default'}>{t(`classification.${value}`, { defaultValue: value })}</Tag>;
}

/** 机器结果标识（5.5）。 */
export function TierTag({ tier, orgId, curated }: { tier?: string | null; orgId?: string | null; curated?: boolean }) {
  const { t } = useTranslation();
  if (orgId === 'PUBLIC') {
    return (
      <>
        <Tag color="purple">{t('tier.public')}</Tag>
        {curated && <Tag>{t('tier.curated')}</Tag>}
      </>
    );
  }
  if (tier === 'TRUSTED') return <Tag color="green">{t('tier.trusted')}</Tag>;
  return (
    <Tag color="gold" style={{ borderStyle: 'dashed' }}>
      {t('tier.candidate')}
    </Tag>
  );
}

export function MachineTag({ model, external }: { model?: string | null; external?: boolean }) {
  const { t } = useTranslation();
  const tag = <Tag color="cyan">{t('machine.generated')}</Tag>;
  return (
    <>
      {model ? <Tooltip title={model}>{tag}</Tooltip> : tag}
      {external && <Tag color="volcano">{t('machine.external')}</Tag>}
    </>
  );
}

const SEVERITY_COLOR: Record<string, string> = { low: 'default', medium: 'blue', high: 'orange', critical: 'red' };

export function SeverityTag({ value }: { value?: string | null }) {
  const { t } = useTranslation();
  if (!value) return null;
  return <Tag color={SEVERITY_COLOR[value] ?? 'default'}>{t(`severity.${value}`, { defaultValue: value })}</Tag>;
}

/** 通用状态标签：文字来自 common:status.<值>，没有时显示原值。 */
export function StatusTag({ value, color }: { value?: string | null; color?: string }) {
  const { t } = useTranslation();
  if (!value) return null;
  return <Tag color={color}>{t(`status.${value}`, { defaultValue: value })}</Tag>;
}

/** 识别码、文件名、URL 等用 <bdi> 隔离，避免嵌在阿拉伯语句子中时被重排（4.3）。 */
export function Bdi({ children }: { children: ReactNode }) {
  return <bdi>{children}</bdi>;
}

/** 原文、实体名称、用户输入：按内容自动判断方向。 */
export function AutoDir({ children, as: As = 'span' }: { children: ReactNode; as?: 'span' | 'div' | 'p' }) {
  return <As dir="auto">{children}</As>;
}
