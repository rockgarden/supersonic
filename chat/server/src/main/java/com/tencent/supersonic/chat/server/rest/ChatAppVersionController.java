package com.tencent.supersonic.chat.server.rest;

import com.tencent.supersonic.auth.api.authentication.utils.UserHolder;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatAppConfigDO;
import com.tencent.supersonic.chat.server.pojo.ChatAppVersionDraft;
import com.tencent.supersonic.chat.server.service.ChatAppConfigService;
import com.tencent.supersonic.common.pojo.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/chat/chatApp")
public class ChatAppVersionController {

    @Autowired
    private ChatAppConfigService chatAppConfigService;

    @GetMapping("/versions")
    public List<ChatAppConfigDO> listVersions(@RequestParam("agentId") Integer agentId,
            @RequestParam("appKey") String appKey, HttpServletRequest request,
            HttpServletResponse response) {
        return chatAppConfigService.listVersions(agentId, appKey, user(request, response));
    }

    @PostMapping("/saveDraft")
    public ChatAppConfigDO saveDraft(@RequestBody ChatAppVersionDraft draft,
            HttpServletRequest request, HttpServletResponse response) {
        return chatAppConfigService.saveDraft(draft, user(request, response));
    }

    @PostMapping("/publish")
    public boolean publish(@RequestParam("agentId") Integer agentId,
            @RequestParam("appKey") String appKey, @RequestParam("version") Integer version,
            HttpServletRequest request,
            HttpServletResponse response) {
        return chatAppConfigService.publish(agentId, appKey, version, user(request, response));
    }

    @PostMapping("/rollback")
    public boolean rollback(@RequestParam("agentId") Integer agentId,
            @RequestParam("appKey") String appKey, @RequestParam("version") Integer version,
            HttpServletRequest request,
            HttpServletResponse response) {
        chatAppConfigService.rollback(agentId, appKey, version, user(request, response));
        return true;
    }

    private User user(HttpServletRequest request, HttpServletResponse response) {
        return UserHolder.findUser(request, response);
    }
}
