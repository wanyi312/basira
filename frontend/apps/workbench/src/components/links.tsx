import { Link } from 'react-router';

/** 对象链接：按类型跳到对应页面。 */
export function ObjectLink({ type, id, label }: { type?: string | null; id?: string | null; label?: string | null }) {
  if (!id) return <span>—</span>;
  const text = <bdi>{label || id}</bdi>;
  switch (type) {
    case 'entity':
      return <Link to={`/entities/${id}`}>{text}</Link>;
    case 'relation':
      return <Link to={`/graph?relation=${encodeURIComponent(id)}`}>{text}</Link>;
    case 'asset':
      return <Link to={`/assets/${id}`}>{text}</Link>;
    case 'assessment':
      return <Link to={`/assessments/${id}`}>{text}</Link>;
    case 'report':
      return <Link to={`/reports/${id}`}>{text}</Link>;
    case 'alert':
      return <Link to={`/alerts/${id}`}>{text}</Link>;
    default:
      return text;
  }
}

/** 审批对象类型 → 页面。 */
export function bizLink(bizType: string, bizId: string): string | null {
  if (bizType.startsWith('report')) return `/reports/${bizId}`;
  if (bizType.startsWith('alert_rule')) return `/alert-rules?id=${bizId}`;
  if (bizType.startsWith('alert')) return `/alerts/${bizId}`;
  if (bizType.startsWith('assessment')) return `/assessments/${bizId}`;
  if (bizType === 'relation_verify') return `/graph?relation=${bizId}`;
  if (bizType === 'entity_merge') return `/merge-suggestions?id=${bizId}`;
  // 实体拆分：审批对象是合并记录，详情见审批载荷中的保留实体
  if (bizType === 'entity_split') return null;
  if (bizType === 'asset_declassify') return `/assets/${bizId}`;
  if (bizType.startsWith('corroboration')) return '/corroborations';
  return null;
}
