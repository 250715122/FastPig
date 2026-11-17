package com.gt.web;

import com.gt.NoteDto;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.search.SearchFilter;
import com.gt.kb.search.SearchProfile;
import com.gt.web.WebDtos.WebException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /api/search 的过滤条件拼装：只验 SearchFilter 的形状，不起服务、不碰索引。
 */
class WebContextSearchFilterTest {

    @Test
    @DisplayName("AI 档位不填 visibility 时仍然只取开放给 AI 的内容")
    void aiTierKeepsWhitelistWhenParamMissing() {
        // 之前这里直接拿请求参数当白名单：参数缺省即空集，tier=ai 因此等于没做可见性过滤。
        SearchFilter f = WebContext.filterFor(SearchProfile.AI, Map.of());

        assertEquals(Set.of(NoteDto.VISIBILITY_AI), f.visibilities());
        assertTrue(f.excludeStatuses().contains(BlockMeta.STATUS_DEPRECATED), f.toString());
        assertTrue(f.excludeStatuses().contains(BlockMeta.STATUS_ARCHIVED), f.toString());
        assertTrue(f.excludeLayers().contains(NoteDto.LAYER_RAW), f.toString());
    }

    @Test
    @DisplayName("AI 档位内收窄到 ai 允许，填 human/private 一律 400 而不是放行")
    void aiTierRejectsForeignVisibility() {
        assertEquals(Set.of(NoteDto.VISIBILITY_AI),
                WebContext.filterFor(SearchProfile.AI, Map.of("visibility", "ai")).visibilities());

        for (String bad : new String[] {"human", "private", "ai,human"}) {
            WebException e = assertThrows(WebException.class,
                    () -> WebContext.filterFor(SearchProfile.AI, Map.of("visibility", bad)), bad);
            assertEquals(400, e.status, bad + ": " + e.getMessage());
            assertTrue(e.getMessage().contains("visibility=ai"), e.getMessage());
        }
    }

    @Test
    @DisplayName("人档位不受白名单限制，但仍保留排除 archived 的档位默认")
    void humanTierKeepsParamFreedomAndDefaults() {
        // 人档位本来就没有可见性白名单：不填等于全部，填了就照填的过滤
        assertTrue(WebContext.filterFor(SearchProfile.HUMAN, Map.of()).visibilities().isEmpty());

        SearchFilter f = WebContext.filterFor(SearchProfile.HUMAN, Map.of("visibility", "human,private"));

        assertEquals(Set.of("human", "private"), f.visibilities());
        assertTrue(f.excludeStatuses().contains(BlockMeta.STATUS_ARCHIVED), f.toString());
    }

    @Test
    @DisplayName("分类过滤按 API 契约取 type/domain/topic/layer，界面字段名不外溢")
    void categoryParamsUseApiNames() {
        SearchFilter f = WebContext.filterFor(SearchProfile.HUMAN, Map.of(
                "domain", "数据库", "topic", "MySQL", "type", "速查", "layer", NoteDto.LAYER_RAW));

        assertEquals(Set.of("数据库"), f.domains());
        assertEquals(Set.of("MySQL"), f.topics());
        assertEquals(Set.of("速查"), f.types());
        assertEquals(Set.of(NoteDto.LAYER_RAW), f.layers());
    }
}
