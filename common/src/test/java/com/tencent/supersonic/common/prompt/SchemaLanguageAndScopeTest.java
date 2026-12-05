package com.tencent.supersonic.common.prompt;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchemaLanguageAndScopeTest {

    @AfterEach
    void tearDown() {
        PromptScopeContext.clear();
    }

    @Test
    void detectsChineseAndEnglishSchemasAccurately() {
        assertEquals(SchemaLanguageDetector.PROFILE_ZH_CN,
                SchemaLanguageDetector.detectProfile(List.of("销售数据", "PV访问量", "GMV成交额", "部门")));
        assertEquals(SchemaLanguageDetector.PROFILE_EN_US,
                SchemaLanguageDetector.detectProfile(List.of("sales_orders", "total_revenue", "region", "order_date")));
        assertNull(SchemaLanguageDetector.detectProfile(List.of("", "12345")));
    }

    @Test
    void promptScopeContextNestsCleanlyAndUnmodifiedDefaultFollowsProfile() {
        PromptRegistry registry = new PromptRegistry();
        String unmodifiedBuiltinDefault = registry.getTemplate("S2SQL_PARSER", "default");

        try (PromptScopeContext.Scope outer = PromptScopeContext.open("en-us", true)) {
            assertEquals("en-us", PromptScopeContext.getProfile());
            assertTrue(PromptScopeContext.isAutoDetectBySchema());

            // Passing blank prompt -> resolves en-us
            RenderedPrompt blankPrompt = registry.render("S2SQL_PARSER", null, "", Map.of(
                    "exemplar", "", "question", "top sales", "schema", "Table=[sales]", "information", ""));
            assertEquals(PromptSource.BUILTIN_PROFILE, blankPrompt.getSource());
            assertEquals("en-us", blankPrompt.getProfile());

            // Passing unmodified verbatim copy of built-in default -> also seamlessly follows en-us!
            RenderedPrompt legacyCopy = registry.render("S2SQL_PARSER", null, unmodifiedBuiltinDefault, Map.of(
                    "exemplar", "", "question", "top sales", "schema", "Table=[sales]", "information", ""));
            assertEquals(PromptSource.BUILTIN_PROFILE, legacyCopy.getSource());
            assertEquals("en-us", legacyCopy.getProfile());

            // Passing genuinely customized prompt -> respected as AGENT_DB custom override!
            RenderedPrompt custom = registry.render("S2SQL_PARSER", null,
                    "CUSTOM_PROMPT {{question}} {{schema}} {{information}} {{exemplar}}", Map.of(
                            "exemplar", "", "question", "top sales", "schema", "Table=[sales]", "information", ""));
            assertEquals(PromptSource.AGENT_DB, custom.getSource());
            assertTrue(custom.getText().startsWith("CUSTOM_PROMPT"));

            // Nested inner scope overrides and restores cleanly
            try (PromptScopeContext.Scope inner = PromptScopeContext.open("zh-cn", false)) {
                assertEquals("zh-cn", PromptScopeContext.getProfile());
                assertFalse(PromptScopeContext.isAutoDetectBySchema());
                RenderedPrompt zh = registry.render("S2SQL_PARSER", Map.of(
                        "exemplar", "", "question", "销量", "schema", "Table=[销售]", "information", ""));
                assertEquals("zh-cn", zh.getProfile());
            }
            assertEquals("en-us", PromptScopeContext.getProfile());
            assertTrue(PromptScopeContext.isAutoDetectBySchema());
        }
        assertNull(PromptScopeContext.getProfile());
        assertFalse(PromptScopeContext.isAutoDetectBySchema());
    }

    @Test
    void propagatesScopeAcrossReusedThreadPoolWorkersWithoutLeaking() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // Warm up the single worker thread with no scope active
            pool.submit(() -> assertNull(PromptScopeContext.getProfile())).get();

            Executor wrappedExecutor = PromptScopeContext.wrap(pool);
            PromptRegistry registry = new PromptRegistry();

            try (PromptScopeContext.Scope ignored = PromptScopeContext.open("zh-cn", true)) {
                RenderedPrompt fromPool = CompletableFuture.supplyAsync(() -> {
                    assertTrue(PromptScopeContext.isAutoDetectBySchema());
                    return registry.render("S2SQL_PARSER", Map.of(
                            "exemplar", "", "question", "统计歌手数量",
                            "schema", "Table=[歌手数据集]", "information", ""));
                }, wrappedExecutor).get();
                assertEquals("zh-cn", fromPool.getProfile());
                assertEquals(PromptSource.BUILTIN_PROFILE, fromPool.getSource());
                assertTrue(fromPool.getText().contains("# 角色"));
            }

            // Subsequent task on the same reused thread must NOT see leaked scope
            pool.submit(() -> {
                assertNull(PromptScopeContext.getProfile());
                assertFalse(PromptScopeContext.isAutoDetectBySchema());
            }).get();
        } finally {
            pool.shutdownNow();
        }
    }
}
