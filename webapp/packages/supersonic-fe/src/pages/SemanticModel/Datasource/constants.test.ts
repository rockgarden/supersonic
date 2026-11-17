import {
  DIM_OPTIONS,
  EnumDataSourceType,
  normalizeDimensionType,
} from './constants';

/**
 * 缺陷回归测试:维度类型下拉框展示 primary_key/foreign_key 原始值。
 *
 * 根因:DimensionInfoModal 的“类型”Select 只渲染 DIM_OPTIONS(枚举/普通时间/数据时间),
 * 而历史数据/旧接口可能返回 primary_key、foreign_key(以及旧版 primary、foreign)等
 * 语义类型。受控 value 在选项列表中找不到匹配项时,antd 会直接渲染原始字符串,且
 * 提交时若不改选会把非法值原样提交。
 *
 * 修复:新增 normalizeDimensionType 收敛函数,回填与提交一律经它收敛为合法维度类型。
 * 本用例验证收敛函数的行为契约(纯函数,无 DOM 依赖)。
 */

describe('normalizeDimensionType(维度类型收敛)', () => {
  it('合法的维度类型原样保留', () => {
    expect(normalizeDimensionType(EnumDataSourceType.CATEGORICAL)).toBe(
      EnumDataSourceType.CATEGORICAL,
    );
    expect(normalizeDimensionType(EnumDataSourceType.TIME)).toBe(EnumDataSourceType.TIME);
    expect(normalizeDimensionType(EnumDataSourceType.PARTITION_TIME)).toBe(
      EnumDataSourceType.PARTITION_TIME,
    );
    // 字符串字面量等价
    expect(normalizeDimensionType('categorical')).toBe('categorical');
    expect(normalizeDimensionType('time')).toBe('time');
    expect(normalizeDimensionType('partition_time')).toBe('partition_time');
  });

  it('历史数据中的 primary_key / foreign_key 语义类型被收敛为 categorical', () => {
    expect(normalizeDimensionType('primary_key')).toBe(EnumDataSourceType.CATEGORICAL);
    expect(normalizeDimensionType('foreign_key')).toBe(EnumDataSourceType.CATEGORICAL);
  });

  it('旧版本主键/外键类型 primary / foreign 同样被收敛为 categorical', () => {
    expect(normalizeDimensionType('primary')).toBe(EnumDataSourceType.CATEGORICAL);
    expect(normalizeDimensionType('foreign')).toBe(EnumDataSourceType.CATEGORICAL);
  });

  it('undefined / 空串 / 未知值均回退为 categorical,保证 Select 永远有匹配选项', () => {
    expect(normalizeDimensionType(undefined)).toBe(EnumDataSourceType.CATEGORICAL);
    expect(normalizeDimensionType('')).toBe(EnumDataSourceType.CATEGORICAL);
    expect(normalizeDimensionType(EnumDataSourceType.IDENTIFY)).toBe(
      EnumDataSourceType.CATEGORICAL,
    );
    expect(normalizeDimensionType(EnumDataSourceType.PRIMARY_KEY)).toBe(
      EnumDataSourceType.CATEGORICAL,
    );
    expect(normalizeDimensionType('unknown-whatever' as string)).toBe(
      EnumDataSourceType.CATEGORICAL,
    );
  });

  it('下拉选项 DIM_OPTIONS 中的全部取值经收敛后保持不变(白名单自洽)', () => {
    DIM_OPTIONS.forEach((option) => {
      expect(normalizeDimensionType(option.value)).toBe(option.value);
    });
    // 下拉应只包含维度自身的合法类型,不得再混入主键/外键语义类型
    const values = DIM_OPTIONS.map((option) => option.value);
    expect(values).not.toContain(EnumDataSourceType.PRIMARY);
    expect(values).not.toContain(EnumDataSourceType.FOREIGN);
    expect(values).not.toContain(EnumDataSourceType.PRIMARY_KEY);
    expect(values).not.toContain(EnumDataSourceType.FOREIGN_KEY);
  });
});
