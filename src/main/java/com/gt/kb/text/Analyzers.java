package com.gt.kb.text;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.cn.smart.SmartChineseAnalyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 分词器工厂与切词工具，本地 Lucene 索引与挂载的只读快照共用。
 *
 * 两边必须用同一套分词，否则快照里搜不到的词在本地索引里能搜到（或反过来），
 * 跨源检索的排序就没法解释。切换分词器需要全量重建索引（index.analyzer 已标 needsReindex）。
 */
public final class Analyzers {

    private Analyzers() {
    }

    public static Analyzer forName(String name) {
        if ("smartcn".equalsIgnoreCase(name)) {
            return new SmartChineseAnalyzer();
        }
        return new StandardAnalyzer();
    }

    public static List<String> terms(Analyzer analyzer, String field, String text) throws IOException {
        List<String> terms = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return terms;
        }
        try (TokenStream ts = analyzer.tokenStream(field, text)) {
            CharTermAttribute attr = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) {
                terms.add(attr.toString());
            }
            ts.end();
        }
        return terms;
    }
}