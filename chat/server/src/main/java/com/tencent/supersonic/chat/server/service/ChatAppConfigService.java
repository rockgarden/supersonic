package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.chat.server.persistence.dataobject.ChatAppConfigDO;
import com.tencent.supersonic.chat.server.pojo.ChatAppVersionDraft;
import com.tencent.supersonic.common.pojo.User;

import java.util.List;

public interface ChatAppConfigService {

    List<ChatAppConfigDO> listVersions(Integer agentId, String appKey, User user);

    ChatAppConfigDO saveDraft(ChatAppVersionDraft draft, User user);

    /**
     * publish a chat app version.
     *
     * @return true if the version is activated, false if it is skipped because its content is
     *         identical to the currently active version.
     */
    boolean publish(Integer agentId, String appKey, Integer version, User user);

    void rollback(Integer agentId, String appKey, Integer version, User user);
}
