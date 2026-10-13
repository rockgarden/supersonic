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

    public static Set<String> generateVariants(String text) {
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
        return variants;
    }
}
