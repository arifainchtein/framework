package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Chats with Claude about one plant or bed (2026-12-05, Ari: "a button to start a chat based on the current data").
 * The plant page's "Chat with Claude" button sends a startChat action with the 6-digit code; once the Async Cycle has
 * accepted the code, create() takes a snapshot of the record as it stands - the readings, notes, analyses, care log,
 * Claude's current advice and the newest visit's photos - and the chat page opens. Each question then goes to
 * POST /fieldchat/<chat id> (FieldPacketListener -> FieldRecordChat, which has the Anthropic SDK) with no code: the
 * chat id is the permission, and only for OPEN_FOR_MS and MAX_QUESTIONS, so an old chat can't be used to spend.
 *
 * FieldPackets/chats/<chat id>.json:
 *   {"Chat Id", "Record Id", "Plant", "Created", "Created Ms", "Context": the record as text, "Photos": [{"File", "Visit Time"}],
 *    "Pending": true while Claude answers, "Messages": [{"Role": "user"|"assistant", "Text", "At", "Model"?, "Cost USD"?,
 *    "Failed"?: true, "Error"?}]}
 * A question whose request failed is kept, marked Failed, and left out of what is sent to Claude after it.
 * Kept apart from FieldRecordChat so the pages never load the Anthropic SDK.
 */
public class FieldChats {

	public static final String DIR = "chats";
	public static final String CHAT_ID_PATTERN = "chat-[0-9a-f]{32}";
	public static final long OPEN_FOR_MS = 6 * 3600 * 1000L;
	public static final int MAX_QUESTIONS = 30;
	public static final int MAX_QUESTION_CHARS = 4000;
	static final int MAX_PHOTOS = 6;
	private static final int MAX_VISITS = 10;
	private static final int MAX_CARE = 40;
	static final Object LOCK = new Object();

	public static File file(FieldPacketSettings s, String chatId) {
		if (chatId == null || !chatId.matches(CHAT_ID_PATTERN)) return null;
		return new File(new File(s.root, DIR), chatId + ".json");
	}

	public static JSONObject read(FieldPacketSettings s, String chatId) throws IOException {
		File f = file(s, chatId);
		if (f == null || !f.isFile()) return null;
		synchronized (LOCK) {
			return FieldSubjects.readJson(f);
		}
	}

	static void write(FieldPacketSettings s, JSONObject chat) throws IOException {
		synchronized (LOCK) {
			FieldPacketStore.writeJson(file(s, chat.getString("Chat Id")), chat);
		}
	}

	// Still taking questions: younger than OPEN_FOR_MS, fewer than MAX_QUESTIONS asked.
	public static boolean open(JSONObject chat) {
		return System.currentTimeMillis() - chat.optLong("Created Ms") < OPEN_FOR_MS && questions(chat) < MAX_QUESTIONS;
	}

	public static int questions(JSONObject chat) {
		JSONArray m = chat.optJSONArray("Messages");
		int n = 0;
		for (int i = 0; m != null && i < m.length(); i++) if ("user".equals(m.getJSONObject(i).optString("Role"))) n++;
		return n;
	}

	// The startChat action (FieldRecordActions): the snapshot of the record, and a new chat id.
	public static String create(FieldPacketSettings s, String recordId) throws IOException, FieldPacketException {
		File rf = FieldSubjects.recordFile(s, recordId);
		if (rf == null) throw new FieldPacketException("no plant or bed " + recordId);
		JSONObject record;
		synchronized (FieldPacketStore.RECORD_LOCK) {
			record = FieldSubjects.readJson(rf);
		}
		String id = "chat-" + java.util.UUID.randomUUID().toString().replace("-", "");
		JSONObject chat = new JSONObject().put("Chat Id", id).put("Record Id", recordId).put("Plant", record.optString("Plant"))
				.put("Created", FieldSubjects.now()).put("Created Ms", System.currentTimeMillis())
				.put("Context", context(record) + IrrigationSchedule.forPlant(s, record.optString("Area"))).put("Photos", photos(s, recordId, record))
				.put("Pending", false).put("Messages", new JSONArray());
		write(s, chat);
		return id + ": a chat about " + record.optString("Plant");
	}

	// A plant's chats, newest first.
	public static List<JSONObject> forRecord(FieldPacketSettings s, String recordId) throws IOException {
		List<JSONObject> out = new ArrayList<JSONObject>();
		File[] files = new File(s.root, DIR).listFiles((d, n) -> n.matches(CHAT_ID_PATTERN + "\\.json"));
		for (int i = 0; files != null && i < files.length; i++) {
			JSONObject c;
			synchronized (LOCK) {
				try {
					c = FieldSubjects.readJson(files[i]);
				} catch (Exception e) {
					continue;
				}
			}
			if (recordId.equals(c.optString("Record Id"))) out.add(c);
		}
		out.sort((a, b) -> Long.compare(b.optLong("Created Ms"), a.optLong("Created Ms")));
		return out;
	}

	// The newest visit's photos that are on disk (up to MAX_PHOTOS), sent with the first question.
	private static JSONArray photos(FieldPacketSettings s, String recordId, JSONObject record) {
		JSONArray out = new JSONArray();
		JSONArray visits = record.optJSONArray("Visits");
		for (int i = (visits == null ? 0 : visits.length()) - 1; i >= 0 && out.length() == 0; i--) {
			JSONObject v = visits.getJSONObject(i);
			JSONArray p = v.optJSONArray("Photos");
			for (int j = 0; p != null && j < p.length() && out.length() < MAX_PHOTOS; j++) {
				String name = p.getJSONObject(j).optString("File");
				if (FieldPacketStore.recordFile(s, recordId, name) != null) out.put(new JSONObject().put("File", name).put("Visit Time", v.optString("Visit Time")));
			}
		}
		return out;
	}

	// The record as text, for the first message of the chat.
	static String context(JSONObject r) {
		StringBuilder sb = new StringBuilder();
		sb.append("Today on Annabelle's clock: ").append(FieldSubjects.now()).append("\n");
		sb.append(r.optString("Record Type", FieldSubjects.TYPE_PLANT)).append(": ").append(r.optString("Plant")).append("\n");
		if (!r.optString("Area").isEmpty()) sb.append("Area: ").append(r.optString("Area")).append("\n");
		if (!r.optString("Size").isEmpty()) sb.append("Size: ").append(r.optString("Size")).append("\n");
		if (!r.optString("Created").isEmpty()) sb.append("Record since: ").append(r.optString("Created")).append("\n");
		JSONObject rec = FieldRecordPages.recommendation(r);
		if (rec != null) {
			sb.append("Your current advice: ");
			if (rec.has("Irrigate Litres")) sb.append("irrigate ").append(rec.opt("Irrigate Litres")).append(" L; ");
			sb.append(rec.optBoolean("Fertilize") ? "fertilize" : "no feed needed");
			if (!rec.optString("Why").isEmpty()) sb.append(" - ").append(rec.optString("Why"));
			sb.append("\n");
		}

		JSONArray visits = r.optJSONArray("Visits");
		int n = visits == null ? 0 : visits.length();
		sb.append("\nVisits, oldest first").append(n > MAX_VISITS ? " (the last " + MAX_VISITS + " of " + n + ")" : "").append(":\n");
		if (n == 0) sb.append("None yet.\n");
		for (int i = Math.max(0, n - MAX_VISITS); i < n; i++) {
			JSONObject v = visits.getJSONObject(i);
			sb.append("- ").append(v.optString("Visit Time")).append("\n");
			if (!v.optString("Note").isEmpty()) sb.append("  Farmer's note: ").append(v.optString("Note")).append("\n");
			JSONArray readings = v.optJSONArray("Readings");
			for (int j = 0; readings != null && j < readings.length(); j++) {
				JSONObject x = readings.getJSONObject(j);
				sb.append(String.format("  Reading %s: moisture %s %%, soil temp %s C, pH %s, EC %s uS/cm, N %s, P %s, K %s mg/kg (estimated), salt %s%n",
						x.optString("time"), x.opt("moist"), x.opt("temp"), x.opt("ph"), x.opt("ec"), x.opt("n"), x.opt("p"), x.opt("k"), x.opt("salt")));
			}
			if (readings == null || readings.length() == 0) sb.append("  No soil readings this visit.\n");
			JSONArray photos = v.optJSONArray("Photos");
			sb.append("  Photos: ").append(photos == null ? 0 : photos.length()).append(i == n - 1 ? " (attached above, up to " + MAX_PHOTOS + ")" : " (not attached)").append("\n");
			JSONArray analyses = v.optJSONArray("Analyses");
			if (analyses != null && analyses.length() > 0) {
				JSONObject a = analyses.getJSONObject(analyses.length() - 1);
				sb.append("  Your analysis then (").append(a.optString("Created")).append("): ").append(a.optString("Text")).append("\n");
			}
		}

		JSONArray care = r.optJSONArray("Care");
		int c = care == null ? 0 : care.length();
		sb.append("\nCare log, oldest first").append(c > MAX_CARE ? " (the last " + MAX_CARE + " of " + c + ")" : "").append(":\n");
		if (c == 0) sb.append("Nothing recorded.\n");
		for (int i = Math.max(0, c - MAX_CARE); i < c; i++) {
			JSONObject e = care.getJSONObject(i);
			sb.append("- ").append(e.optString("Time")).append(" ").append(e.optString("Kind"));
			if (e.has("Litres")) sb.append(" ").append(e.opt("Litres")).append(" L");
			JSONArray in = e.optJSONArray("Inputs");
			for (int j = 0; in != null && j < in.length(); j++) {
				JSONObject x = in.getJSONObject(j);
				sb.append(j == 0 ? " " : " + ").append(x.opt("Amount")).append(" ").append(x.optString("Unit")).append(" ")
						.append(x.optString("Name").isEmpty() ? x.optString("Input Id") : x.optString("Name"));
			}
			if (!e.optString("Note").isEmpty()) sb.append(" - ").append(e.optString("Note"));
			sb.append("\n");
		}
		return sb.toString();
	}
}
