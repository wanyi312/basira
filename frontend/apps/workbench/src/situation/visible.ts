/** 用户勾选的图层（本机记住；图层目录变化后不认识的 id 忽略）。 */
export const VISIBLE_KEY = 'basira.sitmap.visible.v3';
/** v2 保存时还有“本系统航迹”图层（已删除）：迁移时去掉，其他选择保留。 */
const VISIBLE_KEY_V2 = 'basira.sitmap.visible.v2';

function parseVisible(raw: string | null): string[] | null {
  const v = JSON.parse(raw ?? 'null');
  return Array.isArray(v) ? v.filter((x): x is string => typeof x === 'string') : null;
}

export function loadVisible(store: Pick<Storage, 'getItem' | 'setItem' | 'removeItem'> = window.localStorage): Set<string> | null {
  try {
    const v3 = parseVisible(store.getItem(VISIBLE_KEY));
    if (v3) return new Set(v3);
    const v2 = parseVisible(store.getItem(VISIBLE_KEY_V2));
    if (!v2) return null;
    const migrated = v2.filter((id) => id !== 'own_tracks');
    store.setItem(VISIBLE_KEY, JSON.stringify(migrated));
    store.removeItem(VISIBLE_KEY_V2);
    return new Set(migrated);
  } catch {
    return null;
  }
}
