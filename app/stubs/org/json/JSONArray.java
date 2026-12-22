package org.json;
public class JSONArray {
    public JSONArray() {}
    public JSONArray(String json) {}
    public JSONArray put(Object value) { return this; }
    public int length() { return 0; }
    public JSONObject optJSONObject(int index) { return null; }
    public String toString() { return "[]"; }
}
