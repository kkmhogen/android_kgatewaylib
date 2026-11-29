package com.kkmcn.kgatewaylib.security;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 从设备回报的原始文本中取出 JSON 对象。
 *
 * <p>BLE 通道按 \n 分帧，回报可能带首尾换行或多余空白，因此不能直接构造 JSONObject。
 */
public final class JsonUtil {

    private JsonUtil() {
    }

    /** 取第一段完整的 {...} 并解析。找不到返回 null，格式错误抛 JSONException。 */
    public static JSONObject firstObject(String text) throws JSONException {
        if (text == null) {
            return null;
        }
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        // 用括号配对找出对象边界，避免把后续内容一起吞进去。
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return new JSONObject(text.substring(start, i + 1));
                }
            }
        }
        return null;
    }

    /** 去掉缓冲区里的换行与控制字符，便于日志与比较。 */
    public static String trimControl(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x20 || c == '\t') {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
