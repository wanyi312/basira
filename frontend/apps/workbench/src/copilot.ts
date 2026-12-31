/** 问答回答的处理（《前端详细设计》5.5：每句话后列出引用来源，没有引用的句子标明“无来源”）。 */

export interface CopilotRef {
  id: string;
  type: 'segment' | 'asset' | 'entity' | 'relation' | 'assessment' | 'kb';
  asset_id?: string;
  segment_id?: string;
  page?: number;
  start_ms?: number;
  object_id?: string;
  document_id?: string;
  chunk_id?: string;
  title?: string | null;
  snippet?: string;
}

export interface Sentence {
  text: string;
  cites: string[];
  unsourced: boolean;
}

const CITE = /\[S(\d{1,3})\]/g;

/** 按句切分（中文、阿拉伯文、英文标点），每句取出引用编号，去掉正文中的标注。 */
export function splitAnswer(answer: string): Sentence[] {
  const parts = answer.match(/[^.!?。！？؟\n]+[.!?。！？؟]*(\s*\[S\d{1,3}\])*\s*/g) ?? [];
  const out: Sentence[] = [];
  for (const p of parts) {
    const cites = [...new Set([...p.matchAll(CITE)].map((m) => `S${Number(m[1])}`))];
    const text = p.replace(CITE, '').replace(/\s+([.,;:!?。，；：！？؟])/g, '$1').trim();
    if (!text) continue;
    out.push({ text, cites, unsourced: cites.length === 0 });
  }
  return out;
}

/** 资料对应的页面。 */
export function refLink(r: CopilotRef): string | null {
  switch (r.type) {
    case 'segment':
    case 'asset':
      return r.asset_id ? `/assets/${r.asset_id}${r.segment_id ? `?segment=${encodeURIComponent(r.segment_id)}` : ''}` : null;
    case 'entity':
      return r.object_id ? `/entities/${r.object_id}` : null;
    case 'assessment':
      return r.object_id ? `/assessments/${r.object_id}` : null;
    case 'relation':
      return r.object_id ? `/graph?relation=${encodeURIComponent(r.object_id)}` : null;
    case 'kb':
      return r.document_id ? `/knowledge?doc=${encodeURIComponent(r.document_id)}` : null;
    default:
      return null;
  }
}

/** 当前页面的对象作为问答的上下文。 */
export function contextOf(pathname: string): { type: string; id: string } | null {
  const m = pathname.match(/^\/(entities|assessments|assets)\/([A-Za-z0-9_:-]{1,40})$/);
  if (!m) return null;
  const type = { entities: 'entity', assessments: 'assessment', assets: 'asset' }[m[1] as 'entities' | 'assessments' | 'assets'];
  return { type, id: m[2] };
}
