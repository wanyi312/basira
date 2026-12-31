package com.basira.model.provider;

/**
 * 调用的用途（4.5）。PIPELINE：批量处理（作业步骤、知识库向量化、模型评测），模型满了就排队；
 * INTERACTIVE：页面上的同步调用和问答，可以使用为它预留的并发名额，满了只等几秒。
 */
public enum Usage {
    PIPELINE, INTERACTIVE
}
