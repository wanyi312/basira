import { currentToken } from '@basira/api';
import type maplibregl from 'maplibre-gl';

/** 态势地图的底图、字形经信源服务代理（态势总览、规则区域选择、关注范围预览共用）。 */
export const S = '/api/source/situation';

export interface SituationConfig {
  tiles: boolean;
  glyphs: boolean;
  tile_max_zoom: number;
  attribution: string;
  feed: boolean;
  feed_layers: string[];
  feed_ok_at?: string | null;
  feed_error?: string | null;
}

/** 地图请求（瓦片、字形）都经网关到信源服务，第三方库发出的请求自行加上令牌。 */
export function transformRequest(url: string): maplibregl.RequestParameters {
  const token = currentToken();
  if (token && url.startsWith(`${window.location.origin}/api/`)) return { url, headers: { Authorization: `Bearer ${token}` } };
  return { url };
}

export function styleOf(cfg: SituationConfig | undefined): maplibregl.StyleSpecification {
  const origin = window.location.origin;
  const style: maplibregl.StyleSpecification = {
    version: 8,
    sources: {},
    layers: [{ id: 'bg', type: 'background', paint: { 'background-color': '#05090d' } }],
  };
  if (cfg?.glyphs) style.glyphs = `${origin}${S}/glyphs/{fontstack}/{range}.pbf`;
  if (cfg?.tiles) {
    style.sources.base = {
      type: 'raster',
      tiles: [`${origin}${S}/tiles/{z}/{x}/{y}.png`],
      tileSize: 256,
      maxzoom: cfg.tile_max_zoom || 17,
      attribution: cfg.attribution || undefined,
    };
    style.layers.push({ id: 'base', type: 'raster', source: 'base', paint: { 'raster-opacity': 0.92 } });
  }
  return style;
}

