package com.tencent.supersonic.headless.server.rest;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.util.ChatAppManager;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

public class ChatModelControllerTest {

    @Test
    public void modelAppListKeepsTheLegacyResponseShape() {
        String appKey = "VERSION_API_COMPATIBILITY_TEST";
        ChatAppManager.register(appKey, ChatApp.builder().name("test").description("description")
                .prompt("prompt").enable(true).chatModelId(3).version(2).status("active")
                .appModule(AppModule.CHAT).build());

        Map<String, Object> app = new ChatModelController().getChatAppList().get(appKey);

        assertEquals("test", app.get("name"));
        assertEquals("description", app.get("description"));
        assertEquals("prompt", app.get("prompt"));
        assertEquals(true, app.get("enable"));
        assertEquals(3, app.get("chatModelId"));
        assertFalse(app.containsKey("intercept"));
        assertFalse(app.containsKey("version"));
        assertFalse(app.containsKey("status"));
    }

    @Test
    public void mutatingReturnedAppsDoesNotPolluteChatAppManagerTemplates() {
        String appKey = "PLANNER_TEMPLATE_ISOLATION_TEST";
        ChatAppManager.register(appKey, ChatApp.builder().name("planner").description("desc")
                .enable(false).intercept(false).appModule(AppModule.CHAT).build());

        Map<String, ChatApp> copy = ChatAppManager.getAllApps(AppModule.CHAT);
        copy.get(appKey).setEnable(true);
        copy.get(appKey).setIntercept(true);
        copy.get(appKey).setChatModelId(99);

        Map<String, Object> app = new ChatModelController().getChatAppList().get(appKey);
        assertEquals(false, app.get("enable"));
        assertEquals(false, app.get("intercept"));
        assertFalse(app.containsKey("chatModelId"));
    }
}
