package org.json;
public class JSONObject {
    public JSONObject() {}
    public JSONObject(String json) {}
    public boolean has(String name) { return false; }
    public Object opt(String name) { return null; }
    public JSONObject getJSONObject(String name) { return null; }
    public JSONObject optJSONObject(String name) { return null; }
    public String optString(String name, String fallback) { return fallback; }
    public String optString(String name) { return ""; }
    public int optInt(String name, int fallback) { return fallback; }
    public boolean optBoolean(String name, boolean fallback) { return fallback; }
    public JSONObject put(String name, Object value) { return this; }
    public JSONObject put(String name, boolean value) { return this; }
    public JSONObject put(String name, int value) { return this; }
    public String toString() { return "{}"; }
}
