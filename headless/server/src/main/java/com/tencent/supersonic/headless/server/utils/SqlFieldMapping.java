package com.tencent.supersonic.headless.server.utils;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class SqlFieldMapping {
    /**
     * 原始字段名
     */
    private String field;
    /**
     * 字段别名
     */
    private String alias;
}