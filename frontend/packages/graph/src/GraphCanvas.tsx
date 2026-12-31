import type { Entity, Relation } from '@basira/api';
import type { Ontology } from '@basira/ontology';
import cytoscape, { type Core, type LayoutOptions } from 'cytoscape';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Graph3D } from './Graph3D';
import { toElements } from './elements';

export type GraphLayout = 'cose' | 'breadthfirst' | 'circle';

export interface Selection {
  kind: 'node' | 'edge';
  id: string;
}

export interface GraphCanvasProps {
  nodes: Entity[];
  edges: Relation[];
  ontology: Ontology | null;
  lang: string;
  layout?: GraphLayout;
  height?: number | string;
  onExpand?: (nodeId: string) => void;
  onSelect?: (s: Selection | null) => void;
  /** 无障碍：画布的文字说明。 */
  ariaLabel?: string;
  /** 由页面选中的对象（如点击 AI 引用）：选中并移到画面中央。 */
  selectedId?: string | null;
  /**
   * 附加样式类（对象 ID → 空格分隔的类名），不重新布局：
   * strength-strong / strength-mid / strength-weak（关系的印证强度）、pin（钉选）、dim（淡化）。
   */
  extraClasses?: Record<string, string>;
  /** 立体 / 平面。不传时按用户上次的选择（默认立体），并显示切换按钮。 */
  view?: GraphView;
}

export type GraphView = '3d' | '2d';
const VIEW_KEY = 'basira.graph.view';

function savedView(): GraphView {
  try {
    return localStorage.getItem(VIEW_KEY) === '2d' ? '2d' : '3d';
  } catch {
    return '3d';
  }
}

/** 画布配色取自页面主题的 CSS 变量（Cytoscape 不能直接用 var()），取不到时用浅色默认值。 */
function themeColor(name: string, fallback: string): string {
  if (typeof document === 'undefined') return fallback;
  return getComputedStyle(document.documentElement).getPropertyValue(name).trim() || fallback;
}

const styleSheet = (): cytoscape.StylesheetJson => [
  {
    selector: 'node',
    style: {
      'background-color': 'data(color)',
      label: 'data(label)',
      'font-size': 11,
      'text-valign': 'bottom',
      'text-margin-y': 4,
      'text-wrap': 'ellipsis',
      'text-max-width': '140px',
      width: 26,
      height: 26,
      'border-width': 2,
      'border-color': themeColor('--basira-graph-border', '#333'),
      color: themeColor('--basira-graph-label', '#333'),
    },
  },
  {
    selector: 'node.candidate',
    style: { 'border-style': 'dashed', 'background-opacity': 0.75 },
  },
  {
    selector: 'node.trusted',
    style: { 'border-style': 'solid', 'border-width': 3 },
  },
  {
    selector: 'node.public',
    style: { shape: 'round-hexagon', 'border-color': '#8e44ad' },
  },
  {
    selector: 'node:selected',
    style: { 'border-color': '#faad14', 'border-width': 4 },
  },
  {
    selector: 'edge',
    style: {
      width: 1.6,
      'curve-style': 'bezier',
      'target-arrow-shape': 'triangle',
      label: 'data(label)',
      'font-size': 9,
      'text-rotation': 'autorotate',
      'text-background-color': themeColor('--basira-canvas-bg', '#fafbfc'),
      'text-background-opacity': 0.9,
      'text-background-padding': '2px',
      'line-color': themeColor('--basira-graph-edge', '#7a8699'),
      'target-arrow-color': themeColor('--basira-graph-edge', '#7a8699'),
      color: themeColor('--basira-graph-label', '#333'),
    },
  },
  { selector: 'edge.candidate', style: { 'line-style': 'dashed' } },
  { selector: 'edge.trusted', style: { 'line-style': 'solid', width: 2.4 } },
  {
    selector: 'edge.public',
    style: { 'line-color': '#8e44ad', 'target-arrow-color': '#8e44ad' },
  },
  { selector: 'edge.symmetric', style: { 'target-arrow-shape': 'none' } },
  { selector: 'edge.strength-strong', style: { width: 3.4 } },
  { selector: 'edge.strength-mid', style: { width: 2.2 } },
  { selector: 'edge.strength-weak', style: { 'line-style': 'dotted' } },
  {
    selector: 'node.pin',
    style: {
      'border-color': '#1677ff',
      'border-width': 4,
      'border-style': 'double',
    },
  },
  {
    selector: 'edge.pin',
    style: { 'line-color': '#1677ff', 'target-arrow-color': '#1677ff' },
  },
  { selector: '.dim', style: { opacity: 0.18 } },
  {
    selector: 'edge:selected',
    style: {
      'line-color': '#faad14',
      'target-arrow-color': '#faad14',
      width: 3,
    },
  },
];

function layoutOptions(name: GraphLayout): LayoutOptions {
  if (name === 'breadthfirst')
    return {
      name,
      directed: true,
      padding: 20,
      animate: false,
    } as LayoutOptions;
  if (name === 'circle') return { name, padding: 20, animate: false } as LayoutOptions;
  return {
    name: 'cose',
    animate: false,
    padding: 20,
    nodeRepulsion: () => 9000,
  } as LayoutOptions;
}

/**
 * 图谱画布：立体视图（Graph3D，默认）或平面视图（Cytoscape），右上角切换，选择记在本机。
 */
export function GraphCanvas(props: GraphCanvasProps) {
  const { t } = useTranslation('common');
  const [chosen, setChosen] = useState<GraphView>(savedView);
  const view = props.view ?? chosen;
  const pick = (v: GraphView) => {
    setChosen(v);
    try {
      localStorage.setItem(VIEW_KEY, v);
    } catch {
      /* 本机存储不可用时只在本次生效 */
    }
  };
  return (
    <div style={{ position: 'relative' }}>
      {view === '3d' ? <Graph3D {...props} /> : <FlatGraph {...props} />}
      {!props.view && (
        <div
          role="group"
          aria-label={t('graph.view')}
          style={{
            position: 'absolute',
            top: 8,
            insetInlineEnd: 8,
            display: 'flex',
            zIndex: 2,
          }}
        >
          {(['3d', '2d'] as const).map((v) => (
            <button
              key={v}
              type="button"
              aria-pressed={view === v}
              onClick={() => pick(v)}
              style={{
                padding: '2px 10px',
                fontSize: 12,
                cursor: 'pointer',
                border: '1px solid var(--basira-graph3d-shell, #b8c2cc)',
                marginInlineStart: v === '2d' ? -1 : 0,
                borderRadius: v === '3d' ? '4px 0 0 4px' : '0 4px 4px 0',
                background: view === v ? 'var(--basira-graph-edge, #7a8699)' : 'var(--basira-graph3d-pill, rgba(255,255,255,0.92))',
                color: view === v ? 'var(--basira-canvas-bg, #fff)' : 'var(--basira-graph-label, #333)',
              }}
            >
              {t(v === '3d' ? 'graph.view3d' : 'graph.view2d')}
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

/**
 * 平面图谱画布。画布在 RTL 下不镜像（F6），容器固定 dir="ltr"。
 * 双击节点展开；用户拖动过的节点在本次会话中保持位置（新增元素布局时不移动它们）。
 */
function FlatGraph(props: GraphCanvasProps) {
  const ref = useRef<HTMLDivElement>(null);
  const cyRef = useRef<Core | null>(null);
  const cb = useRef(props);
  cb.current = props;

  useEffect(() => {
    if (!ref.current) return;
    const cy = cytoscape({
      container: ref.current,
      style: styleSheet(),
      wheelSensitivity: 0.3,
      minZoom: 0.1,
      maxZoom: 4,
    });
    cyRef.current = cy;
    cy.on('dbltap', 'node', (e) => cb.current.onExpand?.(e.target.id()));
    cy.on('tap', 'node', (e) => cb.current.onSelect?.({ kind: 'node', id: e.target.id() }));
    cy.on('tap', 'edge', (e) => cb.current.onSelect?.({ kind: 'edge', id: e.target.id() }));
    cy.on('tap', (e) => {
      if (e.target === cy) cb.current.onSelect?.(null);
    });
    cy.on('dragfree', 'node', (e) => e.target.data('pinned', true));
    return () => {
      cy.destroy();
      cyRef.current = null;
    };
  }, []);

  useEffect(() => {
    const cy = cyRef.current;
    if (!cy) return;
    const els = toElements(props.nodes, props.edges, props.ontology, props.lang);
    const wanted = new Set(els.map((e) => e.data.id as string));
    cy.batch(() => {
      cy.elements().forEach((el) => {
        if (!wanted.has(el.id())) el.remove();
      });
      for (const e of els) {
        const cur = cy.getElementById(e.data.id as string);
        if (cur.nonempty()) {
          cur.data({ ...cur.data(), ...e.data });
          cur.classes(e.classes);
        } else {
          cy.add({ group: e.group, data: e.data, classes: e.classes });
        }
      }
    });
    const free = cy.elements().filter((el) => !(el.isNode() && el.data('pinned')));
    free.layout(layoutOptions(props.layout ?? 'cose')).run();
  }, [props.nodes, props.edges, props.ontology, props.lang, props.layout]);

  // 附加样式类：元素更新时上面的 effect 会重置类名，这里在其后重新加上（不重新布局）
  const applied = useRef<Record<string, string>>({});
  useEffect(() => {
    const cy = cyRef.current;
    if (!cy) return;
    const next = props.extraClasses ?? {};
    cy.batch(() => {
      for (const [id, cls] of Object.entries(applied.current)) {
        if (next[id] !== cls) cy.getElementById(id).removeClass(cls);
      }
      for (const [id, cls] of Object.entries(next)) cy.getElementById(id).addClass(cls);
    });
    applied.current = next;
  }, [props.extraClasses, props.nodes, props.edges, props.ontology, props.lang, props.layout]);

  useEffect(() => {
    const cy = cyRef.current;
    if (!cy || props.selectedId === undefined) return;
    const el = props.selectedId ? cy.getElementById(props.selectedId) : null;
    // 用户在画布上点选的已经是选中状态：不重复处理，也不移动画面
    if (el?.nonempty() && el.selected() && cy.elements(':selected').length === 1) return;
    cy.elements(':selected').unselect();
    if (el?.nonempty()) {
      el.select();
      cy.animate({ center: { eles: el }, duration: 250 });
    }
  }, [props.selectedId, props.nodes, props.edges]);

  return (
    <div
      ref={ref}
      dir="ltr"
      role="img"
      aria-label={props.ariaLabel}
      style={{
        width: '100%',
        height: props.height ?? 560,
        background: 'var(--basira-canvas-bg, #fafbfc)',
        borderRadius: 'var(--basira-canvas-radius, 6px)',
      }}
    />
  );
}
