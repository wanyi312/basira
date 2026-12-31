import { Tag, Tooltip } from 'antd';
import { useTranslation } from 'react-i18next';

/**
 * 关系证据片段的原文核对结果（评审 Z38）：片段不是逐字出自原文时显示“未在原文中核对”。
 * 已核对（true）和不适用（实体证据、手工证据，为空）时不显示。
 */
export function SnippetCheck({ verified }: { verified: unknown }) {
  const { t } = useTranslation('wb');
  if (verified !== false) return null;
  return (
    <Tooltip title={t('graph.snippetUnverifiedHelp')}>
      <Tag color="warning" bordered={false} style={{ marginInlineStart: 4 }}>{t('graph.snippetUnverified')}</Tag>
    </Tooltip>
  );
}
