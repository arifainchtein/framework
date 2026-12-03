package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.io.IOException;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * CareRound packets (version 1, from PaulaDeployer's "Care Round", 2026-12-04): one walk through an area, watering
 * and feeding many plants and beds, entered on the phone (connected to Paula's own WiFi in the orchard), kept on the
 * Pi and sent here as one packet with Paula's code - so twenty trees are one send and one Async Cycle, not forty
 * popups. data.json:
 *   {"area", "time": "yyyy-MM-dd HH:mm" (local, the time of the whole round), "note" (the round's),
 *    "savedAt", "createdUtc",
 *    "entries": [{"target": "<record id>", "name": "<its name when the round was made>",
 *                 "litres": 20 (watered, optional),
 *                 "inputs": [{"inputId", "name", "amount", "unit": "g"|"kg"|"ml"|"L"}] (fed, optional),
 *                 "note"?}]}
 * An entry with litres becomes an Irrigated care entry, one with inputs a Fertilized one (both: two entries, same
 * time). The round's note goes on every entry, after the entry's own. All or nothing (FieldSubjects.addCareRound):
 * a deleted tree or input, or a bad amount, rejects the whole packet with the plant's name; Paula shows the reason
 * (GET /fieldpacket/<id>) and the round can be fixed and sent again (a re-send of a rejected packet replaces it).
 * Each care entry carries "Round Id" = the Packet Id.
 */
public class CareRoundPacketProcessor extends FieldPacketProcessor {

	public JSONObject process(FieldPacket packet, FieldPacketSettings settings) throws FieldPacketException, IOException {
		if (packet.getPacketVersion() != 1) throw new FieldPacketException("CareRound version " + packet.getPacketVersion() + " is not known (1 is)");
		JSONObject data = packet.json("data.json");
		String time = data.optString("time", "").trim();
		String roundNote = data.optString("note", "").trim();
		JSONArray given = data.optJSONArray("entries");
		if (given == null || given.length() == 0) throw new FieldPacketException("the round has no entries");
		JSONArray entries = new JSONArray();
		for (int i = 0; i < given.length(); i++) {
			JSONObject g = given.optJSONObject(i);
			if (g == null) throw new FieldPacketException("entry " + (i + 1) + " is not an entry");
			String target = g.optString("target", "").trim();
			if (target.isEmpty()) throw new FieldPacketException("entry " + (i + 1) + " says no plant or bed");
			String note = g.optString("note", "").trim();
			if (!roundNote.isEmpty()) note = note.isEmpty() ? roundNote : note + "\n" + roundNote;
			JSONObject base = new JSONObject().put("Record Id", target).put("Name", g.optString("name", "")).put("Time", time).put("Note", note);
			boolean any = false;
			if (g.has("litres")) {
				entries.put(new JSONObject(base.toString()).put("Kind", "Irrigated").put("Litres", g.optDouble("litres", Double.NaN)));
				any = true;
			}
			JSONArray inputs = g.optJSONArray("inputs");
			if (inputs != null && inputs.length() > 0) {
				JSONArray in = new JSONArray();
				for (int j = 0; j < inputs.length(); j++) {
					JSONObject x = inputs.optJSONObject(j);
					if (x == null) continue;
					in.put(new JSONObject().put("Input Id", x.optString("inputId")).put("Amount", x.optDouble("amount", Double.NaN)).put("Unit", x.optString("unit")));
				}
				entries.put(new JSONObject(base.toString()).put("Kind", "Fertilized").put("Inputs", in));
				any = true;
			}
			if (!any) throw new FieldPacketException((g.optString("name").isEmpty() ? target : g.optString("name")) + ": neither litres nor fertilizer");
		}
		String result = FieldSubjects.addCareRound(settings, packet.getPacketId(), entries);
		// no single record: the writer logs the summary; the records' pointer denes are kept by syncDenome as usual
		return new JSONObject().put("Summary", (data.optString("area").isEmpty() ? "" : data.optString("area") + ", ") + result);
	}
}
