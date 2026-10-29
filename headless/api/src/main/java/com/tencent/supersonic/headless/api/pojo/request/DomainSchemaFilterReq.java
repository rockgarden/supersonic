package com.tencent.supersonic.headless.api.pojo.request;

import lombok.Data;
import java.util.List;

@Data
public class DomainSchemaFilterReq {

    /** 必填：要查询的数据域 ID */
    private Long domainId;

    /** 是否递归包含子域下的所有 Model，默认 true */
    private Boolean includeChildDomains = true;

    /** 可选：进一步按 modelId 过滤（为空则返回该域下全部模型） */
    private List<Long> modelIds;

    /** 可选：是否只返回上线状态的模型/维度/指标，默认 true */
    private Boolean onlineOnly = true;
}

