import { ConditionError, coveredHours, FIELDS, toCondition, toUi } from './rules';

describe('rule conditions', () => {
  it('与后端白名单一致', () => {
    expect(Object.keys(FIELDS.content)).toContain('watchlist_hit');
    expect(FIELDS.track_anomaly.gap_minutes).toEqual(['eq', 'ne', 'gt', 'lt']);
    expect(FIELDS.geofence.position).toEqual(['within_km', 'within_polygon']);
  });

  it('各种值的转换与往返', () => {
    expect(toCondition({ field: 'position', op: 'within_km', value: '24.5, 54.3', radius_km: 20 })).toEqual({
      field: 'position', op: 'within_km', value: { lat: 24.5, lng: 54.3 }, radius_km: 20,
    });
    const poly = toCondition({ field: 'position', op: 'within_polygon', value: '54,24; 55,24; 55,25' });
    expect(poly.value).toEqual([[54, 24], [55, 24], [55, 25]]);
    expect(toUi(poly).value).toBe('54, 24; 55, 24; 55, 25');
    expect(toCondition({ field: 'language', op: 'in', value: 'ar，en, ru' }).value).toEqual(['ar', 'en', 'ru']);
    expect(toCondition({ field: 'altitude_ft', op: 'gt', value: '30000' }).value).toBe(30000);
    expect(toCondition({ field: 'watchlist_hit', op: 'eq', value: '' }).value).toBe(true);
    // 身份核对的布尔字段（地理围栏、航迹异常都有）
    expect(FIELDS.geofence.identity_mismatch).toEqual(['eq']);
    expect(FIELDS.track_anomaly.reg_country).toEqual(['eq', 'ne', 'in']);
    expect(toCondition({ field: 'callsign_changed', op: 'eq', value: 'false' }).value).toBe(false);
    expect(toUi(toCondition({ field: 'identity_mismatch', op: 'eq', value: 'true' })).value).toBe('true');
    expect(toCondition({ field: 'reg_country', op: 'in', value: 'IR, IL' }).value).toEqual(['IR', 'IL']);
  });

  it('值不合法时报错', () => {
    expect(() => toCondition({ field: 'position', op: 'within_km', value: '95, 10', radius_km: 5 })).toThrow(ConditionError);
    expect(() => toCondition({ field: 'position', op: 'within_km', value: '20, 10' })).toThrow(ConditionError);
    expect(() => toCondition({ field: 'position', op: 'within_polygon', value: '1,2; 3,4' })).toThrow(ConditionError);
    expect(() => toCondition({ field: 'altitude_ft', op: 'gt', value: 'high' })).toThrow(ConditionError);
    expect(() => toCondition({ field: 'text', op: 'contains', value: '  ' })).toThrow(ConditionError);
  });
});

describe('graph_pattern', () => {
  it('has a field whitelist that converts conditions', async () => {
    const { FIELDS, toCondition } = await import('./rules');
    expect(Object.keys(FIELDS.graph_pattern)).toContain('change');
    expect(toCondition({ field: 'change', op: 'eq', value: 'relation_created' })).toEqual({ field: 'change', op: 'eq', value: 'relation_created' });
    expect(toCondition({ field: 'entity_type', op: 'in', value: 'unit, ship' })).toEqual({ field: 'entity_type', op: 'in', value: ['unit', 'ship'] });
  });

  it('offers track kind and category as choices, multi-select for "in"', () => {
    expect(FIELDS.track_anomaly.category).toEqual(['eq', 'ne', 'in']);
    expect(FIELDS.geofence.category).toBeDefined();
    expect(toCondition({ field: 'category', op: 'in', value: ['military', 'tanker'] })).toEqual({ field: 'category', op: 'in', value: ['military', 'tanker'] });
    expect(toCondition({ field: 'track_kind', op: 'eq', value: 'VESSEL' })).toEqual({ field: 'track_kind', op: 'eq', value: 'VESSEL' });
    expect(toUi({ field: 'category', op: 'in', value: ['military'] }).value).toEqual(['military']);
    expect(toUi({ field: 'squawk', op: 'in', value: ['7500', '7700'] }).value).toBe('7500, 7700');
  });
});

describe('coveredHours', () => {
  it('rounds the covered period up to whole hours', () => {
    const now = Date.parse('2026-12-26T12:00:00Z');
    expect(coveredHours({ covered_from: '2026-12-26T09:10:00Z' }, now)).toBe(3);
    expect(coveredHours({ covered_from: '2026-12-26T11:59:00Z' }, now)).toBe(1);
    expect(coveredHours({}, now)).toBe(0);
  });
});
