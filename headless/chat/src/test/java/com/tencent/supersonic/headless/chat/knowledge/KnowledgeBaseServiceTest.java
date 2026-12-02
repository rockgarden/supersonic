package com.tencent.supersonic.headless.chat.knowledge;

import com.tencent.supersonic.headless.chat.knowledge.helper.HanlpHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mockStatic;

class KnowledgeBaseServiceTest {

    @AfterEach
    void tearDown() {
        KnowledgeBaseService.removeDimValueAlias(null);
    }

    @Test
    void reloadAllDataDoesNotMutateCallerListWhenDimValueAliasesExist() {
        DictWord baseWord = DictWord.builder()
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

        List<DictWord> callerList = new ArrayList<>();
        callerList.add(baseWord);

        KnowledgeBaseService service = new KnowledgeBaseService();
        try (MockedStatic<HanlpHelper> hanlpMock = mockStatic(HanlpHelper.class);
                MockedStatic<SearchService> searchMock = mockStatic(SearchService.class)) {
            service.reloadAllData(callerList);

            assertEquals(Collections.singletonList(baseWord), callerList);
            hanlpMock.verify(HanlpHelper::reloadCustomDictionary);
            hanlpMock.verify(() -> HanlpHelper.addToCustomDictionary(baseWord));
            hanlpMock.verify(() -> HanlpHelper.addToCustomDictionary(aliasWord));
            searchMock.verify(SearchService::clear);
        }
    }
}
