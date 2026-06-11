package com.tencent.supersonic.chat.api.pojo.request;

import lombok.Data;

import java.util.List;

@Data
public class ChatPaseAndExecuteReq {

    /** 开放接口请求数组 */
    private String theme;

    private String query;

}
