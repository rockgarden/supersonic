package com.tencent.supersonic.headless.api.pojo;

import com.tencent.supersonic.common.pojo.RecordInfo;
import com.tencent.supersonic.common.pojo.enums.SensitiveLevelEnum;
import com.tencent.supersonic.common.pojo.enums.TypeEnums;
import lombok.*;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Data
@ToString(callSuper = true)
public class SchemaItem extends RecordInfo {

    private static String aliasSplit = ",";

    protected Long id;

    protected String name;

    protected String bizName;

    protected String description;

    protected Integer status;

    protected TypeEnums typeEnum;

    protected Integer sensitiveLevel = SensitiveLevelEnum.LOW.getCode();

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        SchemaItem that = (SchemaItem) o;
        return Objects.equals(id, that.id) && Objects.equals(name, that.name)
                && Objects.equals(bizName, that.bizName) && typeEnum == that.typeEnum;
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, name, bizName, typeEnum);
    }

    public static List<String> getAliasList(String alias) {
        if (StringUtils.isEmpty(alias)) {
            return new ArrayList<>();
        }
        return Arrays.asList(alias.split("[,;，；]"));
    }

    /**
     * 列名的表层变体集合（精确叫法 + 确定的派生形态），所有规则集中在 {@link #buildVariants}。
     * 该集合严格、无歧义，可安全地被任何消费方直接使用（如关键词匹配 SqlQueryParser）。
     */
    public static Set<String> generateVariants(String text) {
        return buildVariants(text, false);
    }

    /**
     * 在 {@link #generateVariants} 基础上追加"中文列名前缀缩写"候选（如 用户 -> 用户名、播放 -> 播放量）。
     * 此类别仅适合在带歧义守卫的消费方使用（如 SchemaCorrector），避免同前缀多字段时被误当作简称命中。
     */
    public static Set<String> generateAbbreviationVariants(String text) {
        return buildVariants(text, true);
    }

    /**
     * 列名候选构造器（唯一规则来源）。派生规则：
     * 1. 尾部标点裁剪；
     * 2. 交通/路线前缀剥离：公路、道路、航道、水路；
     * 3. 含"总"字去总；4. 以"名称"结尾则去"名称"；
     * 5. （可选）中文名的最小前缀缩写：去掉末位汉字且保持长度 >= 2、整体为纯汉字。
     */
    private static Set<String> buildVariants(String text, boolean withAbbreviation) {
        if (StringUtils.isBlank(text)) {
            return Collections.emptySet();
        }
        Set<String> variants = new HashSet<>();
        String trimmed = text.trim();
        if (StringUtils.isNotBlank(trimmed)) {
            variants.add(trimmed);
        }
        String noPunct = trimmed.replaceAll("[,;，；]+$", "").trim();
        if (StringUtils.isNotBlank(noPunct)) {
            variants.add(noPunct);
        }

        String[] prefixes = new String[]{"公路", "道路", "航道", "水路"};
        Set<String> current = new HashSet<>(variants);
        for (String s : current) {
            for (String prefix : prefixes) {
                if (s.startsWith(prefix) && s.length() > prefix.length() + 1) {
                    variants.add(s.substring(prefix.length()));
                }
            }
            if (s.contains("总") && s.length() > 2) {
                String noZong = s.replace("总", "");
                if (noZong.length() >= 2) {
                    variants.add(noZong);
                }
            }
            if (s.endsWith("名称") && s.length() > 3) {
                variants.add(s.substring(0, s.length() - 2));
            }
        }

        current = new HashSet<>(variants);
        for (String s : current) {
            for (String prefix : prefixes) {
                if (s.startsWith(prefix) && s.length() > prefix.length() + 1) {
                    variants.add(s.substring(prefix.length()));
                }
            }
            if (s.contains("总") && s.length() > 2) {
                String noZong = s.replace("总", "");
                if (noZong.length() >= 2) {
                    variants.add(noZong);
                }
            }
        }

        if (withAbbreviation) {
            String abbreviation = cjkPrefixAbbreviation(trimmed);
            if (StringUtils.isNotBlank(abbreviation)) {
                variants.add(abbreviation);
            }
        }
        return variants;
    }

    /**
     * 中文列名的最小前缀缩写：去掉末位汉字（用户 -> 用户名、播放 -> 播放量）。
     * 要求整体为纯汉字且去掉后长度仍 >= 2，避免产出残缺候选。
     */
    private static String cjkPrefixAbbreviation(String text) {
        if (text.length() < 3 || text.codePoints()
                .anyMatch(cp -> Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN)) {
            return null;
        }
        return text.substring(0, text.length() - 1);
    }
}
