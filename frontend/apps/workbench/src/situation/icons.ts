import type maplibregl from 'maplibre-gl';
import type { LayerDef } from './layers';

/**
 * 地图标记图案，与演示系统一致（演示系统取自 Shadowbroker 的图标集）：
 * 航空器按类型分外形和颜色，船只、卫星、无线电、摄像头、火点、列车、设施各有图案，其他事件类用黄色警示三角；
 * 军事基地显示所属国家的旗帜。图案是彩色的（不是 SDF），不再按图层颜色着色。
 */

/** 机头朝上的飞机轮廓（24×24）。 */
const PLANE = 'M21 16v-2l-8-5V3.5c0-.83-.67-1.5-1.5-1.5S10 2.67 10 3.5V9l-8 5v2l8-2.5V19l-2 1.5V22l3.5-1 3.5 1v-1.5L13 19v-5.5l8 2.5z';
const AIRLINER =
  'M12 2C11.2 2 10.5 2.8 10.5 3.5V8.5L3 13V15L10.5 12.5V18L8 19.5V21L12 19.5L16 21V19.5L13.5 18V12.5L21 15V13L13.5 8.5V3.5C13.5 2.8 12.8 2 12 2Z M5.5 13.5L3.5 14.5 M18.5 13.5L20.5 14.5';
const BIZJET = 'M12 1.5C11.4 1.5 11 2 11 2.8V9L5 12.5V14L11 12V18.5L8.5 20V21.5L12 20.5L15.5 21.5V20L13 18.5V12L19 14V12.5L13 9V2.8C13 2 12.6 1.5 12 1.5Z';

/** 图层的标记图案（SVG）。 */
export function markerSvg(def: LayerDef): string {
  const svg = (w: number, h: number, body: string, attrs = '') =>
    `<svg xmlns="http://www.w3.org/2000/svg" width="${w}" height="${h}" viewBox="0 0 24 24" ${attrs}>${body}</svg>`;
  if (def.id === 'uavs') {
    return svg(20, 20, '<path d="M12 2L15 8H9L12 2Z"/><rect x="8" y="8" width="8" height="2"/><path d="M4 10L10 14H14L20 10V12L14 16H10L4 12V10Z"/><circle cx="12" cy="14" r="2" fill="red"/>', 'fill="orange" stroke="black"');
  }
  if (def.icon === 'aircraft' || def.id === 'tracked_aircraft') {
    // 图标颜色即图层颜色（演示系统的配色），尾迹、标签、聚合圆圈、图层面板色点都用同一颜色
    const fill = def.color;
    const path = def.id === 'private_jets' ? BIZJET : def.id === 'tracked_aircraft' ? PLANE : AIRLINER;
    const engines =
      path === AIRLINER
        ? `<circle cx="7" cy="12.5" r="1.2" fill="${fill}" stroke="black" stroke-width="0.5"/><circle cx="17" cy="12.5" r="1.2" fill="${fill}" stroke="black" stroke-width="0.5"/>`
        : '';
    return svg(20, 20, `<path d="${path}"/>${engines}`, `fill="${fill}" stroke="black"`);
  }
  switch (def.icon) {
    case 'vessel':
      return `<svg xmlns="http://www.w3.org/2000/svg" width="16" height="32" viewBox="0 0 24 24" fill="none"><path d="M6 22 L6 6 L12 2 L18 6 L18 22 Z" fill="${def.id === 'fishing_activity' ? '#14b8a6' : '#3b82f6'}" stroke="#000" stroke-width="1"/></svg>`;
    case 'satellite':
      return svg(24, 24, '<rect x="9" y="9" width="6" height="6" rx="1" fill="#aaa" stroke="#0a0e1a" stroke-width=".5"/><rect x="1" y="10" width="7" height="4" rx="1" fill="#aaa" opacity=".7"/><rect x="16" y="10" width="7" height="4" rx="1" fill="#aaa" opacity=".7"/><circle cx="12" cy="12" r="1.5" fill="#fff" opacity=".8"/>');
    case 'radio':
    case 'person':
      return svg(24, 24, '<line x1="12" y1="10" x2="12" y2="23" stroke-width="2"/><line x1="8" y1="23" x2="16" y2="23" stroke-width="2"/><circle cx="12" cy="9" r="2" fill="#f59e0b" stroke="none"/><path d="M8 6a5.5 5.5 0 0 1 8 0"/><path d="M5.5 3.5a9 9 0 0 1 13 0" opacity=".6"/>', 'fill="none" stroke="#f59e0b" stroke-width="1.5"');
    case 'camera':
      return svg(20, 20, '<path d="M16.75 12h3.632a1 1 0 0 1 .894 1.447l-2.034 4.069a1 1 0 0 1-.894.553H5.652a1 1 0 0 1-.894-.553L2.724 13.447A1 1 0 0 1 3.618 12h3.632M14 12V8a2 2 0 0 0-2-2h-4a2 2 0 0 0-2 2v4a4 4 0 1 0 8 0Z"/>', 'fill="none" stroke="cyan" stroke-width="2"');
    case 'fire':
      return `<svg xmlns="http://www.w3.org/2000/svg" width="18" height="18" viewBox="0 0 24 28"><path d="M12 1C12 1 9 5 8 8C7 11 5.5 13 5.5 16.5C5.5 20.5 8 23.5 12 23.5C16 23.5 18.5 20.5 18.5 16.5C18.5 13 17 11 16 8C15 5 12 1 12 1Z" fill="#ff8800" stroke="rgba(0,0,0,.7)"/><path d="M12 8C12 8 10.5 11 10.5 14.5C10.5 17.5 11 19.5 12 20C13 19.5 13.5 17.5 13.5 14.5C13.5 11 12 8 12 8Z" fill="#ffcc00"/></svg>`;
    case 'train':
      return `<svg xmlns="http://www.w3.org/2000/svg" width="18" height="18" viewBox="0 0 18 18"><rect x="3" y="4" width="12" height="9" rx="2" fill="#fff" stroke="#0a0e1a" stroke-width=".5"/><rect x="5" y="6" width="3" height="2.5" rx=".5" fill="#0a0e1a" opacity=".5"/><rect x="10" y="6" width="3" height="2.5" rx=".5" fill="#0a0e1a" opacity=".5"/><circle cx="6" cy="14.5" r="1.3" fill="#fff"/><circle cx="12" cy="14.5" r="1.3" fill="#fff"/></svg>`;
    case 'building':
      return svg(16, 16, '<rect x="3" y="3" width="18" height="6" rx="1" fill="#2e1065"/><rect x="3" y="11" width="18" height="6" rx="1" fill="#2e1065"/><circle cx="7" cy="6" r="1" fill="#a78bfa"/><circle cx="7" cy="14" r="1" fill="#a78bfa"/>', 'fill="none" stroke="#a78bfa" stroke-width="1.5"');
    default:
      return svg(20, 20, '<path d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3Z"/><path d="M12 9v4M12 17h.01"/>', 'fill="yellow" stroke="black"');
  }
}

export function markerName(layerId: string): string {
  return `basira-mk-${layerId}`;
}

/** 军事基地数据中的国家名 → 旗帜代码（与演示系统相同；没有对应的用 un）。 */
const COUNTRY_CODES: Record<string, string> = {
  'United States': 'US', China: 'CN', Russia: 'RU', 'United Kingdom': 'GB', India: 'IN', Japan: 'JP',
  Iran: 'IR', France: 'FR', Israel: 'IL', 'North Korea': 'KP', Pakistan: 'PK', Taiwan: 'CN', 'China Taiwan': 'CN', Italy: 'IT',
  Australia: 'AU', 'South Korea': 'KR', Germany: 'DE', Philippines: 'PH', Greece: 'GR', Netherlands: 'NL',
  Poland: 'PL', Spain: 'ES', Guam: 'US', Hawaii: 'US', BIOT: 'GB',
};

/** 军事基地的旗帜代码；国家名为空时返回 un。 */
export function flagCode(country: string): string {
  const c = country.trim();
  if (/^(china\s+)?taiwan$/i.test(c)) return 'cn';
  return (COUNTRY_CODES[c] ?? 'UN').toLowerCase();
}

export function flagName(code: string): string {
  return `basira-flag-${code}`;
}

const FLAG_CODES = ['un', ...new Set(Object.values(COUNTRY_CODES).map((c) => c.toLowerCase()))];

function flagEmoji(code: string): string {
  if (code === 'un') return '🏳️';
  return [...code.toUpperCase()].map((l) => String.fromCodePoint(127397 + l.charCodeAt(0))).join('');
}

function flagImage(code: string): ImageData | null {
  const canvas = document.createElement('canvas');
  canvas.width = 64;
  canvas.height = 48;
  const ctx = canvas.getContext('2d');
  if (!ctx) return null;
  ctx.fillStyle = 'rgba(10, 14, 20, 0.9)';
  ctx.beginPath();
  if (ctx.roundRect) ctx.roundRect(2, 2, 60, 44, 7);
  else ctx.rect(2, 2, 60, 44);
  ctx.fill();
  ctx.font = '36px "Apple Color Emoji", "Segoe UI Emoji", "Noto Color Emoji", sans-serif';
  ctx.textAlign = 'center';
  ctx.textBaseline = 'middle';
  ctx.fillText(flagEmoji(code), 32, 25);
  return ctx.getImageData(0, 0, 64, 48);
}

/** 按两倍分辨率栅格化 SVG 后加入地图（显示尺寸等于 SVG 的 width/height）。 */
function addSvg(map: maplibregl.Map, name: string, svg: string): void {
  const img = new Image();
  img.onload = () => {
    try {
      if (map.hasImage(name)) return;
      const w = (img.naturalWidth || 20) * 2;
      const h = (img.naturalHeight || 20) * 2;
      const canvas = document.createElement('canvas');
      canvas.width = w;
      canvas.height = h;
      const ctx = canvas.getContext('2d');
      if (!ctx) return;
      ctx.drawImage(img, 0, 0, w, h);
      map.addImage(name, ctx.getImageData(0, 0, w, h), { pixelRatio: 2 });
    } catch {
      /* 图片加载完成前地图已销毁 */
    }
  };
  img.src = `data:image/svg+xml;utf8,${encodeURIComponent(svg)}`;
}

export function addMarkers(map: maplibregl.Map, defs: LayerDef[]): void {
  for (const d of defs) {
    if (!map.hasImage(markerName(d.id))) addSvg(map, markerName(d.id), markerSvg(d));
  }
  if (defs.some((d) => d.id === 'military_bases')) {
    for (const code of FLAG_CODES) {
      if (map.hasImage(flagName(code))) continue;
      const img = flagImage(code);
      if (img) map.addImage(flagName(code), img, { pixelRatio: 2 });
    }
  }
}
