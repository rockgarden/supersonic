package com.tencent.supersonic.chat.api.pojo.request;

import lombok.Data;

import java.util.List;

@Data
public class ChatPaseAndExecuteListReq {

    /** 开放接口请求数组 */
    private List<ChatPaseAndExecuteReq> chatPaseAndExecuteReqs;


}
