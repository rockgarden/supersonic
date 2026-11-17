package com.tencent.supersonic.headless.server.task;

import javax.annotation.PreDestroy;

import com.alibaba.excel.util.CollectionUtils;
import com.tencent.supersonic.common.config.EmbeddingConfig;
import com.tencent.supersonic.common.pojo.Constants;
import com.tencent.supersonic.common.pojo.DataItem;
import com.tencent.supersonic.common.pojo.enums.TypeEnums;
import com.tencent.supersonic.common.service.EmbeddingService;
import com.tencent.supersonic.headless.api.pojo.DimValueMap;
import com.tencent.supersonic.headless.api.pojo.MetaFilter;
import com.tencent.supersonic.headless.api.pojo.response.DimensionResp;
import com.tencent.supersonic.headless.server.service.DimensionService;
import com.tencent.supersonic.headless.server.service.MetricService;
import dev.langchain4j.inmemory.spring.InMemoryEmbeddingStoreFactory;
import com.tencent.supersonic.common.langchain4j.store.embedding.EmbeddingStoreFactory;
import com.tencent.supersonic.common.langchain4j.store.embedding.EmbeddingStoreFactoryProvider;
import com.tencent.supersonic.common.langchain4j.store.embedding.TextSegmentConvert;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
@Slf4j
@Order(2)
public class MetaEmbeddingTask implements CommandLineRunner {

    @Autowired
    private EmbeddingService embeddingService;

    @Autowired
    private EmbeddingConfig embeddingConfig;

    @Autowired
    private MetricService metricService;

    @Autowired
    private DimensionService dimensionService;

    @PreDestroy
    public void onShutdown() {
        embeddingStorePersistFile();
    }

    private void embeddingStorePersistFile() {
        EmbeddingStoreFactory embeddingStoreFactory = EmbeddingStoreFactoryProvider.getFactory();
        if (embeddingStoreFactory instanceof InMemoryEmbeddingStoreFactory inMemoryFactory) {
            long startTime = System.currentTimeMillis();
            inMemoryFactory.persistFile();
            long duration = System.currentTimeMillis() - startTime;
            log.info("Embedding file has been regularly persisted in {} milliseconds", duration);
        }
    }

    @Scheduled(cron = "${s2.inMemoryEmbeddingStore.persist.cron:0 0 * * * ?}")
    public void executePersistFileTask() {
        embeddingStorePersistFile();
    }

    /** * reload meta embedding */
    @Scheduled(cron = "${s2.reload.meta.embedding.corn:0 0 */2 * * ?}")
    public void reloadMetaEmbedding() {
        long startTime = System.currentTimeMillis();
        try {
            List<DataItem> metricDataItems = metricService.getDataEvent().getDataItems();

            embeddingService.addQuery(embeddingConfig.getMetaCollectionName(),
                    TextSegmentConvert.convertToEmbedding(metricDataItems));

            List<DataItem> dimensionDataItems = dimensionService.getAllDataEvents().getDataItems();
            embeddingService.addQuery(embeddingConfig.getMetaCollectionName(),
                    TextSegmentConvert.convertToEmbedding(dimensionDataItems));

            // ========== 新增：维度值索引到向量库 ==========
            List<DataItem> dimValueDataItems = getDimensionValueDataItems();
            if (!CollectionUtils.isEmpty(dimValueDataItems)) {
                embeddingService.addQuery(embeddingConfig.getMetaCollectionName(),
                        TextSegmentConvert.convertToEmbedding(dimValueDataItems));
                log.info("Indexed {} dimension value entries into embedding store",
                        dimValueDataItems.size());
            }
        } catch (Exception e) {
            log.error("Failed to reload meta embedding.", e);
        }
        long duration = System.currentTimeMillis() - startTime;
        log.info("Embedding has been regularly reloaded  in {} milliseconds", duration);
    }

    @Override
    public void run(String... args) throws Exception {
        try {
            reloadMetaEmbedding();
        } catch (Exception e) {
            log.error("initMetaEmbedding error", e);
        }
    }


    /**
     * 采集所有维度的 DimValueMap 转为 DataItem (type=VALUE)
     * 使维度值可被向量检索，替代存放在 LLM prompt 中
     */
    private List<DataItem> getDimensionValueDataItems() {
        List<DataItem> items = new ArrayList<>();
        try {
            MetaFilter metaFilter = new MetaFilter();
            List<DimensionResp> dimensions = dimensionService.getDimensions(metaFilter);
            if (CollectionUtils.isEmpty(dimensions)) {
                return items;
            }
            for (DimensionResp dim : dimensions) {
                List<DimValueMap> dimValueMaps = dim.getDimValueMaps();
                if (CollectionUtils.isEmpty(dimValueMaps)) {
                    continue;
                }
                for (DimValueMap valueMap : dimValueMaps) {
                    String searchText = valueMap.getBizName();
                    if (!CollectionUtils.isEmpty(valueMap.getAlias())) {
                        searchText += " " + String.join(" ", valueMap.getAlias());
                    }
                    if (StringUtils.isBlank(searchText)) {
                        continue;
                    }
                    String nameWithDim = dim.getName() + ":" + searchText;
                    DataItem item = DataItem.builder()
                            .id(dim.getId() + Constants.UNDERLINE + valueMap.getTechName())
                            .name(nameWithDim)
                            .bizName(valueMap.getBizName())
                            .type(TypeEnums.VALUE)        // ← 标记为维度值
                            .modelId(String.valueOf(dim.getModelId()))
                            .domainId(String.valueOf(dim.getDomainId()))
                            .build();
                    items.add(item);
                }
            }
        } catch (Exception e) {
            log.error("Failed to collect dimension value data items", e);
        }
        return items;
    }
}
