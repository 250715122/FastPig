package com.gt.kb.model;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class BlockMetaTest {

    @Test
    public void emptyMeansInheritTypeAndDraftStatus() {
        assertEquals("", BlockMeta.EMPTY.type());
        assertEquals(BlockMeta.STATUS_DRAFT, BlockMeta.EMPTY.status());
        assertEquals("", BlockMeta.EMPTY.supersededBy());
        assertEquals("", BlockMeta.EMPTY.scope());
        assertEquals(List.of(), BlockMeta.EMPTY.sources());
        assertNull(BlockMeta.EMPTY.updatedAt());
    }

    @Test
    public void blankStatusFallsBackToDraft() {
        assertEquals(BlockMeta.STATUS_DRAFT, new BlockMeta("知识", "  ", null, null, null, null, null).status());
        assertEquals(BlockMeta.STATUS_VERIFIED,
                new BlockMeta("知识", BlockMeta.STATUS_VERIFIED, null, null, null, null, null).status());
    }

    /** 拼错状态的人不该因此把知识永久藏起来，大小写也不该有区别。 */
    @Test
    public void statusNormalizesCaseAndTreatsUnknownAsDraft() {
        assertEquals(BlockMeta.STATUS_DEPRECATED, BlockMeta.normalizeStatus("Deprecated"));
        assertEquals(BlockMeta.STATUS_ARCHIVED, BlockMeta.normalizeStatus("  ARCHIVED  "));
        assertEquals(BlockMeta.STATUS_DRAFT, BlockMeta.normalizeStatus("destoyed"));
        assertEquals(BlockMeta.STATUS_DRAFT, BlockMeta.normalizeStatus(null));
        assertEquals(4, BlockMeta.STATUSES.size());
        assertEquals(BlockMeta.STATUS_DEPRECATED, new BlockMeta(null, "Deprecated", null, null, null, null, null).status());
    }

    @Test
    public void sourcesAreDefensivelyCopied() {
        List<String> mutable = new ArrayList<>(List.of("ku_7f3ka2mb"));
        BlockMeta meta = new BlockMeta(null, null, null, null, mutable, 1L, null);
        mutable.add("ku_2b8c1d0e");
        assertEquals(List.of("ku_7f3ka2mb"), meta.sources());
        assertThrows(UnsupportedOperationException.class, () -> meta.sources().add("x"));
    }

    @Test
    public void keepsExplicitGovernanceFields() {
        BlockMeta meta = new BlockMeta("速查", BlockMeta.STATUS_DEPRECATED, "ku_2b8c1d0e",
                "Spark 3.3", List.of("https://example.invalid/doc"), 1700000000000L, BlockMeta.SENS_HIGH);
        assertEquals("速查", meta.type());
        assertEquals("ku_2b8c1d0e", meta.supersededBy());
        assertEquals("Spark 3.3", meta.scope());
        assertEquals(1700000000000L, meta.updatedAt());
        assertEquals(BlockMeta.SENS_HIGH, meta.sensitivity());
    }

    /** 拼错级别的人不该因此把内容放出去：认不出来的一律归 none，但 none 是「不挡」而不是「已确认安全」。 */
    @Test
    public void sensitivityNormalizesAndRanks() {
        assertEquals(BlockMeta.SENS_NONE, BlockMeta.EMPTY.sensitivity());
        assertEquals(BlockMeta.SENS_NONE, BlockMeta.normalizeSensitivity(null));
        assertEquals(BlockMeta.SENS_NONE, BlockMeta.normalizeSensitivity("  "));
        assertEquals(BlockMeta.SENS_NONE, BlockMeta.normalizeSensitivity("secrt"));
        assertEquals(BlockMeta.SENS_MEDIUM, BlockMeta.normalizeSensitivity(" Medium "));
        assertEquals(BlockMeta.SENS_HIGH, BlockMeta.normalizeSensitivity("HIGH"));
        assertEquals(2, BlockMeta.sensitivityRank(BlockMeta.SENS_HIGH));
        assertEquals(1, BlockMeta.sensitivityRank(BlockMeta.SENS_MEDIUM));
        assertEquals(0, BlockMeta.sensitivityRank(BlockMeta.SENS_NONE));
        assertEquals(0, BlockMeta.sensitivityRank("乱写的"));
    }
}