/**
 * 立体图谱的三维力布局（参考演示版 IntelGraphCanvas，不引入第三方库）。
 *
 * - 焦点实体钉在球心；其余实体按到焦点的跳数落在第 n 层球壳上（壳既是布局也是读数：第 n 层 = n 跳）；
 *   与焦点不连通的实体放在最外一层之外一层。
 * - 连线把有关系的实体在球面上拉近，但不把它们拽离自己那层壳。
 * - 有上一次的坐标时以它为种子：留下的实体位置基本不动，新实体从已在场的邻居处长出来。
 *
 * 只算坐标（球心在原点）；投影、旋转、透视由渲染层负责。
 */

export interface P3 {
  x: number;
  y: number;
  z: number;
}

export type Link = readonly [string, string];

/** 度数最高的实体作焦点（并列时取先出现的）。 */
export function pickFocus(ids: readonly string[], links: readonly Link[]): string | undefined {
  const deg = new Map<string, number>(ids.map((id) => [id, 0]));
  for (const [s, t] of links) {
    if (deg.has(s) && deg.has(t) && s !== t) {
      deg.set(s, deg.get(s)! + 1);
      deg.set(t, deg.get(t)! + 1);
    }
  }
  let best: string | undefined;
  let bestDeg = -1;
  for (const id of ids) {
    if (deg.get(id)! > bestDeg) {
      best = id;
      bestDeg = deg.get(id)!;
    }
  }
  return best;
}

/** 到焦点的跳数；不连通的实体记为（最远跳数 + 1）。 */
export function hopsFrom(focus: string | undefined, ids: readonly string[], links: readonly Link[]): Map<string, number> {
  const adj = new Map<string, string[]>(ids.map((id) => [id, []]));
  for (const [s, t] of links) {
    if (adj.has(s) && adj.has(t)) {
      adj.get(s)!.push(t);
      adj.get(t)!.push(s);
    }
  }
  const hops = new Map<string, number>();
  if (focus && adj.has(focus)) {
    hops.set(focus, 0);
    const queue = [focus];
    while (queue.length) {
      const cur = queue.shift()!;
      for (const next of adj.get(cur)!) {
        if (!hops.has(next)) {
          hops.set(next, hops.get(cur)! + 1);
          queue.push(next);
        }
      }
    }
  }
  const outer = Math.max(0, ...hops.values()) + 1;
  for (const id of ids) if (!hops.has(id)) hops.set(id, outer);
  return hops;
}

/** 第 hop 层球壳的半径：最外层为 outer；按跳数的平方根分配，内层壳不至于挤在球心。 */
export function shellRadius(hop: number, maxHop: number, outer: number): number {
  return outer * Math.sqrt(Math.max(0, hop) / Math.max(1, maxHop));
}

/** 斐波那契球上第 i/n 个座位：球面上最均匀的排布之一。 */
function fibonacci(i: number, n: number, r: number): P3 {
  const off = 2 / n;
  const y = i * off - 1 + off / 2;
  const ring = Math.sqrt(Math.max(0, 1 - y * y));
  const phi = i * Math.PI * (3 - Math.sqrt(5));
  return { x: Math.cos(phi) * ring * r, y: y * r, z: Math.sin(phi) * ring * r };
}

export interface LayoutOptions {
  focus?: string;
  /** 最外层球壳半径（像素）。 */
  outer: number;
  /** 上一次的坐标（种子）。 */
  prev?: Map<string, P3>;
}

export interface Layout3D {
  positions: Map<string, P3>;
  hops: Map<string, number>;
  maxHop: number;
  focus?: string;
}

interface Body extends P3 {
  vx: number;
  vy: number;
  vz: number;
  pinned: boolean;
  shell: number;
}

/** 同步跑到基本收敛。节点多时减少迭代次数（排斥力是两两计算）。 */
export function layout3d(ids: readonly string[], links: readonly Link[], opts: LayoutOptions): Layout3D {
  const focus = opts.focus && ids.includes(opts.focus) ? opts.focus : pickFocus(ids, links);
  const hops = hopsFrom(focus, ids, links);
  const maxHop = Math.max(1, ...hops.values());
  const prev = opts.prev ?? new Map<string, P3>();
  const known = new Set(ids);
  const pairs = uniquePairs(links).filter(([s, t]) => known.has(s) && known.has(t) && s !== t);

  // 新实体的座位：有已在场的邻居就放在邻居旁边，否则在自己那层壳上按斐波那契球排开
  const arrivals = ids.filter((id) => !prev.has(id));
  const seatsPerHop = new Map<number, number>();
  for (const id of arrivals) seatsPerHop.set(hops.get(id)!, (seatsPerHop.get(hops.get(id)!) ?? 0) + 1);
  const seatNo = new Map<number, number>();
  const bodies = new Map<string, Body>();
  for (const id of ids) {
    const hop = hops.get(id)!;
    const shell = shellRadius(hop, maxHop, opts.outer);
    let p = prev.get(id);
    if (!p) {
      const near = pairs
        .filter(([s, t]) => s === id || t === id)
        .map(([s, t]) => (s === id ? t : s))
        .filter((n) => prev.has(n));
      if (near.length) {
        const c = near
          .map((n) => prev.get(n)!)
          .reduce((a, b) => ({ x: a.x + b.x, y: a.y + b.y, z: a.z + b.z }), {
            x: 0,
            y: 0,
            z: 0,
          });
        const j = jitter(id);
        p = {
          x: c.x / near.length + j.x,
          y: c.y / near.length + j.y,
          z: c.z / near.length + j.z,
        };
      } else {
        const seat = seatNo.get(hop) ?? 0;
        seatNo.set(hop, seat + 1);
        p = fibonacci(seat, seatsPerHop.get(hop)!, shell);
      }
    }
    bodies.set(id, { ...p, vx: 0, vy: 0, vz: 0, pinned: id === focus, shell });
  }
  const list = [...bodies.values()];
  const focusBody = focus ? bodies.get(focus) : undefined;
  if (focusBody) Object.assign(focusBody, { x: 0, y: 0, z: 0 });

  const step = shellRadius(1, maxHop, opts.outer);
  const seeded = prev.size > 0 && arrivals.length < ids.length;
  const ticks = (seeded ? 90 : 240) * (list.length > 300 ? 0.5 : 1);
  let alpha = seeded ? 0.35 : 1;
  // 排斥力按实体数缩小：两两累加的斥力在几百个实体时会压过球壳力，把实体推出球外
  const charge = 420 * Math.min(1, 30 / Math.max(1, list.length));
  for (let k = 0; k < ticks; k++) {
    // 排斥（两两）
    for (let i = 0; i < list.length; i++) {
      const a = list[i];
      for (let j = i + 1; j < list.length; j++) {
        const b = list[j];
        let dx = b.x - a.x;
        let dy = b.y - a.y;
        let dz = b.z - a.z;
        let d2 = dx * dx + dy * dy + dz * dz;
        if (d2 < 1) {
          dx = 1;
          dy = 0.5;
          dz = 0.25;
          d2 = 1.3;
        }
        const f = (charge * alpha) / d2;
        a.vx -= dx * f;
        a.vy -= dy * f;
        a.vz -= dz * f;
        b.vx += dx * f;
        b.vy += dy * f;
        b.vz += dz * f;
      }
    }
    // 连线（每对实体一根弹簧）
    for (const [s, t] of pairs) {
      const a = bodies.get(s)!;
      const b = bodies.get(t)!;
      const dx = b.x - a.x;
      const dy = b.y - a.y;
      const dz = b.z - a.z;
      const l = Math.sqrt(dx * dx + dy * dy + dz * dz) || 1;
      const f = ((l - step) / l) * alpha * 0.18 * 0.5;
      a.vx += dx * f;
      a.vy += dy * f;
      a.vz += dz * f;
      b.vx -= dx * f;
      b.vy -= dy * f;
      b.vz -= dz * f;
    }
    // 球壳（最强：第 n 层 = n 跳）
    for (const b of list) {
      const r = Math.sqrt(b.x * b.x + b.y * b.y + b.z * b.z) || 1;
      const f = ((b.shell - r) / r) * 0.85 * alpha;
      b.vx += b.x * f;
      b.vy += b.y * f;
      b.vz += b.z * f;
    }
    for (const b of list) {
      if (b.pinned) {
        b.vx = b.vy = b.vz = 0;
        continue;
      }
      b.vx *= 0.6;
      b.vy *= 0.6;
      b.vz *= 0.6;
      b.x += b.vx;
      b.y += b.vy;
      b.z += b.vz;
    }
    alpha += (0 - alpha) * 0.045;
  }
  // 收尾：每个实体的半径限制在自己那层壳的 ±25% 内（第 n 层 = n 跳这条读法必须成立）
  const band = step * 0.25;
  for (const b of list) {
    if (b.pinned) continue;
    const r = Math.sqrt(b.x * b.x + b.y * b.y + b.z * b.z);
    const want = Math.min(b.shell + band, Math.max(b.shell - band, r));
    if (r > 0 && want !== r) {
      b.x *= want / r;
      b.y *= want / r;
      b.z *= want / r;
    }
  }
  return {
    positions: new Map(list.map((b, i) => [ids[i], { x: b.x, y: b.y, z: b.z }])),
    hops,
    maxHop,
    focus,
  };
}

/** 同一对实体之间只算一根弹簧（多种关系不该把它们拉得更紧）。 */
function uniquePairs(links: readonly Link[]): Link[] {
  const seen = new Set<string>();
  const out: Link[] = [];
  for (const [s, t] of links) {
    const k = s < t ? `${s}|${t}` : `${t}|${s}`;
    if (!seen.has(k)) {
      seen.add(k);
      out.push([s, t]);
    }
  }
  return out;
}

/** 按 ID 的确定性小偏移：同一位置注入的新实体不会完全重叠，重渲染时也不跳。 */
function jitter(id: string): P3 {
  let h = 2166136261;
  for (let i = 0; i < id.length; i++) h = Math.imul(h ^ id.charCodeAt(i), 16777619);
  const u = (s: number) => (((h >>> s) & 0xff) / 255 - 0.5) * 24;
  return { x: u(0), y: u(8), z: u(16) };
}
