package com.gt.kb.source;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** 挂载配置的解析：别名=路径、分号分隔、保留名与非法项跳过。 */
class MountedSourcesTest {

    @Test
    @DisplayName("按书写顺序解析别名=路径，分号（中英文）分隔，两侧空白去掉")
    void parseKeepsOrderAndTrims() {
        Map<String, String> parsed = MountedSources.parse(
                " shared = D:/a/snap ;  team=//nas/kb；third=/tmp/x\n");

        assertEquals(List.of("shared", "team", "third"), List.copyOf(parsed.keySet()));
        assertEquals("D:/a/snap", parsed.get("shared"));
        assertEquals("//nas/kb", parsed.get("team"));
        assertEquals("/tmp/x", parsed.get("third"));
    }

    @Test
    @DisplayName("local 是保留名；缺别名、缺路径、别名带冒号的项跳过")
    void rejectsReservedAndMalformedEntries() {
        Map<String, String> parsed = MountedSources.parse(
                "local=D:/x; noeq; =D:/y; shared=; a:b=D:/z; good=D:/g");

        assertEquals(Map.of("good", "D:/g"), parsed);
        assertFalse(parsed.containsKey("local"));
        assertFalse(parsed.containsKey("a:b"));
    }

    @Test
    @DisplayName("空配置或 null 返回空表，不抛异常")
    void emptyConfigIsEmptyMap() {
        assertEquals(Map.of(), MountedSources.parse(null));
        assertEquals(Map.of(), MountedSources.parse("  "));
        assertEquals(Map.of(), MountedSources.parse(";;；"));
    }
}