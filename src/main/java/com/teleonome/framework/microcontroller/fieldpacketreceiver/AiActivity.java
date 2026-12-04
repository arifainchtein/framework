package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.util.LinkedHashMap;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What Claude is working on right now (2026-12-04), for the AI banner under the Home page pills: GET
 * /fieldrecords/ai.json (FieldRecordPages) -> {"Active": true|false, "Work": [{"Kind", "What", "Since"}]}.
 * FieldRecordAnalyzer (a visit's analysis) and InputIdentifier (a bag's label) call start() before a request and
 * end() after it, whatever happened. Kept apart from them: those classes need the Anthropic SDK, the pages must not.
 */
public class AiActivity {

	private static final Map<Long, JSONObject> WORK = new LinkedHashMap<Long, JSONObject>();
	private static long next = 1;

	// kind: "Analysis" | "Input"; what: e.g. "Big Meyer lemon, visit of 2026-12-03 09:38". Returns the id for end().
	public static synchronized long start(String kind, String what) {
		long id = next++;
		WORK.put(id, new JSONObject().put("Kind", kind).put("What", what).put("Since", System.currentTimeMillis()));
		return id;
	}

	public static synchronized void end(long id) {
		WORK.remove(id);
	}

	public static synchronized JSONObject status() {
		JSONArray work = new JSONArray();
		for (JSONObject w : WORK.values()) work.put(new JSONObject(w.toString()));
		return new JSONObject().put("Active", work.length() > 0).put("Work", work).put("Now", System.currentTimeMillis());
	}
}
