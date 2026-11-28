package com.gt.kb.search;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryAliasesTest {

    @Test
    void expandsAbbreviationNextToChinese() {
        assertEquals("把 pg 里的表搬走 postgresql postgressql",
                QueryAliases.expand("把 pg 里的表搬走", "pg=postgresql,pg=postgressql"));
    }

    @Test
    void doesNotExpandInsideLongerAsciiWord() {
        String spec = "pg=postgresql";
        assertEquals("pgbouncer 连接池", QueryAliases.expand("pgbouncer 连接池", spec));
        assertEquals("PGP 加密", QueryAliases.expand("PGP 加密", spec));
        assertEquals("x_pg_y", QueryAliases.expand("x_pg_y", spec));
    }

    @Test
    void matchIsCaseInsensitive() {
        assertEquals("用 PG 连库 postgresql", QueryAliases.expand("用 PG 连库", "pg=postgresql"));
    }

    @Test
    void repeatedEntriesAddVariants() {
        assertEquals("pg 迁移 postgresql postgressql postgres",
                QueryAliases.expand("pg 迁移", "pg=postgresql,pg=postgressql,pg=postgres"));
    }

    @Test
    void alreadyPresentTargetIsNotDuplicated() {
        String expanded = QueryAliases.expand("pg 和 postgresql 的区别", "pg=postgresql");
        assertEquals("pg 和 postgresql 的区别", expanded);
    }

    @Test
    void unmatchedAliasLeavesQueryUntouched() {
        assertEquals("kafka 消费积压", QueryAliases.expand("kafka 消费积压", "pg=postgresql"));
        assertEquals("kafka 消费积压", QueryAliases.expand("kafka 消费积压", ""));
        assertEquals("kafka 消费积压", QueryAliases.expand("kafka 消费积压", null));
    }

    @Test
    void malformedEntriesAreIgnored() {
        assertEquals("pg 迁移 postgresql",
                QueryAliases.expand("pg 迁移", "nonsense,=x,pg=,pg=postgresql"));
    }

    @Test
    void blankQueryStaysBlank() {
        assertEquals("", QueryAliases.expand("", "pg=postgresql"));
        assertEquals("  ", QueryAliases.expand("  ", "pg=postgresql"));
    }

    @Test
    void severalAbbreviationsCanExpandTogether() {
        String expanded = QueryAliases.expand("pg 和 es 的数据", "pg=postgresql,es=elasticsearch");
        assertTrue(expanded.contains("postgresql"), expanded);
        assertTrue(expanded.contains("elasticsearch"), expanded);
        assertTrue(expanded.startsWith("pg 和 es 的数据"), expanded);
    }
}