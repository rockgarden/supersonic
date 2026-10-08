package com.tencent.supersonic.headless.core.pojo;

import com.tencent.supersonic.common.pojo.enums.EngineType;
import com.tencent.supersonic.headless.api.pojo.*;
import com.tencent.supersonic.headless.api.pojo.response.DatabaseResp;
import com.tencent.supersonic.headless.api.pojo.response.DimSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.MetricSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import lombok.Data;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * An ontology comprises a group of data models that can be joined together either in star schema or
 * snowflake schema.
 */
@Data
public class Ontology {

    private DatabaseResp database;
   /* private Map<String, ModelResp> modelMap = new HashMap<>();
    private Map<String, List<MetricSchemaResp>> metricMap = new HashMap<>();
    private Map<String, List<DimSchemaResp>> dimensionMap = new HashMap<>();*/
    private Map<String, ModelResp> modelMap = new ConcurrentHashMap<>();
    private Map<String, List<MetricSchemaResp>> metricMap = new ConcurrentHashMap<>();
    private Map<String, List<DimSchemaResp>> dimensionMap = new ConcurrentHashMap<>();
    private List<JoinRelation> joinRelations;

    public List<MetricSchemaResp> getMetrics() {
        return metricMap.values().stream().flatMap(Collection::stream).collect(Collectors.toList());
    }

    public List<DimSchemaResp> getDimensions() {
        return dimensionMap.values().stream().flatMap(Collection::stream)
                .collect(Collectors.toList());
    }

    public EngineType getDatabaseType() {
        if (Objects.nonNull(database)) {
            return EngineType.fromString(database.getType().toUpperCase());
        }
        return null;
    }

    public String getDatabaseVersion() {
        if (Objects.nonNull(database)) {
            return database.getVersion();
        }
        return null;
    }



    // ==================== 深拷贝工具方法（用于并发安全） ====================

    /**
     * 深拷贝 ModelResp，切断与 Guava Cache 共享实例的引用
     */
    public static ModelResp deepCopyModelResp(ModelResp source) {
        if (source == null) return null;
        ModelResp target = new ModelResp();
        target.setId(source.getId());
        target.setName(source.getName());
        target.setBizName(source.getBizName());
        target.setDescription(source.getDescription());
        target.setStatus(source.getStatus());
        target.setTypeEnum(source.getTypeEnum());
        target.setSensitiveLevel(source.getSensitiveLevel());
        target.setDomainId(source.getDomainId());
        target.setDatabaseId(source.getDatabaseId());
        target.setViewers(copyList(source.getViewers()));
        target.setViewOrgs(copyList(source.getViewOrgs()));
        target.setAdmins(copyList(source.getAdmins()));
        target.setAdminOrgs(copyList(source.getAdminOrgs()));
        target.setModelDetail(deepCopyModelDetail(source.getModelDetail()));
        return target;
    }

    private static ModelDetail deepCopyModelDetail(ModelDetail source) {
        if (source == null) return null;
        ModelDetail target = new ModelDetail();
        target.setQueryType(source.getQueryType());
        target.setDbType(source.getDbType());
        target.setSqlQuery(source.getSqlQuery());
        target.setTableQuery(source.getTableQuery());
        target.setFilterSql(source.getFilterSql());
        target.getIdentifiers().addAll(source.getIdentifiers().stream()
                .map(Ontology::deepCopyIdentify).collect(Collectors.toList()));
        target.getDimensions().addAll(source.getDimensions().stream()
                .map(Ontology::deepCopyDimension).collect(Collectors.toList()));
        target.getMeasures().addAll(source.getMeasures().stream()
                .map(Ontology::deepCopyMeasure).collect(Collectors.toList()));
        target.getFields().addAll(source.getFields().stream()
                .map(Ontology::deepCopyField).collect(Collectors.toList()));
        target.getSqlVariables().addAll(source.getSqlVariables().stream()
                .map(Ontology::deepCopySqlVariable).collect(Collectors.toList()));
        return target;
    }

    public static Identify deepCopyIdentify(Identify source) {
        if (source == null) return null;
        Identify target = new Identify();
        target.setName(source.getName());
        target.setBizName(source.getBizName());
        target.setType(source.getType());
        target.setIsCreateDimension(source.getIsCreateDimension());
        return target;
    }

    public static Dimension deepCopyDimension(Dimension source) {
        if (source == null) return null;
        Dimension target = new Dimension();
        target.setName(source.getName());
        target.setBizName(source.getBizName());
        target.setType(source.getType());
        target.setExpr(source.getExpr());
        target.setDataType(source.getDataType());
        target.setDateFormat(source.getDateFormat());
        target.setDescription(source.getDescription());
        target.setIsCreateDimension(source.getIsCreateDimension());
        target.setTypeParams(source.getTypeParams());
        return target;
    }

    public static Measure deepCopyMeasure(Measure source) {
        if (source == null) return null;
        Measure target = new Measure();
        target.setName(source.getName());
        target.setBizName(source.getBizName());
        target.setAgg(source.getAgg());
        target.setExpr(source.getExpr());
        target.setAlias(source.getAlias());
        target.setUnit(source.getUnit());
        target.setConstraint(source.getConstraint());
        target.setIsCreateMetric(source.getIsCreateMetric());
        return target;
    }

    public static Field deepCopyField(Field source) {
        if (source == null) return null;
        return new Field(source.getFieldName(), source.getDataType());
    }

    public static SqlVariable deepCopySqlVariable(SqlVariable source) {
        if (source == null) return null;
        SqlVariable target = new SqlVariable();
        target.setName(source.getName());
        target.setValueType(source.getValueType());
        target.setDefaultValues(
                source.getDefaultValues() == null ? null : new ArrayList<>(source.getDefaultValues()));
        return target;
    }

    private static <T> List<T> copyList(List<T> source) {
        return source == null ? null : new ArrayList<>(source);
    }

}
