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
        assertFalse(app.containsKey("version"));
        assertFalse(app.containsKey("status"));
    }
}
