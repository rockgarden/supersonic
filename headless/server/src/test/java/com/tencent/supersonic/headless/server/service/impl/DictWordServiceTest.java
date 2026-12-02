package com.tencent.supersonic.headless.server.service.impl;

import com.tencent.supersonic.headless.chat.knowledge.DictWord;
import com.tencent.supersonic.headless.chat.knowledge.KnowledgeBaseService;
import com.tencent.supersonic.headless.chat.knowledge.SearchService;
import com.tencent.supersonic.headless.chat.knowledge.helper.HanlpHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class DictWordServiceTest {

    @AfterEach
    void tearDown() {
        KnowledgeBaseService.removeDimValueAlias(null);
    }

    @Test
    void reloadDictWordSkipsWhenUnchangedEvenWithDimValueAliasesPresent() {
        DictWord metricWord = DictWord.builder()
                .word("利润同比增长")
                .nature("_6_11_2")
                .natureWithFrequency("_6_11_2 100000")
                .build();
        DictWord aliasWord = DictWord.builder()
                .word("周杰伦")
                .nature("_7_24")
                .natureWithFrequency("_7_24 100000")
                .alias("周杰伦")
                .build();
        KnowledgeBaseService.addDimValueAlias(24L, Collections.singletonList(aliasWord));

        KnowledgeBaseService knowledgeBaseService = spy(new KnowledgeBaseService());
        AtomicReference<List<DictWord>> currentWords =
                new AtomicReference<>(Collections.singletonList(metricWord));

        DictWordService dictWordService = new DictWordService() {
            @Override
            public List<DictWord> getAllDictWords() {
                return new ArrayList<>(currentWords.get());
            }
        };
        dictWordService.setKnowledgeBaseService(knowledgeBaseService);

        try (MockedStatic<HanlpHelper> hanlpMock = mockStatic(HanlpHelper.class);
                MockedStatic<SearchService> searchMock = mockStatic(SearchService.class)) {
            dictWordService.loadDictWord();
            verify(knowledgeBaseService, times(1)).reloadAllData(anyList());

            // Unchanged dictionary must NOT reload again
            dictWordService.reloadDictWord();
            dictWordService.reloadDictWord();
            verify(knowledgeBaseService, times(1)).reloadAllData(anyList());

            // Actual schema change triggers reload once, then stabilizes again
            DictWord newWord = DictWord.builder()
                    .word("歌手数")
                    .nature("_7_15_2")
                    .natureWithFrequency("_7_15_2 100000")
                    .build();
            currentWords.set(Arrays.asList(metricWord, newWord));

            dictWordService.reloadDictWord();
            verify(knowledgeBaseService, times(2)).reloadAllData(anyList());

            dictWordService.reloadDictWord();
            verify(knowledgeBaseService, times(2)).reloadAllData(anyList());
        }
    }
}
