import { Ontology } from './model';

const o = new Ontology({
  version: 3,
  entity_types: [
    { code: 'platform', names: { zh: '平台', en: 'Platform' }, abstract: true, properties: [] },
    {
      code: 'vessel',
      parent: 'platform',
      names: { zh: '船舶', en: 'Vessel', ar: 'سفينة' },
      properties: [
        { code: 'mmsi', names: { en: 'MMSI' }, data_type: 'IDENTIFIER', strong_identifier: true },
        { code: 'flag', names: { en: 'Flag' }, data_type: 'ENUM', enum_values: ['CN', 'IR'] },
        { code: 'flag_state', names: { en: 'Flag state' }, data_type: 'TEXT', format: 'country', pattern: '[A-Z]{2}' },
        {
          code: 'vessel_type',
          names: { en: 'Vessel type' },
          data_type: 'ENUM',
          enum_values: ['tanker', 'tug'],
          enum_names: { tanker: { zh: '油轮', en: 'Tanker', ar: 'ناقلة' } },
        },
      ],
    },
    { code: 'warship', parent: 'vessel', names: { zh: '军舰' }, properties: [{ code: 'hull', names: { en: 'Hull' }, data_type: 'TEXT' }] },
    { code: 'person', names: { zh: '人员' }, properties: [] },
  ],
  relation_types: [
    { code: 'communicates_with', names: { zh: '通联' }, subject_types: [], object_types: [], symmetric: true },
  ],
});

describe('Ontology', () => {
  it('子类型继承父类型的颜色和强识别码', () => {
    expect(o.color('warship')).toBe(o.color('platform'));
    expect(o.color('person')).not.toBe(o.color('platform'));
    expect([...o.strongIdentifiers('warship')]).toEqual(['mmsi']);
    expect(o.propertyName('warship', 'mmsi', 'zh-CN')).toBe('MMSI');
  });

  it('可录入的属性含继承，不含强识别码', () => {
    expect(o.properties('warship').map((p) => p.code)).toEqual(['flag', 'flag_state', 'vessel_type', 'hull']);
    expect(o.properties('person')).toEqual([]);
  });

  it('选择父类型时包含所有子类型', () => {
    expect(o.descendants('platform').sort()).toEqual(['platform', 'vessel', 'warship']);
    expect(o.ancestors('warship')).toEqual(['warship', 'vessel', 'platform']);
  });

  it('名称按界面语言，缺失时回退', () => {
    expect(o.typeName('vessel', 'ar')).toBe('سفينة');
    expect(o.typeName('warship', 'en')).toBe('军舰');
    expect(o.typeName('unknown', 'en')).toBe('unknown');
    expect(o.isSymmetric('communicates_with')).toBe(true);
  });

  it('属性值显示：枚举取三语名称，国家代码显示国名', () => {
    expect(o.propertyValue('warship', 'vessel_type', 'tanker', 'zh-CN')).toBe('油轮');
    expect(o.propertyValue('warship', 'vessel_type', 'tanker', 'ar')).toBe('ناقلة');
    expect(o.propertyValue('warship', 'vessel_type', 'tug', 'en')).toBe('tug');
    expect(o.propertyValue('vessel', 'flag_state', 'IR', 'en')).toBe('Iran (IR)');
    expect(o.propertyValue('vessel', 'flag_state', 'Iran', 'en')).toBe('Iran');
    expect(o.propertyValue('vessel', 'hull', 12, 'en')).toBe('12');
    expect(o.propertyValue('vessel', 'flag', { a: 1 }, 'en')).toBe('{"a":1}');
  });
});
