package com.tencent.supersonic.headless.api.pojo.enums;

/**
 * Dimension type of a dimension.
 *
 * <p>
 * Notice that it is different from {@link IdentifyType}, which describes the semantic type of a
 * model field (primary/foreign key). {@code primary_key} and {@code foreign_key} are only kept for
 * compatibility with legacy data and the dataset schema; they are not selectable dimension types.
 */
public enum DimensionType {
    categorical, time, partition_time, primary_key, foreign_key;

    public static boolean isTimeDimension(String type) {
        try {
            return isTimeDimension(DimensionType.valueOf(type.toLowerCase()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static boolean isTimeDimension(DimensionType type) {
        return type == time || type == partition_time;
    }

    public static boolean isPartitionTime(DimensionType type) {
        return type == partition_time;
    }

    public static boolean isPrimaryKey(DimensionType type) {
        return type == primary_key;
    }
}
