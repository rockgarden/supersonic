package com.tencent.supersonic.headless.chat.util;

import com.tencent.supersonic.headless.api.pojo.SchemaItem;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一列名候选构造器（SchemaItem）的规则单测：
 * generateVariants 保持严格；generateAbbreviationVariants 仅追加中文前缀缩写候选。
 */
class SchemaItemVariantsTest {

    @Test
    void keepsExactSurfaceForm() {
        assertTrue(SchemaItem.generateVariants("歌曲名称").contains("歌曲名称"));
    }

    @Test
    void trimsTrailingPunctuation() {
        assertTrue(SchemaItem.generateVariants("城市,").contains("城市"));
        assertTrue(SchemaItem.generateVariants("城市;").contains("城市"));
    }

    @Test
    void keepsDerivedForms() {
        assertTrue(SchemaItem.generateVariants("总停留时长").contains("停留时长"));
        // 旧实现：去掉"名称"后取前 n-2 位，四字串（歌曲名称）得到"歌曲"
        assertTrue(SchemaItem.generateVariants("歌曲名称").contains("歌曲"));
    }

    @Test
    void plainVariantsStayStrict() {
        // 老接口保持严格：不含中文前缀缩写候选
        assertFalse(SchemaItem.generateVariants("用户名").contains("用户"));
        assertFalse(SchemaItem.generateVariants("播放量").contains("播放"));
    }

    @Test
    void abbreviationVariantsAddCjkPrefix() {
        assertTrue(SchemaItem.generateAbbreviationVariants("用户名").contains("用户"));
        assertTrue(SchemaItem.generateAbbreviationVariants("播放量").contains("播放"));
        assertTrue(SchemaItem.generateAbbreviationVariants("歌曲名").contains("歌曲"));
    }

    @Test
    void abbreviationSkipsTwoCharWords() {
        // 去掉后长度不足 2，不生成
        Set<String> variants = SchemaItem.generateAbbreviationVariants("用户");
        assertTrue(variants.contains("用户"));
        assertFalse(variants.contains("用"));
    }

    @Test
    void abbreviationRequiresPureChinese() {
        // 含数字/字母的列名不做中文缩写
        assertFalse(SchemaItem.generateAbbreviationVariants("播放量1").stream()
                .anyMatch(s -> s.length() < "播放量1".length()));
        assertFalse(SchemaItem.generateAbbreviationVariants("song_name").contains("song_nam"));
    }

    @Test
    void abbreviationRetainsBaseRules() {
        Set<String> variants = SchemaItem.generateAbbreviationVariants("总播放量");
        assertTrue(variants.contains("播放量"));
        assertTrue(variants.contains("总播放"));
    }
}
