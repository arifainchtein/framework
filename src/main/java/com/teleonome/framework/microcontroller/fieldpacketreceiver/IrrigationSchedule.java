package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The weekly irrigation schedule (2026-12-27, Ari: after 28 mm of rain and cold days "every 2 days" said the hops were
 * late while their soil was very moist): the Today page's "Generate Irrigation Schedule" sends the soil data, the
 * rain, the waterings and the forecast to Claude (IrrigationPlanner, which has the Anthropic SDK) and shows what it
 * recommends. "Accept schedule" (the acceptSchedule action, with the code) puts it in force until its last day:
 * the Today page, the area calendars and the areas' colours then follow its days instead of "Irrigate Every Days" and
 * "Irrigate At Temperature", and it goes into the denome (dene "Irrigation Schedule" of Purpose:Field Records <Area>,
 * FieldPacketReceiverWriter), for Annabelle to send to Edna, the irrigation controller. cancelSchedule ends it early.
 *
 * FieldPackets/irrigation-schedule.json, the last one made:
 *   {"Schedule"?: {"Created", "Created Ms", "Model", "Cost USD", "Note", "Context", "Dates": [7 days], "Analysis", "Summary",
 *    "Areas": [{"Area", "Why", "Check", "Days": {"yyyy-MM-dd": {"Litres", "Why"}}}], "Cautions": [..]},
 *    "Accepted"?: the schedule in force, as it was when accepted, + "Accepted At" (a newer "Schedule" does not replace it),
 *    "Error"? (the last request failed; the schedule before it is kept), "Runs": {"Date", "Count"},
 *    "Changes"?: [{"At", "Created Ms", "Area", "Day", "Change": "Cancelled"|"Modified", "Litres", "New Day"?, "New Litres"?, "Note"}]}
 * One area's day of the schedule in force can be cancelled or modified (2026-12-31, Ari: the weather changed, Tuesday's
 * watering was not needed, and the areas stayed red): changeDay edits that area's "Days" in "Accepted", so everything that
 * follows them (tasks, colours, denome, devices.digitalstables.com) follows the change. The area then also has
 * "Cancelled"?: {"yyyy-MM-dd": {"Litres", "Why", "Note", "At"}} and "Settled Before"? (see acceptedDays).
 * FieldPackets/forecast-days.json: the forecast day by day (noteForecast), and the days gone by, so Claude knows how
 * warm the past week was: {"Downloaded", "Days": {"yyyy-MM-dd": {"Noted", "Min", "Max", "Rain mm", "Rain Chance",
 * "Wind Max", "Humidity Min", "First Hour", "Last Hour"}}}
 * Kept apart from IrrigationPlanner so the pages never load the Anthropic SDK.
 */
public class IrrigationSchedule {

	public static final String FILE = "irrigation-schedule.json";
	public static final String FORECAST_FILE = "forecast-days.json";
	public static final int DAYS = 7;
	public static final int MAX_NOTE_CHARS = 1000;
	public static final int MAX_RUNS_PER_DAY = 10;   // the button needs no code, so this bounds what it can spend
	public static final double MAX_LITRES = 1000;
	private static final int PAST_DAYS = 14;
	private static final int KEEP_DAYS = 30;
	private static final int MAX_VISITS = 4;
	private static final int MAX_CHANGES = 100;
	private static final Object LOCK = new Object();
	private static boolean busy = false;   // a request is on its way (in memory: a restart must not leave it pending)

	// ---------------------------------------------------------------- the state

	public static JSONObject read(FieldPacketSettings s) {
		synchronized (LOCK) {
			return readFile(new File(s.root, FILE));
		}
	}

	private static JSONObject readFile(File f) {
		try {
			return f.isFile() ? FieldSubjects.readJson(f) : new JSONObject();
		} catch (Exception e) {
			return new JSONObject();   // unreadable: as if there were none
		}
	}

	public static boolean pending() {
		synchronized (LOCK) {
			return busy;
		}
	}

	// Takes the one place there is; null, or why not.
	static String begin(FieldPacketSettings s) throws IOException {
		synchronized (LOCK) {
			if (busy) return "Claude is already working on it.";
			JSONObject j = read(s), runs = j.optJSONObject("Runs");
			String today = LocalDate.now().toString();
			int count = runs != null && today.equals(runs.optString("Date")) ? runs.optInt("Count") : 0;
			if (count >= MAX_RUNS_PER_DAY) return "It was made " + count + " times today already - again tomorrow.";
			j.put("Runs", new JSONObject().put("Date", today).put("Count", count + 1));
			FieldPacketStore.writeJson(new File(s.root, FILE), j);
			busy = true;
			return null;
		}
	}

	// schedule, or null with the error; always frees the place
	static void finish(FieldPacketSettings s, JSONObject schedule, String error) throws IOException {
		synchronized (LOCK) {
			busy = false;
			JSONObject j = read(s);
			j.remove("Error");
			if (schedule != null) j.put("Schedule", schedule);
			else j.put("Error", error);
			FieldPacketStore.writeJson(new File(s.root, FILE), j);
		}
	}

	// ---------------------------------------------------------------- accepted (2026-12-27)

	// createdMs: the schedule the farmer was looking at - a newer one made meanwhile is not accepted unseen
	public static String accept(FieldPacketSettings s, long createdMs) throws IOException, FieldPacketException {
		synchronized (LOCK) {
			JSONObject j = read(s), p = j.optJSONObject("Schedule");
			if (p == null || p.optLong("Created Ms") != createdMs) throw new FieldPacketException("a newer schedule was made since - look at that one first");
			if (over(p)) throw new FieldPacketException("that schedule's days are over - generate it again");
			JSONObject accepted = new JSONObject(p.toString());
			accepted.remove("Context");
			j.put("Accepted", accepted.put("Accepted At", FieldSubjects.now()));
			FieldPacketStore.writeJson(new File(s.root, FILE), j);
			return "Irrigation schedule accepted, in force until " + lastDate(p);
		}
	}

	public static String cancel(FieldPacketSettings s) throws IOException, FieldPacketException {
		synchronized (LOCK) {
			JSONObject j = read(s);
			if (j.remove("Accepted") == null) throw new FieldPacketException("no irrigation schedule is in force");
			FieldPacketStore.writeJson(new File(s.root, FILE), j);
			return "The irrigation schedule is no longer in force; the areas' settings are used again";
		}
	}

	// One area's day of the schedule in force (2026-12-31). cancel: that day needs no irrigation. Otherwise it is given
	// newLitres on newDay (the same day or another); a cancelled day can be put back this way. createdMs: the schedule the
	// farmer was looking at.
	public static String changeDay(FieldPacketSettings s, long createdMs, String area, String day, boolean cancel, String newDay, double newLitres, String note) throws IOException, FieldPacketException {
		note = note == null ? "" : note.trim();
		if (note.length() > MAX_NOTE_CHARS) throw new FieldPacketException("that note is too long - " + MAX_NOTE_CHARS + " characters at most");
		String today = LocalDate.now().toString();
		List<JSONObject> subjects = FieldSubjects.subjects(s);   // before LOCK: FieldRecordsSync takes the records' lock first, then this one
		synchronized (LOCK) {
			JSONObject j = read(s), accepted = j.optJSONObject("Accepted"), a = null;
			if (accepted == null || over(accepted)) throw new FieldPacketException("no irrigation schedule is in force");
			if (accepted.optLong("Created Ms") != createdMs) throw new FieldPacketException("another schedule was accepted since - look at that one first");
			JSONArray areas = accepted.getJSONArray("Areas");
			for (int i = 0; i < areas.length(); i++) if (areas.getJSONObject(i).optString("Area").equals(area)) a = areas.getJSONObject(i);
			if (a == null) throw new FieldPacketException("the schedule has no area " + area);
			JSONObject days = a.getJSONObject("Days"), cancelled = a.optJSONObject("Cancelled");
			if (cancelled == null) cancelled = new JSONObject();
			boolean back = !days.has(day);
			JSONObject was = back ? cancelled.optJSONObject(day) : days.getJSONObject(day);
			if (was == null || (back && cancel)) throw new FieldPacketException("no irrigation of " + area + " is scheduled for " + day);
			if (!back && day.compareTo(today) <= 0 && !day.equals(String.valueOf(waitingFor(acceptedDays(accepted, area), subjects, area)))) {
				throw new FieldPacketException("nothing in " + area + " waits for the irrigation of " + day + " any more");
			}
			JSONObject change = new JSONObject().put("At", FieldSubjects.now()).put("Created Ms", createdMs).put("Area", area).put("Day", day)
					.put("Change", cancel ? "Cancelled" : "Modified").put("Litres", was.optDouble("Litres")).put("Note", note);
			String result;
			if (cancel) {
				days.remove(day);
				cancelled.put(day, new JSONObject(was.toString()).put("Note", note).put("At", change.getString("At")));
				result = area + ": irrigation of " + day + " cancelled";
			} else {
				if (!(newLitres > 0) || newLitres > MAX_LITRES) throw new FieldPacketException("the litres must be more than 0 and at most " + (long) MAX_LITRES);
				boolean known = false;
				for (Object d : accepted.getJSONArray("Dates")) if (d.equals(newDay)) known = true;
				boolean moved = !newDay.equals(day);
				if (!known || ((moved || back) && newDay.compareTo(today) < 0)) throw new FieldPacketException("choose a day from today to " + lastDate(accepted));
				if (moved && days.has(newDay)) throw new FieldPacketException(area + " is already to be irrigated on " + newDay + " - modify that day instead");
				days.remove(day);
				cancelled.remove(day);
				cancelled.remove(newDay);
				days.put(newDay, new JSONObject().put("Litres", newLitres).put("Why", note.isEmpty() ? was.optString("Why") : note));
				change.put("New Day", newDay).put("New Litres", newLitres);
				result = area + ": irrigate " + newLitres + " L each on " + newDay + (moved ? " instead of " + day : "");
			}
			if (cancelled.length() > 0) a.put("Cancelled", cancelled);
			else a.remove("Cancelled");
			if (!days.has(day) && day.compareTo(today) <= 0 && day.compareTo(a.optString("Settled Before")) > 0) a.put("Settled Before", day);
			JSONArray old = j.optJSONArray("Changes"), changes = new JSONArray();
			for (int i = old == null ? 0 : Math.max(0, old.length() - MAX_CHANGES + 1); old != null && i < old.length(); i++) changes.put(old.get(i));
			j.put("Changes", changes.put(change));
			FieldPacketStore.writeJson(new File(s.root, FILE), j);
			return result;
		}
	}

	// The scheduled day an area's plants and beds still wait for (due), or null.
	static LocalDate waitingFor(JSONObject days, List<JSONObject> subjects, String area) {
		for (JSONObject r : subjects) {
			LocalDate d = days != null && area.equals(r.optString("Area")) ? due(days, r) : null;
			if (d != null) return d;   // the same one for every plant: the latest scheduled day up to today
		}
		return null;
	}

	// the accepted schedule while its days last, or null
	public static JSONObject accepted(FieldPacketSettings s) {
		return accepted(s.root);
	}

	// root: the Field Packets Directory (FieldRecordsSync has only that)
	public static JSONObject accepted(File root) {
		synchronized (LOCK) {
			JSONObject a = readFile(new File(root, FILE)).optJSONObject("Accepted");
			return a == null || over(a) ? null : a;
		}
	}

	static boolean over(JSONObject schedule) {
		return lastDate(schedule).compareTo(LocalDate.now().toString()) < 0;
	}

	public static String lastDate(JSONObject schedule) {
		JSONArray d = schedule.optJSONArray("Dates");
		return d == null || d.length() == 0 ? "" : d.optString(d.length() - 1);
	}

	// The days of the schedule in force for an area, {"yyyy-MM-dd": {"Litres", "Why"}} (empty: none to irrigate), or null
	// when none is in force or it says nothing of the area - then the area's own settings hold. Without the days before
	// "Settled Before", a due day that was cancelled or moved: a plant that missed Monday was waiting for Tuesday's, and
	// must not turn late for Monday when Tuesday is cancelled.
	public static JSONObject acceptedDays(JSONObject accepted, String area) {
		JSONArray areas = accepted == null ? null : accepted.optJSONArray("Areas");
		for (int i = 0; areas != null && i < areas.length(); i++) if (area.equals(areas.getJSONObject(i).optString("Area"))) {
			JSONObject days = areas.getJSONObject(i).optJSONObject("Days"), left = new JSONObject();
			String settled = areas.getJSONObject(i).optString("Settled Before");
			if (days == null || settled.isEmpty()) return days;
			for (String d : days.keySet()) if (d.compareTo(settled) >= 0) left.put(d, days.get(d));
			return left;
		}
		return null;
	}

	// The days cancelled for an area, {"yyyy-MM-dd": {"Litres", "Why", "Note", "At"}}; empty when there are none.
	public static JSONObject cancelledDays(JSONObject accepted, String area) {
		JSONArray areas = accepted == null ? null : accepted.optJSONArray("Areas");
		JSONObject c = null;
		for (int i = 0; areas != null && i < areas.length(); i++) if (area.equals(areas.getJSONObject(i).optString("Area"))) c = areas.getJSONObject(i).optJSONObject("Cancelled");
		return c == null ? new JSONObject() : c;
	}

	// The areas as FieldSubjects.areas has them, each with its days as "Accepted Days" when a schedule is in force. For
	// showing only: never written back to areas.json.
	public static JSONArray areas(FieldPacketSettings s) throws IOException {
		JSONArray areas = FieldSubjects.areas(s);
		JSONObject accepted = accepted(s);
		for (int i = 0; accepted != null && i < areas.length(); i++) {
			JSONObject days = acceptedDays(accepted, areas.getJSONObject(i).optString("Name"));
			if (days != null) areas.getJSONObject(i).put("Accepted Days", days);
		}
		return areas;
	}

	// The scheduled day a plant or bed still waits for: the latest one up to today, unless it was irrigated on it or
	// since. null when nothing is due.
	static LocalDate due(JSONObject days, JSONObject r) {
		LocalDate today = LocalDate.now(), day = null;
		for (String k : days.keySet()) {
			LocalDate d = LocalDate.parse(k);
			if (!d.isAfter(today) && (day == null || d.isAfter(day))) day = d;
		}
		if (day == null) return null;
		long since = FieldSubjects.daysSince(r, "Irrigated");
		return since >= 0 && !today.minusDays(since).isBefore(day) ? null : day;
	}

	// The next scheduled day from that one on, or null.
	static LocalDate next(JSONObject days, LocalDate from) {
		LocalDate day = null;
		for (String k : days.keySet()) {
			LocalDate d = LocalDate.parse(k);
			if (!d.isBefore(from) && (day == null || d.isBefore(day))) day = d;
		}
		return day;
	}

	// ---------------------------------------------------------------- the forecast, day by day

	// rows: the "Weather Forecast" dene's slots, 3 hours apart, in the order of columns; offset: the forecast's time
	// zone in seconds; downloaded: epoch seconds. A coming day is replaced by the newer forecast; today keeps the highest
	// and lowest seen today, as the forecast drops the hours already gone; a day gone by stays as it was last seen.
	public static void noteForecast(FieldPacketSettings s, JSONArray rows, List<String> columns, long offset, long downloaded) throws IOException {
		int dt = columns.indexOf("dt"), temp = columns.indexOf("temperature");
		if (dt < 0 || temp < 0) return;
		LocalDate today = LocalDate.now();
		JSONObject fresh = new JSONObject();
		for (int i = 0; i < rows.length(); i++) {
			JSONArray r = rows.optJSONArray(i);
			if (r == null || Double.isNaN(r.optDouble(temp, Double.NaN))) continue;
			java.time.LocalDateTime t = Instant.ofEpochSecond(r.optLong(dt) + offset).atZone(ZoneOffset.UTC).toLocalDateTime();
			if (t.toLocalDate().isBefore(today)) continue;
			JSONObject d = fresh.optJSONObject(t.toLocalDate().toString());
			if (d == null) fresh.put(t.toLocalDate().toString(), d = new JSONObject().put("Noted", today.toString()).put("First Hour", t.getHour()));
			d.put("Last Hour", t.getHour());
			widen(d, "Min", r.optDouble(temp), false);
			widen(d, "Max", r.optDouble(temp), true);
			widen(d, "Humidity Min", value(r, columns, "humidity"), false);
			widen(d, "Wind Max", value(r, columns, "wind"), true);
			widen(d, "Rain Chance", value(r, columns, "pop"), true);
			double rain = value(r, columns, "rain");
			if (!Double.isNaN(rain)) d.put("Rain mm", Math.round((d.optDouble("Rain mm", 0) + rain) * 100) / 100.0);
		}
		if (fresh.length() == 0) return;
		synchronized (LOCK) {
			File f = new File(s.root, FORECAST_FILE);
			JSONObject old = readFile(f), was = old.optJSONObject("Days"), days = new JSONObject();
			for (String k : was == null ? new java.util.HashSet<String>() : was.keySet()) {
				if (k.compareTo(today.toString()) < 0 && k.compareTo(today.minusDays(KEEP_DAYS).toString()) >= 0) days.put(k, was.get(k));
			}
			for (String k : fresh.keySet()) days.put(k, fresh.get(k));
			JSONObject before = was == null ? null : was.optJSONObject(today.toString()), now = fresh.optJSONObject(today.toString());
			if (before != null && today.toString().equals(before.optString("Noted"))) {
				if (now == null) days.put(today.toString(), before);
				else {
					widen(now, "Min", before.optDouble("Min"), false);
					widen(now, "Max", before.optDouble("Max"), true);
					now.put("First Hour", Math.min(now.optInt("First Hour"), before.optInt("First Hour", 24)));
				}
			}
			JSONObject out = new JSONObject().put("Downloaded", downloaded).put("Days", days);
			if (!out.similar(old)) FieldPacketStore.writeJson(f, out);
		}
	}

	private static double value(JSONArray row, List<String> columns, String name) {
		int i = columns.indexOf(name);
		return i < 0 ? Double.NaN : row.optDouble(i, Double.NaN);
	}

	private static void widen(JSONObject d, String key, double v, boolean up) {
		if (Double.isNaN(v)) return;
		double had = d.optDouble(key, Double.NaN);
		d.put(key, Double.isNaN(had) ? v : up ? Math.max(had, v) : Math.min(had, v));
	}

	// ---------------------------------------------------------------- what Claude is given

	// Everything the schedule depends on, as text. note: what the farmer typed beside the button, or "".
	static String context(FieldPacketSettings s, String note) throws IOException {
		LocalDate today = LocalDate.now();
		StringBuilder sb = new StringBuilder("Now, on the farm: ").append(day(today)).append(", ")
				.append(ZonedDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))).append("\n");
		sb.append("The ").append(DAYS).append(" days to plan: ").append(String.join(", ", dates(today))).append("\n");
		if (!note.isEmpty()) sb.append("\nThe farmer says now: ").append(note).append("\n");

		sb.append(rainAndWeather(s));

		JSONArray changes = read(s).optJSONArray("Changes");
		StringBuilder changed = new StringBuilder();
		for (int i = 0; changes != null && i < changes.length(); i++) {
			JSONObject c = changes.getJSONObject(i);
			if (c.optString("At").compareTo(today.minusDays(PAST_DAYS).toString()) < 0) continue;
			changed.append("- ").append(c.optString("At"), 0, 10).append(", ").append(c.optString("Area")).append(": the ").append(c.opt("Litres")).append(" L each of ").append(c.optString("Day"))
					.append(c.has("New Day") ? " changed to " + c.opt("New Litres") + " L each on " + c.optString("New Day") : " cancelled")
					.append(c.optString("Note").isEmpty() ? "" : "; his note: " + c.optString("Note").replaceAll("\\s+", " ")).append("\n");
		}
		if (changed.length() > 0) sb.append("\nChanges he made to the schedules you gave him, last ").append(PAST_DAYS).append(" days:\n").append(changed);

		JSONArray areas = FieldSubjects.areas(s);
		List<JSONObject> subjects = FieldSubjects.subjects(s);
		for (int i = 0; i < areas.length(); i++) {
			JSONObject a = areas.getJSONObject(i);
			List<JSONObject> here = new ArrayList<JSONObject>();
			for (JSONObject r : subjects) if (a.optString("Name").equals(r.optString("Area"))) here.add(r);
			if (here.isEmpty()) continue;
			sb.append("\nAREA: ").append(a.optString("Name")).append(" (").append(here.size()).append(here.size() == 1 ? " plant or bed" : " plants and beds").append(")\n");
			sb.append("His present rule: ").append(rule(a)).append("\n");
			for (JSONObject r : here) plant(sb, r, today);
		}
		return sb.toString();
	}

	private static String rule(JSONObject area) {
		return (area.optInt("Irrigate Every Days", 0) > 0 ? "irrigate every " + area.optInt("Irrigate Every Days") + " days" : "no number of days")
				+ (area.has("Irrigate At Temperature") ? ", and on days of " + area.optDouble("Irrigate At Temperature") + " C or more" : "")
				+ (FieldSubjects.rainCounts(area) ? "; open to the rain." : "; rain is not counted there (it may be under cover).");
	}

	// For a chat about one plant (FieldChats, 2026-12-27): the rain, the forecast, and how its area is irrigated.
	static String forPlant(FieldPacketSettings s, String area) throws IOException {
		StringBuilder sb = new StringBuilder(rainAndWeather(s));
		JSONArray areas = areas(s);
		for (int i = 0; i < areas.length(); i++) {
			JSONObject a = areas.getJSONObject(i), days = a.optJSONObject("Accepted Days");
			if (!a.optString("Name").equals(area)) continue;
			sb.append("\nHow its area is irrigated: ");
			if (days == null) sb.append(rule(a)).append("\n");
			else {
				sb.append("by the schedule you made and he accepted, up to ").append(lastDate(accepted(s))).append(": ");
				List<String> all = new ArrayList<String>();
				for (String d : new java.util.TreeSet<String>(days.keySet())) all.add(d + " " + days.getJSONObject(d).opt("Litres") + " L each");
				sb.append(all.isEmpty() ? "no irrigation" : String.join("; ", all)).append("\n");
			}
		}
		return sb.toString();
	}

	// the last two weeks' rain, the past temperatures and the forecast, as text
	private static String rainAndWeather(FieldPacketSettings s) {
		LocalDate today = LocalDate.now();
		JSONObject rainDays = FieldSubjects.rainDays(s);
		StringBuilder sb = new StringBuilder("\nRain on the site, last ").append(PAST_DAYS).append(" days (measured; it falls on every area; a day not listed has none recorded):\n");
		boolean any = false;
		for (int i = PAST_DAYS; i >= 0; i--) {
			LocalDate d = today.minusDays(i);
			double mm = FieldSubjects.rainOn(rainDays, d.toString());
			if (!(mm > 0)) continue;
			any = true;
			sb.append("- ").append(day(d)).append(": ").append(FieldSubjects.mm(mm)).append(" mm\n");
		}
		if (!any) sb.append("None recorded.\n");
		weather(s, sb, today);
		return sb.toString();
	}

	private static void weather(FieldPacketSettings s, StringBuilder sb, LocalDate today) {
		JSONObject f;
		synchronized (LOCK) {
			f = readFile(new File(s.root, FORECAST_FILE));
		}
		JSONObject days = f.optJSONObject("Days");
		StringBuilder past = new StringBuilder();
		for (int i = PAST_DAYS; i > 0; i--) {
			JSONObject d = days == null ? null : days.optJSONObject(today.minusDays(i).toString());
			if (d != null) past.append("- ").append(day(today.minusDays(i))).append(": low ").append(d.optDouble("Min")).append(", high ").append(d.optDouble("Max")).append(" C\n");
		}
		sb.append("\nTemperatures of the past days (as last forecast, not measured):\n").append(past.length() == 0 ? "None recorded yet.\n" : past.toString());

		sb.append("\nForecast (OpenWeather, every 3 hours, about 5 days ahead");
		if (f.optLong("Downloaded") > 0) sb.append("; downloaded ").append(Instant.ofEpochSecond(f.optLong("Downloaded")).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
		sb.append("):\n");
		JSONObject highs = FieldSubjects.forecastDays(s);
		for (int i = 0; i < DAYS; i++) {
			LocalDate d = today.plusDays(i);
			JSONObject x = days == null ? null : days.optJSONObject(d.toString());
			sb.append("- ").append(day(d)).append(": ");
			if (x == null) {
				sb.append(highs.has(d.toString()) ? "high " + highs.optDouble(d.toString()) + " C (this may be only part of the day)" : "no forecast").append("\n");
				continue;
			}
			if (i > 0 && !wholeDay(x)) sb.append("ONLY THE HOURS UP TO ").append(String.format("%02d:00", x.optInt("Last Hour"))).append(" ARE KNOWN, so the day's real high is not known; in those hours ");
			sb.append(x.optDouble("Min")).append(" to ").append(x.optDouble("Max")).append(" C");
			if (x.has("Rain mm")) sb.append(", rain ").append(x.optDouble("Rain mm")).append(" mm (chance up to ").append(Math.round(x.optDouble("Rain Chance", 0))).append(" %)");
			if (x.has("Humidity Min")) sb.append(", lowest humidity ").append(Math.round(x.optDouble("Humidity Min"))).append(" %");
			if (x.has("Wind Max")) sb.append(", wind up to ").append(x.optDouble("Wind Max")).append(" m/s");
			sb.append("\n");
		}
	}

	// Whether the forecast reaches the day's afternoon. The last day usually stops in the small hours, and then its
	// highest is a night temperature (2026-12-27: "9 C" for 1 January).
	static boolean wholeDay(JSONObject day) {
		return day.optInt("Last Hour") >= 15;
	}

	private static void plant(StringBuilder sb, JSONObject r, LocalDate today) {
		sb.append("- ").append(r.optString("Plant"));
		if (FieldSubjects.TYPE_BED.equals(r.optString("Record Type"))) sb.append(" (raised bed)");
		if (!r.optString("Size").isEmpty()) sb.append(", size ").append(r.optString("Size"));
		sb.append("\n");
		JSONArray visits = r.optJSONArray("Visits");
		int shown = 0;
		StringBuilder v = new StringBuilder();
		for (int i = (visits == null ? 0 : visits.length()) - 1; i >= 0 && shown < MAX_VISITS; i--) {
			JSONObject visit = visits.getJSONObject(i);
			JSONArray readings = visit.optJSONArray("Readings");
			String visitNote = visit.optString("Note");
			boolean soil = readings != null && readings.length() > 0;
			if (!soil && visitNote.isEmpty()) continue;
			shown++;
			String line = "  " + when(visit.optString("Visit Time")) + ": ";
			if (soil) {
				JSONObject x = readings.getJSONObject(readings.length() - 1);   // the last one: the probe has settled most
				line += "moisture " + x.opt("moist") + " %, soil " + x.opt("temp") + " C, EC " + x.opt("ec") + " uS/cm";
			} else line += "no soil reading";
			v.insert(0, line + (visitNote.isEmpty() ? "" : "; his note: " + visitNote.replaceAll("\\s+", " ")) + "\n");
		}
		sb.append(shown == 0 ? "  no soil readings\n" : v.toString());
		JSONArray care = r.optJSONArray("Care");
		List<String> water = new ArrayList<String>();
		String last = "";
		for (int i = 0; care != null && i < care.length(); i++) {
			JSONObject c = care.getJSONObject(i);
			if (!"Irrigated".equals(c.optString("Kind"))) continue;
			String t = c.optString("Time"), entry = t + " " + c.opt("Litres") + " L";
			if (entry.compareTo(last) > 0) last = entry;
			if (t.compareTo(today.minusDays(PAST_DAYS).toString()) >= 0) water.add(entry);
		}
		java.util.Collections.sort(water);
		sb.append("  irrigated: ").append(water.isEmpty() ? last.isEmpty() ? "never recorded" : "last " + last : String.join("; ", water)).append("\n");
	}

	// a visit's time is UTC: as the farm's own day and hour, to set against the rain and the waterings
	private static String when(String iso) {
		try {
			return OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
		} catch (java.time.format.DateTimeParseException e) {
			return iso;
		}
	}

	private static String day(LocalDate d) {
		return d + " " + d.getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH);
	}

	static List<String> dates(LocalDate from) {
		List<String> out = new ArrayList<String>();
		for (int i = 0; i < DAYS; i++) out.add(from.plusDays(i).toString());
		return out;
	}

	// ---------------------------------------------------------------- what Claude answered

	// Claude's JSON, checked, as the "Schedule" that is kept: only known areas, the days asked for and sane amounts.
	static JSONObject checked(JSONObject answer, JSONArray areas, List<String> dates) throws FieldPacketException {
		JSONArray given = answer.optJSONArray("areas"), out = new JSONArray();
		java.util.Set<String> seen = new java.util.HashSet<String>();
		for (int i = 0; given != null && i < given.length(); i++) {
			JSONObject g = given.optJSONObject(i);
			String name = g == null ? "" : g.optString("area").trim(), known = null;
			for (int j = 0; j < areas.length(); j++) if (areas.getJSONObject(j).optString("Name").equalsIgnoreCase(name)) known = areas.getJSONObject(j).optString("Name");
			if (known == null || !seen.add(known)) continue;
			JSONObject days = new JSONObject();
			JSONArray irrigate = g.optJSONArray("irrigate");
			if (irrigate == null) throw new FieldPacketException("Claude gave no days for " + known + " - try again");
			for (int j = 0; j < irrigate.length(); j++) {
				JSONObject d = irrigate.optJSONObject(j);
				if (d == null) throw new FieldPacketException("Claude's days for " + known + " could not be read - try again");
				double litres = d.optDouble("litres", Double.NaN);
				if (!dates.contains(d.optString("date")) || !(litres > 0) || litres > MAX_LITRES) {
					throw new FieldPacketException("Claude gave a day or an amount that makes no sense for " + known + " (" + d.optString("date") + ", " + d.opt("litres") + " L) - try again");
				}
				days.put(d.optString("date"), new JSONObject().put("Litres", litres).put("Why", d.optString("why").trim()));
			}
			out.put(new JSONObject().put("Area", known).put("Why", g.optString("why").trim()).put("Check", g.optString("check").trim()).put("Days", days));
		}
		if (out.length() == 0) throw new FieldPacketException("Claude's answer had no areas - try again");
		JSONArray cautions = new JSONArray(), c = answer.optJSONArray("cautions");
		for (int i = 0; c != null && i < c.length() && i < 8; i++) if (!c.optString(i).trim().isEmpty()) cautions.put(c.optString(i).trim());
		return new JSONObject().put("Dates", new JSONArray(dates)).put("Analysis", answer.optString("analysis").replace("\\n", "\n").trim()).put("Summary", answer.optString("summary").trim()).put("Areas", out).put("Cautions", cautions);
	}

	// Whether something it was made from has changed: rain or a visit since, or it is over 2 days old. "" = no. Waterings do
	// not count: he waters because the schedule says so.
	static String outdated(JSONObject schedule, JSONObject rainfall, List<JSONObject> subjects) {
		String made = schedule.optString("Created");
		JSONObject days = rainfall.optJSONObject("Days");
		for (String k : days == null ? new java.util.HashSet<String>() : days.keySet()) {
			JSONArray e = days.getJSONObject(k).optJSONArray("Entries");
			for (int i = 0; e != null && i < e.length(); i++) if (e.getJSONObject(i).optString("Time").compareTo(made) > 0) return "rain was added since";
		}
		for (JSONObject r : subjects) {
			JSONArray v = r.optJSONArray("Visits");
			for (int i = 0; v != null && i < v.length(); i++) if (v.getJSONObject(i).optString("Received").compareTo(made) > 0) return "there are newer soil readings or photos";
		}
		long age = ChronoUnit.HOURS.between(Instant.ofEpochMilli(schedule.optLong("Created Ms")), Instant.now());
		return age >= 48 ? "the forecast has moved on" : "";
	}
}
