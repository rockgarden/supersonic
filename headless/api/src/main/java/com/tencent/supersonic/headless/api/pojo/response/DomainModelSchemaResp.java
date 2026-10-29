package com.tencent.supersonic.headless.api.pojo.response;

import lombok.Data;
import java.util.List;

@Data
public class DomainModelSchemaResp {

    private Long domainId;
    private String domainName;
    private String domainBizName;

    /** 该域（及子域，若 includeChildDomains=true）下所有模型的完整语义配置 */
    private List<ModelSchemaResp> modelSchemaResps;
}

