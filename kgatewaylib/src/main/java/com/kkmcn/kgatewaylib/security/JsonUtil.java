package com.kkmcn.kgatewaylib.security;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Extract a JSON object from raw text returned by the device.
 *
 * <p>The BLE channel is framed by {@code \n}; responses may include leading/trailing
 * newlines or extra whitespace, so they cannot be passed directly to {@link JSONObject}.
 */
public final class JsonUtil {

    private JsonUtil() {
    }

    /**
     * Parse the first complete {@code {...}} object.
     * Returns null if none is found; throws {@link JSONException} on bad JSON.
     */
    public static JSONObject firstObject(String text) throws JSONException {
        if (text == null) {
            return null;
        }
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        // Brace matching finds the object boundary without swallowing trailing text.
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

    /** Strip newlines and control characters for logging / comparison. */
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
