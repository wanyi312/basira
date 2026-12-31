/**
 * 态势地图的公开图层（数据由信源服务从态势聚合服务取得，《信源服务详细设计》第 13 章）。
 * 图层目录与演示系统一致（48 个，10 组；默认显示哪些也与演示系统相同），另加本系统航迹。
 * {@code keys} 是聚合服务返回数据中的字段路径；{@code feed} 是聚合服务上控制该图层的开关名——
 * 信源服务开启了其中任意一个时图层可用；没有开关名的随态势服务可用而可用。
 */

export type MarkerIcon =
  | 'aircraft'
  | 'vessel'
  | 'satellite'
  | 'person'
  | 'radio'
  | 'incident'
  | 'building'
  | 'camera'
  | 'train'
  | 'fire'
  | 'target'
  | 'cyber';

export type LayerGroup =
  | 'own'
  | 'aviation'
  | 'maritime'
  | 'space'
  | 'signals'
  | 'sensors'
  | 'hazards'
  | 'bio'
  | 'events'
  | 'facilities'
  | 'cyber';

/** 本部署有意不开启的原因：加载外部图片或音频（浏览器会直连外部地址）、需加入公共网络、本系统还没有这类数据。 */
export type BlockedReason = 'external' | 'mesh' | 'notYet';

export interface LayerDef {
  id: string;
  group: LayerGroup;
  /** 数据字段路径（可以是 a.b 形式）。 */
  keys: string[];
  /** 聚合服务上的开关名，任意一个开启即可用。 */
  feed: string[];
  icon: MarkerIcon;
  color: string;
  defaultVisible: boolean;
  /** 按航向旋转图标，并按航速外推位置。 */
  moving?: boolean;
  /** 按字段值筛选（例如同一数据中的矛盾与关联）。 */
  match?: { fields: string[]; values: string[]; exclude?: boolean };
  maxPoints?: number;
  /** 本系统自己的数据（不经态势聚合服务）。 */
  own?: boolean;
  /** 外推上限（秒），默认 65。 */
  extrapolateSeconds?: number;
  /** 本部署不开启（在图层面板中列出并注明原因）。 */
  blocked?: BlockedReason;
  /** 只按航向旋转图标，不外推（与演示系统相同：卫星）。 */
  rotate?: boolean;
  /** 本组织叠加层（不是数据图层，只在图层面板中控制显示）。 */
  overlay?: boolean;
}

export const LAYER_GROUPS: LayerGroup[] = [
  'own', 'aviation', 'maritime', 'space', 'signals', 'sensors', 'hazards', 'bio', 'events', 'facilities', 'cyber',
];

const SHIPS = ['ships_military', 'ships_cargo', 'ships_civilian', 'ships_passenger', 'ships_tracked_yachts'];

export const LAYERS: LayerDef[] = [
  // 航空
  { id: 'commercial_aircraft', group: 'aviation', keys: ['commercial_flights'], feed: ['flights'], icon: 'aircraft', color: '#0891b2', defaultVisible: true, moving: true },
  { id: 'private_aircraft', group: 'aviation', keys: ['private_flights'], feed: ['private'], icon: 'aircraft', color: '#9B59B6', defaultVisible: true, moving: true },
  { id: 'private_jets', group: 'aviation', keys: ['private_jets'], feed: ['jets'], icon: 'aircraft', color: '#9B59B6', defaultVisible: true, moving: true },
  { id: 'military_aircraft', group: 'aviation', keys: ['military_flights'], feed: ['military'], icon: 'aircraft', color: '#f59e0b', defaultVisible: true, moving: true },
  { id: 'tracked_aircraft', group: 'aviation', keys: ['tracked_flights'], feed: ['tracked'], icon: 'target', color: '#FF1493', defaultVisible: true, moving: true },
  { id: 'uavs', group: 'aviation', keys: ['uavs'], feed: ['military'], icon: 'aircraft', color: '#ff3b6b', defaultVisible: true, moving: true },
  { id: 'gps_jamming', group: 'aviation', keys: ['gps_jamming'], feed: ['gps_jamming'], icon: 'radio', color: '#f0a33a', defaultVisible: true },
  // 海事
  { id: 'vessels', group: 'maritime', keys: ['ships'], feed: SHIPS, icon: 'vessel', color: '#3ecf8e', defaultVisible: true, moving: true },
  { id: 'fishing_activity', group: 'maritime', keys: ['fishing_activity'], feed: ['fishing_activity'], icon: 'vessel', color: '#7fd6b5', defaultVisible: true, moving: true },
  // 空间
  { id: 'satellites', group: 'space', keys: ['satellites'], feed: ['satellites'], icon: 'satellite', color: '#8fd3ff', defaultVisible: true, maxPoints: 400, rotate: true },
  { id: 'tinygs_satellites', group: 'space', keys: ['tinygs_satellites'], feed: ['tinygs'], icon: 'satellite', color: '#9be3c3', defaultVisible: false },
  { id: 'viirs_change', group: 'space', keys: ['viirs_change_nodes'], feed: ['viirs_nightlights'], icon: 'incident', color: '#c9b36b', defaultVisible: false },
  // 音频与信号
  { id: 'geo_audio', group: 'signals', keys: ['geo_audio'], feed: [], icon: 'person', color: '#f0a33a', defaultVisible: true, blocked: 'notYet' },
  { id: 'scanners', group: 'signals', keys: ['scanners'], feed: ['scanners'], icon: 'person', color: '#f0c43a', defaultVisible: true, blocked: 'external' },
  { id: 'kiwisdr', group: 'signals', keys: ['kiwisdr'], feed: ['kiwisdr'], icon: 'radio', color: '#c9a5ff', defaultVisible: true },
  { id: 'psk_reporter', group: 'signals', keys: ['psk_reporter'], feed: ['psk_reporter'], icon: 'radio', color: '#a7b4ff', defaultVisible: false },
  { id: 'satnogs', group: 'signals', keys: ['satnogs_stations'], feed: ['satnogs'], icon: 'radio', color: '#7fb8c9', defaultVisible: true },
  { id: 'satnogs_observations', group: 'signals', keys: ['satnogs_observations'], feed: ['satnogs'], icon: 'satellite', color: '#98adab', defaultVisible: false },
  { id: 'meshtastic', group: 'signals', keys: ['sigint'], feed: ['sigint_meshtastic'], icon: 'radio', color: '#3ecf8e', defaultVisible: true, blocked: 'mesh', match: { fields: ['type', 'source', 'protocol'], values: ['meshtastic', 'lora'] } },
  { id: 'aprs', group: 'signals', keys: ['sigint'], feed: ['sigint_aprs'], icon: 'radio', color: '#d6b25e', defaultVisible: true, blocked: 'mesh', match: { fields: ['type', 'source', 'protocol'], values: ['aprs', 'js8'] } },
  // 传感器
  { id: 'cctv', group: 'sensors', keys: ['cctv'], feed: ['cctv'], icon: 'camera', color: '#9be3c3', defaultVisible: false, blocked: 'external' },
  // 灾害与环境
  { id: 'earthquakes', group: 'hazards', keys: ['earthquakes'], feed: ['earthquakes'], icon: 'incident', color: '#f0a33a', defaultVisible: true },
  { id: 'firms_fires', group: 'hazards', keys: ['firms_fires'], feed: ['firms'], icon: 'fire', color: '#ff6b3d', defaultVisible: false, maxPoints: 2000 },
  { id: 'regional_alerts', group: 'hazards', keys: ['ukraine_alerts'], feed: ['ukraine_alerts'], icon: 'incident', color: '#ff3b6b', defaultVisible: true },
  { id: 'weather_alerts', group: 'hazards', keys: ['weather_alerts'], feed: ['weather_alerts'], icon: 'incident', color: '#f0d43a', defaultVisible: true },
  { id: 'air_quality', group: 'hazards', keys: ['air_quality'], feed: ['air_quality'], icon: 'incident', color: '#c9b36b', defaultVisible: true },
  { id: 'volcanoes', group: 'hazards', keys: ['volcanoes'], feed: ['volcanoes'], icon: 'fire', color: '#ff8a3d', defaultVisible: true },
  { id: 'uap_sightings', group: 'hazards', keys: ['uap_sightings'], feed: ['uap_sightings'], icon: 'target', color: '#b9a5ff', defaultVisible: true },
  // 生物监测
  { id: 'wastewater', group: 'bio', keys: ['wastewater'], feed: ['wastewater'], icon: 'building', color: '#9be3c3', defaultVisible: true },
  // 事件与分析
  { id: 'liveuamap', group: 'events', keys: ['liveuamap'], feed: ['global_incidents'], icon: 'incident', color: '#ff5d5d', defaultVisible: true },
  { id: 'news', group: 'events', keys: ['news'], feed: [], icon: 'incident', color: '#5ea8ff', defaultVisible: true },
  { id: 'gdelt', group: 'events', keys: ['gdelt'], feed: ['global_incidents'], icon: 'incident', color: '#f0a33a', defaultVisible: true },
  { id: 'telegram_osint', group: 'events', keys: ['telegram_osint.posts'], feed: ['telegram_osint'], icon: 'incident', color: '#69b7ff', defaultVisible: true },
  { id: 'crowdthreat', group: 'events', keys: ['crowdthreat'], feed: ['crowdthreat'], icon: 'target', color: '#ff7a7a', defaultVisible: false },
  { id: 'correlations', group: 'events', keys: ['correlations'], feed: ['correlations'], icon: 'target', color: '#3ecf8e', defaultVisible: true, match: { fields: ['type'], values: ['contradiction'], exclude: true } },
  { id: 'contradictions', group: 'events', keys: ['correlations'], feed: ['contradictions', 'correlations'], icon: 'target', color: '#ff5d5d', defaultVisible: true, match: { fields: ['type'], values: ['contradiction'] } },
  { id: 'gt_risk', group: 'events', keys: ['gt_risk.clusters', 'gt_risk.heatmap.features'], feed: ['gt_risk'], icon: 'target', color: '#ff3b6b', defaultVisible: false },
  // 设施与交通
  { id: 'airports', group: 'facilities', keys: ['airports'], feed: [], icon: 'building', color: '#9aa4b2', defaultVisible: false },
  { id: 'datacenters', group: 'facilities', keys: ['datacenters'], feed: ['datacenters'], icon: 'building', color: '#5ea8ff', defaultVisible: false },
  { id: 'military_bases', group: 'facilities', keys: ['military_bases'], feed: ['military_bases'], icon: 'building', color: '#ff7a7a', defaultVisible: true },
  { id: 'power_plants', group: 'facilities', keys: ['power_plants'], feed: ['power_plants'], icon: 'building', color: '#f0a33a', defaultVisible: false },
  { id: 'trains', group: 'facilities', keys: ['trains'], feed: [], icon: 'train', color: '#a7b4ff', defaultVisible: false, moving: true },
  { id: 'traffic', group: 'facilities', keys: ['traffic'], feed: [], icon: 'train', color: '#c9b36b', defaultVisible: false, moving: true },
  { id: 'road_corridors', group: 'facilities', keys: ['road_corridor_trends.corridors'], feed: ['road_corridor_trends'], icon: 'train', color: '#98adab', defaultVisible: false },
  // 网络与供应链
  { id: 'internet_outages', group: 'cyber', keys: ['internet_outages'], feed: ['internet_outages'], icon: 'cyber', color: '#ff5d5d', defaultVisible: true },
  { id: 'malware_c2', group: 'cyber', keys: ['malware_threats.threats'], feed: ['malware_c2'], icon: 'cyber', color: '#ff3b6b', defaultVisible: false },
  { id: 'cyber_threats', group: 'cyber', keys: ['cyber_threats.threats'], feed: ['cyber_threats'], icon: 'cyber', color: '#f0a33a', defaultVisible: false },
  { id: 'supply_chain', group: 'cyber', keys: ['scm_suppliers.suppliers'], feed: ['scm_suppliers'], icon: 'building', color: '#c9b36b', defaultVisible: false },
];

/** 本组织告警的位置和重点目标近 2 小时航迹。演示系统首页地图上没有这些叠加层，默认不显示，可在图层面板中打开；告警流中的“定位”照常可用。 */
export const OWN_ALERTS: LayerDef = {
  id: 'own_alerts', group: 'own', keys: [], feed: [], icon: 'target', color: '#ff5d5d', defaultVisible: false, own: true, overlay: true,
};

export type LayerState = 'on' | 'off' | 'blocked';

/** 图层在本部署中的状态：blocked（有意不开启）、off（信源服务没有开启对应开关）、on。 */
export function layerState(l: LayerDef, feedLayers: string[]): LayerState {
  if (l.blocked) return 'blocked';
  if (l.own || l.feed.length === 0) return 'on';
  const on = new Set(feedLayers);
  return l.feed.some((f) => on.has(f)) ? 'on' : 'off';
}

/** 可用的公开图层（态势服务已开启的）。 */
export function availableLayers(feedLayers: string[]): LayerDef[] {
  return LAYERS.filter((l) => layerState(l, feedLayers) === 'on');
}

/** fast 档：位置变化快的图层（约 30 秒一次）；其余在 slow 档（约 2 分钟一次）。取数时两档都查，这里只是首选。 */
export const FAST_KEYS = new Set([
  'commercial_flights', 'military_flights', 'private_flights', 'private_jets', 'tracked_flights', 'ships', 'uavs', 'liveuamap',
  'gps_jamming', 'satellites', 'trains', 'sigint', 'fishing_activity', 'traffic',
]);
