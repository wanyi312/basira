import type { Entity, Relation } from '@basira/api';
import type { Ontology } from '@basira/ontology';
import { useEffect, useMemo, useRef, useState, type PointerEvent as RPointerEvent, type WheelEvent as RWheelEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { PUBLIC_COLOR, PUBLIC_ORG } from './elements';
import { layout3d, shellRadius, type Link, type P3 } from './layout3d';

/**
 * 立体图谱（参考演示版 IntelGraphCanvas）：三维力布局 + 透视投影的 SVG。
 * 焦点实体在球心，其余按跳数落在球壳上；拖动旋转（带惯性），滚轮缩放；远处的对象变小变暗；
 * 球壳画三个大圆（前实后虚）作深度线索和跳数读数。
 * 层级编码与平面视图一致：候选虚线、可信实线、公共对象紫色；附加样式类 dim / pin / strength-*。
 */
export interface Graph3DProps {
  nodes: Entity[];
  edges: Relation[];
  ontology: Ontology | null;
  lang: string;
  height?: number | string;
  onExpand?: (nodeId: string) => void;
  onSelect?: (s: { kind: 'node' | 'edge'; id: string } | null) => void;
  ariaLabel?: string;
  selectedId?: string | null;
  extraClasses?: Record<string, string>;
}

const FOCAL = 1100;
const R = 13;
const MIN_ZOOM = 0.3;
const MAX_ZOOM = 3;
const DEFAULT_CAMERA = { yaw: -0.5, pitch: -0.28, k: 1 };
const clampPitch = (p: number) => Math.min(1.36, Math.max(-1.36, p));
const clampZoom = (k: number) => Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, k));

interface Projected {
  x: number;
  y: number;
  depth: number;
  scale: number;
}

const cls = (extra: Record<string, string> | undefined, id: string) => new Set((extra?.[id] ?? '').split(/\s+/).filter(Boolean));
const clip = (s: string, n: number) => (s.length > n ? `${s.slice(0, n - 1)}…` : s);

export function Graph3D(props: Graph3DProps) {
  const { t } = useTranslation('common');
  const { nodes, edges, ontology, lang, extraClasses, selectedId } = props;
  const box = useRef<HTMLDivElement>(null);
  const [size, setSize] = useState({ w: 0, h: 0 });
  const [camera, setCamera] = useState(DEFAULT_CAMERA);
  const [hover, setHover] = useState<string | null>(null);
  const [hoverEdge, setHoverEdge] = useState<string | null>(null);
  const drag = useRef<{
    x: number;
    y: number;
    yaw: number;
    pitch: number;
    moved: boolean;
    vy: number;
    vp: number;
  } | null>(null);
  const spin = useRef<number>(0);
  const prev = useRef<Map<string, P3>>(new Map());

  useEffect(() => {
    const el = box.current;
    if (!el) return;
    setSize({ w: el.clientWidth, h: el.clientHeight });
    if (typeof ResizeObserver === 'undefined') return;
    const ro = new ResizeObserver(() => setSize({ w: el.clientWidth, h: el.clientHeight }));
    ro.observe(el);
    return () => ro.disconnect();
  }, []);
  useEffect(() => () => cancelAnimationFrame(spin.current), []);

  const nodeIds = useMemo(() => nodes.map((n) => n.id), [nodes]);
  const visibleEdges = useMemo(() => {
    const ids = new Set(nodeIds);
    return edges.filter((e) => ids.has(e.source_entity_id) && ids.has(e.target_entity_id));
  }, [edges, nodeIds]);
  const nodeKey = nodeIds.join('|');
  const edgeKey = visibleEdges.map((e) => `${e.source_entity_id}>${e.target_entity_id}`).join('|');
  // 球的大小随实体数增长（保持实体间距），初始缩放把整个球放进画布；用户的缩放乘在这上面
  const view = Math.max(80, Math.min(size.w, size.h) / 2 - 56);
  const outer = Math.max(view, 26 * Math.sqrt(nodeIds.length));
  const fit = view / outer;

  // 布局只随“对象集合”和画布大小变化；上一次的坐标作种子，增删对象时其余对象基本不动
  const layout = useMemo(() => {
    if (!size.w || !nodeIds.length) return null;
    const links: Link[] = visibleEdges.map((e) => [e.source_entity_id, e.target_entity_id]);
    const l = layout3d(nodeIds, links, { outer, prev: prev.current });
    prev.current = l.positions;
    return l;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [nodeKey, edgeKey, outer, size.w > 0]);

  const project = useMemo(() => {
    const cx = size.w / 2;
    const cy = size.h / 2;
    const cyw = Math.cos(camera.yaw);
    const syw = Math.sin(camera.yaw);
    const cp = Math.cos(camera.pitch);
    const sp = Math.sin(camera.pitch);
    return (p: P3): Projected => {
      const x1 = p.x * cyw - p.z * syw;
      const z1 = p.x * syw + p.z * cyw;
      const y2 = p.y * cp - z1 * sp;
      const z2 = p.y * sp + z1 * cp;
      const scale = (FOCAL / (FOCAL - z2)) * camera.k * fit;
      return { x: cx + x1 * scale, y: cy + y2 * scale, depth: z2, scale };
    };
  }, [camera, size.w, size.h, fit]);

  const placed = useMemo(() => {
    const m = new Map<string, Projected>();
    if (!layout) return m;
    for (const [id, p] of layout.positions) m.set(id, project(p));
    return m;
  }, [layout, project]);

  // 外部选中的实体（如点击 AI 引用）：转到正面；关系转到两端中点。不在图中的 ID 什么也不做
  useEffect(() => {
    if (!selectedId || !layout) return;
    let p = layout.positions.get(selectedId);
    if (!p) {
      const e = visibleEdges.find((x) => x.id === selectedId);
      const a = e && layout.positions.get(e.source_entity_id);
      const b = e && layout.positions.get(e.target_entity_id);
      if (a && b) p = { x: (a.x + b.x) / 2, y: (a.y + b.y) / 2, z: (a.z + b.z) / 2 };
    }
    if (!p || (p.x === 0 && p.y === 0 && p.z === 0)) return;
    const r = Math.hypot(p.x, p.z);
    const target = {
      yaw: Math.atan2(p.x, p.z),
      pitch: clampPitch(Math.atan2(p.y, r)),
    };
    cancelAnimationFrame(spin.current);
    const from = { ...camera };
    let dyaw = target.yaw - from.yaw;
    dyaw = Math.atan2(Math.sin(dyaw), Math.cos(dyaw));
    const t0 = performance.now();
    const tick = (now: number) => {
      const k = Math.min(1, (now - t0) / 350);
      const e = 1 - (1 - k) ** 3;
      setCamera((c) => ({
        ...c,
        yaw: from.yaw + dyaw * e,
        pitch: from.pitch + (target.pitch - from.pitch) * e,
      }));
      if (k < 1) spin.current = requestAnimationFrame(tick);
    };
    spin.current = requestAnimationFrame(tick);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [selectedId, layout]);

  // 悬停时：自身和相邻对象突出，其余压暗
  const neighbours = useMemo(() => {
    if (!hover) return null;
    const ids = new Set([hover]);
    const edgeIds = new Set<string>();
    for (const e of visibleEdges) {
      if (e.source_entity_id === hover || e.target_entity_id === hover) {
        ids.add(e.source_entity_id);
        ids.add(e.target_entity_id);
        edgeIds.add(e.id);
      }
    }
    return { ids, edgeIds };
  }, [hover, visibleEdges]);

  // 平行边：同一对实体之间的多条关系各占一条车道（按屏幕法线方向弯开），各自可点
  const lanes = useMemo(() => {
    const groups = new Map<string, string[]>();
    for (const e of visibleEdges) {
      const k = e.source_entity_id < e.target_entity_id ? `${e.source_entity_id}|${e.target_entity_id}` : `${e.target_entity_id}|${e.source_entity_id}`;
      (groups.get(k) ?? groups.set(k, []).get(k)!).push(e.id);
    }
    const m = new Map<string, number>();
    for (const ids of groups.values()) ids.forEach((id, i) => m.set(id, i - (ids.length - 1) / 2));
    return m;
  }, [visibleEdges]);

  const sphere = layout ? shellRadius(layout.maxHop, layout.maxHop, outer) : outer;
  const depthDim = (depth: number, strong = false) => {
    const front = Math.min(1, Math.max(0, (depth + sphere) / (2 * sphere || 1)));
    return strong ? 0.86 + 0.14 * front : 0.45 + 0.55 * front;
  };

  const shells = useMemo(() => {
    if (!layout || layout.maxHop < 1 || !layout.focus) return [];
    return Array.from({ length: layout.maxHop }, (_, i) => {
      const hop = i + 1;
      const r = shellRadius(hop, layout.maxHop, outer);
      const circle = (at: (a: number) => P3) => {
        const front: string[] = [];
        const back: string[] = [];
        let last: boolean | null = null;
        for (let s = 0; s <= 72; s++) {
          const p = project(at((s / 72) * Math.PI * 2));
          const facing = p.depth >= 0;
          (facing ? front : back).push(`${facing === last ? 'L' : 'M'}${p.x.toFixed(1)} ${p.y.toFixed(1)}`);
          last = facing;
        }
        return { front: front.join(' '), back: back.join(' ') };
      };
      return {
        hop,
        circles: [
          circle((a) => ({ x: Math.cos(a) * r, y: 0, z: Math.sin(a) * r })),
          circle((a) => ({ x: Math.cos(a) * r, y: Math.sin(a) * r, z: 0 })),
          circle((a) => ({ x: 0, y: Math.cos(a) * r, z: Math.sin(a) * r })),
        ],
        label: project({ x: 0, y: -r, z: 0 }),
      };
    });
  }, [layout, outer, project]);

  const onWheel = (e: RWheelEvent<SVGSVGElement>) => {
    setCamera((c) => ({ ...c, k: clampZoom(c.k * (1 - e.deltaY * 0.001)) }));
  };
  const onDown = (e: RPointerEvent<SVGRectElement>) => {
    cancelAnimationFrame(spin.current);
    drag.current = {
      x: e.clientX,
      y: e.clientY,
      yaw: camera.yaw,
      pitch: camera.pitch,
      moved: false,
      vy: 0,
      vp: 0,
    };
    e.currentTarget.setPointerCapture(e.pointerId);
  };
  const onMove = (e: RPointerEvent<SVGRectElement>) => {
    const d = drag.current;
    if (!d) return;
    const dx = e.clientX - d.x;
    const dy = e.clientY - d.y;
    if (Math.abs(dx) > 3 || Math.abs(dy) > 3) d.moved = true;
    setCamera((c) => {
      const next = {
        ...c,
        yaw: d.yaw + dx * 0.006,
        pitch: clampPitch(d.pitch + dy * 0.006),
      };
      d.vy = next.yaw - c.yaw;
      d.vp = next.pitch - c.pitch;
      return next;
    });
  };
  const onUp = () => {
    const d = drag.current;
    drag.current = null;
    if (!d) return;
    if (!d.moved) {
      props.onSelect?.(null);
      return;
    }
    // 惯性：撒手后按最后的角速度继续转，每帧衰减 8%
    let { vy, vp } = d;
    const step = () => {
      vy *= 0.92;
      vp *= 0.92;
      if (Math.abs(vy) < 0.0004 && Math.abs(vp) < 0.0004) return;
      setCamera((c) => ({
        ...c,
        yaw: c.yaw + vy,
        pitch: clampPitch(c.pitch + vp),
      }));
      spin.current = requestAnimationFrame(step);
    };
    spin.current = requestAnimationFrame(step);
  };

  const nodeById = useMemo(() => new Map(nodes.map((n) => [n.id, n])), [nodes]);
  const colorOf = (n: Entity) => (n.org_id === PUBLIC_ORG ? PUBLIC_COLOR : (ontology?.color(n.type) ?? '#8c8c8c'));
  const order = useMemo(() => [...placed.entries()].sort((a, b) => a[1].depth - b[1].depth), [placed]);
  const usedColors = useMemo(() => [...new Set(nodes.map(colorOf))], [nodes, ontology]); // eslint-disable-line react-hooks/exhaustive-deps
  const gid = (c: string) => `g3d-halo-${c.replace(/[^a-z0-9]/gi, '')}`;
  const big = nodes.length + visibleEdges.length > 400; // 对象很多时省掉光晕等装饰

  return (
    <div
      ref={box}
      dir="ltr"
      role="img"
      aria-label={props.ariaLabel}
      style={{
        position: 'relative',
        width: '100%',
        height: props.height ?? 560,
        background: 'var(--basira-canvas-bg, #fafbfc)',
        borderRadius: 'var(--basira-canvas-radius, 6px)',
        overflow: 'hidden',
      }}
    >
      {size.w > 0 && (
        <svg width={size.w} height={size.h} onWheel={onWheel} style={{ display: 'block', userSelect: 'none' }}>
          <defs>
            <radialGradient id="g3d-bg" cx="50%" cy="50%" r="70%">
              <stop offset="0%" style={{ stopColor: 'var(--basira-graph3d-glow, #ffffff)' }} />
              <stop offset="100%" style={{ stopColor: 'var(--basira-canvas-bg, #fafbfc)' }} />
            </radialGradient>
            <pattern id="g3d-grid" width="28" height="28" patternUnits="userSpaceOnUse">
              <path
                d="M 28 0 L 0 0 0 28"
                fill="none"
                style={{
                  stroke: 'var(--basira-graph3d-grid, rgba(0,0,0,0.05))',
                }}
                strokeWidth={0.5}
              />
            </pattern>
            <radialGradient id="g3d-body" cx="34%" cy="28%" r="78%">
              <stop offset="0%" style={{ stopColor: 'var(--basira-graph3d-body-hi, #ffffff)' }} />
              <stop offset="100%" style={{ stopColor: 'var(--basira-graph3d-body-lo, #dfe5ec)' }} />
            </radialGradient>
            {usedColors.map((c) => (
              <radialGradient key={c} id={gid(c)}>
                <stop offset="0%" stopColor={c} stopOpacity={0.45} />
                <stop offset="100%" stopColor={c} stopOpacity={0} />
              </radialGradient>
            ))}
            {['edge', 'sel', 'pin', 'pub'].map((k) => (
              <marker key={k} id={`g3d-arrow-${k}`} viewBox="0 0 10 10" refX={9} refY={5} markerWidth={5} markerHeight={5} orient="auto-start-reverse">
                <path
                  d="M0,0 L10,5 L0,10 z"
                  style={{
                    fill: k === 'sel' ? '#faad14' : k === 'pin' ? '#1677ff' : k === 'pub' ? PUBLIC_COLOR : 'var(--basira-graph-edge, #7a8699)',
                  }}
                />
              </marker>
            ))}
          </defs>
          <rect width={size.w} height={size.h} fill="url(#g3d-bg)" />
          <rect
            width={size.w}
            height={size.h}
            fill="url(#g3d-grid)"
            style={{ cursor: drag.current?.moved ? 'grabbing' : 'grab' }}
            onPointerDown={onDown}
            onPointerMove={onMove}
            onPointerUp={onUp}
            onPointerCancel={() => (drag.current = null)}
          />
          {shells.map((s) => (
            <g key={s.hop} pointerEvents="none">
              {s.circles.map((c, i) => (
                <g key={i}>
                  <path d={c.back} fill="none" style={{ stroke: 'var(--basira-graph3d-shell, #b8c2cc)' }} strokeWidth={1} strokeDasharray="2 8" opacity={0.5} />
                  <path d={c.front} fill="none" style={{ stroke: 'var(--basira-graph3d-shell, #b8c2cc)' }} strokeWidth={1} opacity={i === 0 ? 0.7 : 0.45} />
                </g>
              ))}
              <text x={s.label.x} y={s.label.y - 4} textAnchor="middle" fontSize={9} letterSpacing={1} style={{ fill: 'var(--basira-text-muted, #666)' }}>
                {t('graph.hop', { n: s.hop })}
              </text>
            </g>
          ))}
          <g>
            {visibleEdges.map((e) => {
              const a = placed.get(e.source_entity_id);
              const b = placed.get(e.target_entity_id);
              if (!a || !b) return null;
              const x = cls(extraClasses, e.id);
              const selected = selectedId === e.id;
              const hovered = hoverEdge === e.id;
              const pinned = x.has('pin');
              const dim = x.has('dim');
              const isPublic = e.org_id === PUBLIC_ORG;
              const active = selected || hovered || (neighbours?.edgeIds.has(e.id) ?? false);
              const muted = (neighbours && !neighbours.edgeIds.has(e.id)) || dim;
              // 车道：二次贝塞尔，控制点沿屏幕法线偏开；端点收进节点半径内，箭头不压在节点上
              const lane = lanes.get(e.id) ?? 0;
              const dx = b.x - a.x;
              const dy = b.y - a.y;
              const len = Math.hypot(dx, dy) || 1;
              const sign = e.source_entity_id < e.target_entity_id ? 1 : -1;
              const off = lane * 26 * sign;
              const cxp = (a.x + b.x) / 2 + (-dy / len) * off;
              const cyp = (a.y + b.y) / 2 + (dx / len) * off;
              const pull = (p: Projected, toward: { x: number; y: number }) => {
                const vx = toward.x - p.x;
                const vy = toward.y - p.y;
                const l = Math.hypot(vx, vy) || 1;
                const r = (R + 4) * p.scale;
                return { x: p.x + (vx / l) * r, y: p.y + (vy / l) * r };
              };
              const s = pull(a, { x: cxp, y: cyp });
              const tt = pull(b, { x: cxp, y: cyp });
              const d = `M${s.x.toFixed(1)} ${s.y.toFixed(1)} Q${cxp.toFixed(1)} ${cyp.toFixed(1)} ${tt.x.toFixed(1)} ${tt.y.toFixed(1)}`;
              const width = x.has('strength-strong') ? 3.4 : x.has('strength-mid') ? 2.2 : e.tier === 'TRUSTED' ? 2.4 : 1.6;
              const dash = x.has('strength-weak') ? '2 4' : e.tier === 'TRUSTED' ? undefined : '6 4';
              const color = selected ? '#faad14' : pinned ? '#1677ff' : isPublic ? PUBLIC_COLOR : 'var(--basira-graph-edge, #7a8699)';
              const marker = ontology?.isSymmetric(e.type) ? undefined : `url(#g3d-arrow-${selected ? 'sel' : pinned ? 'pin' : isPublic ? 'pub' : 'edge'})`;
              const opacity = dim ? 0.12 : muted ? 0.18 : depthDim((a.depth + b.depth) / 2, active) * (active ? 1 : 0.85);
              const lx = 0.25 * s.x + 0.5 * cxp + 0.25 * tt.x;
              const ly = 0.25 * s.y + 0.5 * cyp + 0.25 * tt.y;
              return (
                <g
                  key={e.id}
                  opacity={opacity}
                  style={{
                    cursor: 'pointer',
                    filter: dim ? 'grayscale(1)' : undefined,
                  }}
                  onMouseEnter={() => setHoverEdge(e.id)}
                  onMouseLeave={() => setHoverEdge((h) => (h === e.id ? null : h))}
                  onClick={() => props.onSelect?.({ kind: 'edge', id: e.id })}
                >
                  <path d={d} fill="none" stroke="transparent" strokeWidth={14} />
                  {(active || pinned) && !big && (
                    <path d={d} fill="none" style={{ stroke: color }} strokeWidth={width + 5} opacity={0.22} pointerEvents="none" />
                  )}
                  <path
                    d={d}
                    fill="none"
                    style={{ stroke: color }}
                    strokeWidth={selected ? width + 1.2 : width}
                    strokeDasharray={dash}
                    markerEnd={marker}
                    pointerEvents="none"
                  />
                  {(active || selected) && (
                    <text
                      x={lx}
                      y={ly - 5}
                      textAnchor="middle"
                      fontSize={10}
                      fontWeight={600}
                      pointerEvents="none"
                      style={{
                        fill: 'var(--basira-graph-label, #333)',
                        paintOrder: 'stroke',
                        stroke: 'var(--basira-canvas-bg, #fafbfc)',
                        strokeWidth: 3,
                      }}
                    >
                      {ontology?.relationName(e.type, lang) ?? e.type}
                    </text>
                  )}
                </g>
              );
            })}
          </g>
          <g>
            {order.map(([id, p]) => {
              const n = nodeById.get(id);
              if (!n) return null;
              const x = cls(extraClasses, id);
              const color = colorOf(n);
              const selected = selectedId === id;
              const isFocus = layout?.focus === id;
              const dim = x.has('dim');
              const pinned = x.has('pin');
              const active = selected || hover === id || (neighbours?.ids.has(id) ?? false);
              const muted = (neighbours && !neighbours.ids.has(id)) || dim;
              const opacity = dim ? 0.12 : muted ? 0.2 : depthDim(p.depth, active || isFocus);
              const r = isFocus ? R * 1.3 : R;
              // 对象多时，球背面的实体不显示名称（悬停、选中时仍显示），免得前后名称叠成一团
              const showLabel = active || isFocus || pinned || nodes.length <= 20 || (p.depth > -sphere * 0.25 && p.scale >= 0.7);
              const label = clip(n.label, 22);
              const lw = Math.min(180, label.length * 6.6 + 14);
              return (
                <g
                  key={id}
                  transform={`translate(${p.x.toFixed(1)} ${p.y.toFixed(1)}) scale(${p.scale.toFixed(3)})`}
                  opacity={opacity}
                  style={{
                    cursor: 'pointer',
                    filter: dim ? 'grayscale(1)' : undefined,
                  }}
                  onMouseEnter={() => setHover(id)}
                  onMouseLeave={() => setHover((h) => (h === id ? null : h))}
                  onClick={() => props.onSelect?.({ kind: 'node', id })}
                  onDoubleClick={() => props.onExpand?.(id)}
                >
                  <title>{`${n.label} · ${ontology?.typeName(n.type, lang) ?? n.type}`}</title>
                  {!big && <circle r={r * 2.5} fill={`url(#${gid(color)})`} opacity={active ? 1 : 0.6} pointerEvents="none" />}
                  <circle r={r + 6} fill="none" stroke={color} strokeWidth={active ? 1.5 : 1} opacity={active ? 0.75 : 0.3} pointerEvents="none" />
                  <circle
                    r={r}
                    fill="url(#g3d-body)"
                    stroke={color}
                    strokeWidth={n.tier === 'TRUSTED' ? 3 : 2}
                    strokeDasharray={n.tier === 'TRUSTED' ? undefined : '4 2'}
                  />
                  <path
                    d={`M ${-r * 0.92} ${-r * 0.36} A ${r} ${r} 0 0 1 ${r * 0.36} ${-r * 0.92}`}
                    fill="none"
                    stroke="#fff"
                    strokeOpacity={0.45}
                    strokeWidth={1.2}
                    strokeLinecap="round"
                    pointerEvents="none"
                  />
                  <text textAnchor="middle" dominantBaseline="central" fontSize={r * 0.95} pointerEvents="none">
                    {ontology?.icon(n.type) ?? '●'}
                  </text>
                  {selected && <circle r={r + 4} fill="none" stroke="#faad14" strokeWidth={3} pointerEvents="none" />}
                  {pinned && <circle r={r + 8} fill="none" stroke="#1677ff" strokeWidth={2} strokeDasharray="1 0" pointerEvents="none" />}
                  {isFocus && (
                    <g pointerEvents="none" style={{ stroke: 'var(--basira-graph-label, #333)' }} fill="none" strokeWidth={1.4}>
                      {[
                        [-1, -1],
                        [1, -1],
                        [-1, 1],
                        [1, 1],
                      ].map(([sx, sy]) => (
                        <path
                          key={`${sx}${sy}`}
                          d={`M ${sx * (r + 5)} ${sy * (r + 12)} L ${sx * (r + 5)} ${sy * (r + 5)} L ${sx * (r + 12)} ${sy * (r + 5)}`}
                        />
                      ))}
                    </g>
                  )}
                  {showLabel && (
                    <>
                      <rect
                        x={-lw / 2}
                        y={r + 7}
                        width={lw}
                        height={16}
                        rx={2}
                        style={{
                          fill: 'var(--basira-graph3d-pill, rgba(255,255,255,0.92))',
                          stroke: 'var(--basira-graph3d-shell, #b8c2cc)',
                        }}
                        strokeWidth={0.6}
                        pointerEvents="none"
                      />
                      <rect x={-lw / 2} y={r + 7} width={2} height={16} fill={color} pointerEvents="none" />
                      <text
                        y={r + 18.5}
                        textAnchor="middle"
                        fontSize={11}
                        direction={/[\u0600-\u06FF]/.test(label) ? 'rtl' : undefined}
                        style={{ fill: 'var(--basira-graph-label, #333)' }}
                        pointerEvents="none"
                      >
                        {label}
                      </text>
                    </>
                  )}
                </g>
              );
            })}
          </g>
        </svg>
      )}
      <div
        style={{
          position: 'absolute',
          insetInlineStart: 8,
          bottom: 8,
          display: 'flex',
          gap: 4,
        }}
      >
        {[
          {
            k: 'zoomIn',
            f: () => setCamera((c) => ({ ...c, k: clampZoom(c.k * 1.2) })),
            s: '+',
          },
          {
            k: 'zoomOut',
            f: () => setCamera((c) => ({ ...c, k: clampZoom(c.k / 1.2) })),
            s: '−',
          },
          {
            k: 'resetView',
            f: () => {
              cancelAnimationFrame(spin.current);
              setCamera(DEFAULT_CAMERA);
            },
            s: '⟲',
          },
        ].map((b) => (
          <button
            key={b.k}
            type="button"
            title={t(`graph.${b.k}`)}
            aria-label={t(`graph.${b.k}`)}
            onClick={b.f}
            style={{
              width: 26,
              height: 26,
              lineHeight: '22px',
              padding: 0,
              borderRadius: 4,
              cursor: 'pointer',
              border: '1px solid var(--basira-graph3d-shell, #b8c2cc)',
              background: 'var(--basira-graph3d-pill, rgba(255,255,255,0.92))',
              color: 'var(--basira-graph-label, #333)',
            }}
          >
            {b.s}
          </button>
        ))}
        <span
          style={{
            alignSelf: 'center',
            fontSize: 11,
            color: 'var(--basira-text-muted, #666)',
            marginInlineStart: 6,
          }}
        >
          {t('graph.hint')}
        </span>
      </div>
    </div>
  );
}
