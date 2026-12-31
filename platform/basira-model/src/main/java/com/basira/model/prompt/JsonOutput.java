package com.basira.model.prompt;

import com.basira.model.provider.ModelCallException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;

/** 解析模型输出的 JSON 对象（容忍 Markdown 代码块包裹）；不是 JSON 对象时视为结构校验失败。 */
public final class JsonOutput {

    private JsonOutput() {
    }

    public static Map<String, Object> parse(ObjectMapper json, String text) {
        String t = text == null ? "" : text.strip();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            int end = t.lastIndexOf("```");
            t = nl > 0 && end > nl ? t.substring(nl + 1, end).strip() : t;
        }
        int start = t.indexOf('{');
        int stop = t.lastIndexOf('}');
        if (start < 0 || stop <= start) {
            throw ModelCallException.invalidOutput("output is not a JSON object");
        }
        try {
            return json.readValue(t.substring(start, stop + 1), new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            throw ModelCallException.invalidOutput("output is not valid JSON");
        }
    }
}
