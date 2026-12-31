import type { EntityType, OntologyDoc, OntologyProperty, RelationType } from '@basira/api';
import { nameOf } from '@basira/i18n';

/** 按根类型分配颜色；子类型继承父类型的样式（《前端详细设计》6.2）。 */
const PALETTE = ['#2f6fdb', '#d9822b', '#2e9e6b', '#9b59b6', '#c0392b', '#16a2b8', '#7f8c8d', '#b8860b'];
const ICONS: Record<string, string> = {
  platform: '◆',
  vessel: '⛴',
  aircraft: '✈',
  uav: '✈',
  vehicle: '▣',
  person: '●',
  organization: '■',
  unit: '■',
  location: '▲',
  facility: '▲',
  event: '★',
};
export const UNKNOWN_COLOR = '#8c8c8c';

export class Ontology {
  readonly version: number;
  private readonly types = new Map<string, EntityType>();
  private readonly relations = new Map<string, RelationType>();
  private readonly colors = new Map<string, string>();

  constructor(readonly doc: OntologyDoc) {
    this.version = doc.version;
    doc.entity_types.forEach((t) => this.types.set(t.code, t));
    doc.relation_types.forEach((r) => this.relations.set(r.code, r));
    this.roots().forEach((r, i) => this.colors.set(r.code, PALETTE[i % PALETTE.length]));
  }

  entityTypes(): EntityType[] {
    return this.doc.entity_types;
  }

  relationTypes(): RelationType[] {
    return this.doc.relation_types;
  }

  type(code: string): EntityType | undefined {
    return this.types.get(code);
  }

  relation(code: string): RelationType | undefined {
    return this.relations.get(code);
  }

  roots(): EntityType[] {
    return this.doc.entity_types.filter((t) => !t.parent || !this.types.has(t.parent));
  }

  children(code: string): EntityType[] {
    return this.doc.entity_types.filter((t) => t.parent === code);
  }

  /** 自身和祖先，从自身开始。 */
  ancestors(code: string): string[] {
    const out: string[] = [];
    let cur: string | undefined = code;
    while (cur && !out.includes(cur)) {
      out.push(cur);
      cur = this.types.get(cur)?.parent ?? undefined;
    }
    return out;
  }

  /** 自身和所有子类型（选父类型时包含子类型）。 */
  descendants(code: string): string[] {
    const out = [code];
    for (let i = 0; i < out.length; i++) {
      this.children(out[i]).forEach((c) => {
        if (!out.includes(c.code)) out.push(c.code);
      });
    }
    return out;
  }

  typeName(code: string, lang: string): string {
    return nameOf(this.types.get(code)?.names, lang, code);
  }

  relationName(code: string, lang: string): string {
    return nameOf(this.relations.get(code)?.names, lang, code);
  }

  propertyName(typeCode: string, prop: string, lang: string): string {
    for (const t of this.ancestors(typeCode)) {
      const p = this.types.get(t)?.properties.find((x) => x.code === prop);
      if (p) return nameOf(p.names, lang, prop);
    }
    return prop;
  }

  /** 属性定义（含继承，自身类型优先）。 */
  property(typeCode: string, prop: string): OntologyProperty | undefined {
    for (const t of this.ancestors(typeCode)) {
      const p = this.types.get(t)?.properties.find((x) => x.code === prop);
      if (p) return p;
    }
    return undefined;
  }

  /** 属性值的显示文字：枚举取三语名称，国家代码显示国名（附代码），其余原样。 */
  propertyValue(typeCode: string, prop: string, value: unknown, lang: string): string {
    if (value === null || value === undefined) return '';
    if (typeof value === 'object') return JSON.stringify(value);
    const v = String(value);
    const p = this.property(typeCode, prop);
    const named = p?.enum_names?.[v];
    if (named) return nameOf(named, lang, v);
    if (p?.format === 'country' && /^[A-Z]{2}$/.test(v)) {
      try {
        const n = new Intl.DisplayNames([lang], { type: 'region' }).of(v);
        if (n && n !== v) return `${n} (${v})`;
      } catch {
        // 浏览器不支持时显示代码
      }
    }
    return v;
  }

  /** 可录入的属性（含继承，不含强识别码）。 */
  properties(typeCode: string): OntologyProperty[] {
    const out = new Map<string, OntologyProperty>();
    for (const t of [...this.ancestors(typeCode)].reverse()) {
      this.types.get(t)?.properties.forEach((p) => !p.strong_identifier && out.set(p.code, p));
    }
    return [...out.values()];
  }

  /** 强识别码属性编码（含继承）。 */
  strongIdentifiers(typeCode: string): Set<string> {
    const out = new Set<string>();
    for (const t of this.ancestors(typeCode)) {
      this.types.get(t)?.properties.forEach((p) => p.strong_identifier && out.add(p.code));
    }
    return out;
  }

  color(typeCode: string): string {
    const anc = this.ancestors(typeCode);
    return this.colors.get(anc[anc.length - 1]) ?? UNKNOWN_COLOR;
  }

  icon(typeCode: string): string {
    for (const t of this.ancestors(typeCode)) if (ICONS[t]) return ICONS[t];
    return '●';
  }

  isSymmetric(relationCode: string): boolean {
    return !!this.relations.get(relationCode)?.symmetric;
  }
}
