package com.gt.kb.distill;

import com.gt.kb.model.KnowledgeBlock;

import java.util.List;

/**
 * 提炼辅助的预留接口：把原始层块交给外部模型，产出若干候选新块交由人确认。
 *
 * 本阶段只有人工提炼流程，不接任何模型；接口先定下来，
 * 接入时实现类只负责生成草稿，落盘仍然走 DistillWorkflow 这一条路。
 */
public interface DistillAssistant {

    /** 一条候选草稿：标题与正文，属性（src/draft）由调用方统一补。 */
    record DraftBlock(String title, String body) {
    }

    List<DraftBlock> suggest(KnowledgeBlock rawBlock);
}