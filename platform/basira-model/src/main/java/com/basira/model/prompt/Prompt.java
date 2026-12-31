package com.basira.model.prompt;

/** 提示词模板（2.2）。version = 0 表示代码内置的默认模板（尚未在管理台发布任何版本时使用）。 */
public record Prompt(String id, String capability, String modelFamily, int version, String systemText, String userTemplate) {
}
