package com.teleonome.framework.microcontroller.fieldpacketreceiver;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Areas, subjects and Arrivals (2026-11-27). A subject is what visits are about: a Plant (the Meyer lemon next wall)
 * or a Bed (raised bed 3). Subjects live in areas (the Orangerie, the Greenhouse, the Potager), one area each, or in
 * none yet. A visit that is not for a known subject waits in Arrivals until a person files it.
 *
 * On disk, under the Field Packets Directory (the only copy; the denome only points at it, see syncDenome):
 *   areas.json                         {"Areas": [{"Name", "Created"}]}
 *   plants/<record id>/record.json     a subject: {"Record Id", "Record Type": "Plant"|"Tree"|"Bed", "Plant" (its name),
 *                                      "Area" ("" = none), "Created", "Last Updated", "Visits": [...]} + its photos
 *   plants-deleted/<record id>/       a deleted plant or bed, kept as it was
 *   arrivals/<packet id>/arrival.json  a visit not filed yet: {"Visit": {...as in a record}, "Suggested": {"Name",
 *                                      "Type", "Area", "Record Id"}, "Received"} + its photos
 * Every read-modify-write is under FieldPacketStore.RECORD_LOCK.
 */
public class FieldSubjects {

	public static final String AREAS_FILE = "areas.json";
	public static final String ARRIVAL_FILE = "arrival.json";
	public static final String TYPE_PLANT = "Plant";
	public static final String TYPE_BED = "Bed";
	public static final String TYPE_TREE = "Tree";   // 2026-12-31; the trees filed before it are "Plant"
	public static final String AREA_NAME_PATTERN = "[A-Za-z0-9][A-Za-z0-9 _'-]{0,39}";
	private static final String ID_PATTERN = "[A-Za-z0-9_.-]+";

	public static File arrivalsDir(FieldPacketSettings s) {
		return new File(s.root, "arrivals");
	}

	static String now() {
		return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z").format(new Date());
	}

	static JSONObject readJson(File f) throws IOException {
		return new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
	}

	public static String normalType(String t) {
		t = t == null ? "" : t.trim();
		return TYPE_BED.equalsIgnoreCase(t) ? TYPE_BED : TYPE_TREE.equalsIgnoreCase(t) ? TYPE_TREE : TYPE_PLANT;
	}

	// New beds, trees or plants made on their area's page, with no visit yet (2026-12-31, Ari: the greenhouse's 5 beds could
	// only come in as arrivals from Paula). All or nothing; a name Annabelle already has is refused, not doubled.
	public static String createSubjects(FieldPacketSettings s, String area, String type, JSONArray names, String size) throws IOException, FieldPacketException {
		size = size == null ? "" : size.trim();
		if (size.length() > 80) throw new FieldPacketException("the size is at most 80 characters");
		synchronized (FieldPacketStore.RECORD_LOCK) {
			if (!areaExists(s, area)) throw new FieldPacketException("no area " + area);
			java.util.Map<String, String> known = new java.util.HashMap<String, String>();
			for (JSONObject r : subjects(s)) known.put(r.optString("Plant").trim().toLowerCase(), r.optString("Plant") + (r.optString("Area").isEmpty() ? "" : " in " + r.optString("Area")));
			List<String> todo = new ArrayList<String>();
			for (int i = 0; names != null && i < names.length(); i++) {
				String name = names.optString(i).trim().replaceAll("\\s+", " ");
				if (name.isEmpty()) continue;
				if (name.length() > 60) throw new FieldPacketException("a name is 1-60 characters: " + name);
				if (known.containsKey(name.toLowerCase())) throw new FieldPacketException("there is already " + known.get(name.toLowerCase()) + " - nothing was added");
				known.put(name.toLowerCase(), name + " (twice in the list)");
				todo.add(name);
			}
			if (todo.isEmpty()) throw new FieldPacketException("no names");
			if (todo.size() > 50) throw new FieldPacketException("at most 50 at a time");
			for (String name : todo) {
				String id = createSubject(s, name, type, area);
				if (!size.isEmpty()) setSize(s, id, size);
			}
			return normalType(type) + (todo.size() == 1 ? "" : "s") + " added to " + area + ": " + String.join(", ", todo);
		}
	}

	// ---------------------------------------------------------------- areas

	public static JSONArray areas(FieldPacketSettings s) throws IOException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File f = new File(s.root, AREAS_FILE);
			if (!f.isFile()) return new JSONArray();
			JSONArray a = readJson(f).optJSONArray("Areas");
			return a == null ? new JSONArray() : a;
		}
	}

	public static boolean areaExists(FieldPacketSettings s, String name) throws IOException {
		JSONArray a = areas(s);
		for (int i = 0; i < a.length(); i++) if (a.getJSONObject(i).optString("Name").equals(name)) return true;
		return false;
	}

	private static void writeAreas(FieldPacketSettings s, JSONArray areas) throws IOException {
		FieldPacketStore.writeJson(new File(s.root, AREAS_FILE), new JSONObject().put("Areas", areas));
	}

	public static void createArea(FieldPacketSettings s, String name) throws IOException, FieldPacketException {
		name = name == null ? "" : name.trim();
		if (!name.matches(AREA_NAME_PATTERN)) throw new FieldPacketException("an area name is 1-40 letters, digits, spaces, _ ' -");
		synchronized (FieldPacketStore.RECORD_LOCK) {
			if (areaExists(s, name)) throw new FieldPacketException("there is already an area " + name);
			JSONArray a = areas(s);
			a.put(new JSONObject().put("Name", name).put("Created", now()));
			writeAreas(s, a);
		}
	}

	public static void renameArea(FieldPacketSettings s, String name, String newName) throws IOException, FieldPacketException {
		newName = newName == null ? "" : newName.trim();
		if (!newName.matches(AREA_NAME_PATTERN)) throw new FieldPacketException("an area name is 1-40 letters, digits, spaces, _ ' -");
		synchronized (FieldPacketStore.RECORD_LOCK) {
			if (!areaExists(s, name)) throw new FieldPacketException("no area " + name);
			if (!newName.equals(name) && areaExists(s, newName)) throw new FieldPacketException("there is already an area " + newName);
			JSONArray a = areas(s);
			for (int i = 0; i < a.length(); i++) if (a.getJSONObject(i).optString("Name").equals(name)) a.getJSONObject(i).put("Name", newName);
			writeAreas(s, a);
			for (JSONObject r : subjects(s)) if (name.equals(r.optString("Area"))) setArea(s, r.optString("Record Id"), newName);
		}
	}

	// Area settings (2026-12-18, Ari): how often the area should be irrigated and fertilized, in days ("Irrigate Every
	// Days", "Fertilize Every Days" in areas.json; 0 or empty = no rule), and "Irrigate At Temperature": a day whose
	// forecast reaches that many degrees C needs irrigating that day (empty = no rule). They colour the area's pill on
	// the Home page (areaCare below).
	public static final int MAX_CARE_DAYS = 365;
	public static final String DAY_TEMPERATURE_FILE = "day-temperature.json";

	// "Rain Counts" (2026-12-20, Ari): a day with at least "Rain At Least mm" of rain (rainfall.json, rainDays) counts as an
	// irrigation of every plant and bed in the area that day - for outdoor areas; a greenhouse leaves it off.
	public static final double DEFAULT_RAIN_AT_LEAST_MM = 5;

	public static void setAreaCare(FieldPacketSettings s, String name, String irrigateDays, String fertilizeDays, String hotTemperature) throws IOException, FieldPacketException {
		setAreaCare(s, name, irrigateDays, fertilizeDays, hotTemperature, null, null);
	}

	// rainCounts / rainAtLeast null: those settings stay as they are (an action from a page before 2026-12-20)
	public static void setAreaCare(FieldPacketSettings s, String name, String irrigateDays, String fertilizeDays, String hotTemperature, Boolean rainCounts, String rainAtLeast) throws IOException, FieldPacketException {
		int irr = careDays(irrigateDays, "irrigate"), fert = careDays(fertilizeDays, "fertilize");
		Double hot = careTemperature(hotTemperature);
		Double rainMm = rainCounts == null ? null : rainThreshold(rainAtLeast);
		synchronized (FieldPacketStore.RECORD_LOCK) {
			if (!areaExists(s, name)) throw new FieldPacketException("no area " + name);
			JSONArray a = areas(s);
			for (int i = 0; i < a.length(); i++) {
				JSONObject x = a.getJSONObject(i);
				if (!x.optString("Name").equals(name)) continue;
				if (irr > 0) x.put("Irrigate Every Days", irr);
				else x.remove("Irrigate Every Days");
				if (fert > 0) x.put("Fertilize Every Days", fert);
				else x.remove("Fertilize Every Days");
				if (hot != null) x.put("Irrigate At Temperature", hot);
				else x.remove("Irrigate At Temperature");
				if (rainCounts != null) {
					if (rainCounts) x.put("Rain Counts", true).put("Rain At Least mm", rainMm);
					else x.remove("Rain Counts");
					if (!rainCounts && rainMm != null) x.put("Rain At Least mm", rainMm);   // kept for when it is ticked again
				}
			}
			writeAreas(s, a);
		}
	}

	private static double rainThreshold(String v) throws FieldPacketException {
		v = v == null ? "" : v.trim().replace(',', '.');
		if (v.isEmpty()) return DEFAULT_RAIN_AT_LEAST_MM;
		try {
			double mm = Double.parseDouble(v);
			if (mm > 0 && mm <= 200) return Math.round(mm * 10) / 10.0;
		} catch (NumberFormatException e) {
			// below
		}
		throw new FieldPacketException("rain counts when at least: mm, more than 0 and up to 200 (empty = " + (long) DEFAULT_RAIN_AT_LEAST_MM + ")");
	}

	// whether the area counts rain as irrigation, and from how many mm in a day
	public static boolean rainCounts(JSONObject area) {
		return area != null && area.optBoolean("Rain Counts", false);
	}

	public static double rainAtLeast(JSONObject area) {
		double mm = area == null ? Double.NaN : area.optDouble("Rain At Least mm", Double.NaN);
		return Double.isNaN(mm) || mm <= 0 ? DEFAULT_RAIN_AT_LEAST_MM : mm;
	}

	// ---------------------------------------------------------------- rainfall (2026-12-20)

	// Rain on the site - one log for all the areas, as rain falls on all of them. Two sources: typed in on the Today
	// page ("Add Rainfall", addRainfall) and a rain gauge (the Field Packet Receiver's "Rain Sensor" config parameter, a
	// pointer to a DeneWord with today's total in mm - TopShed's, once it is built; FieldPacketReceiverWriter copies it
	// here each Async Cycle, noteSensorRain). On a day the sensor has a total, it is the day's rain and the typed
	// entries only show; otherwise the typed entries are added up.
	//   rainfall.json: {"Days": {"yyyy-MM-dd": {"Entries"?: [{"Rain Id": "rain-<8 hex>", "mm", "Time": "yyyy-MM-dd HH:mm",
	//                  "Note"}], "Sensor"?: {"Source", "mm", "Updated"}}}}
	public static final String RAINFALL_FILE = "rainfall.json";
	public static final double MAX_RAIN_MM = 500;

	public static JSONObject rainfall(FieldPacketSettings s) {
		return rainfall(s.root);
	}

	// root: the Field Packets Directory (FieldRecordsSync has only that)
	public static JSONObject rainfall(File root) {
		File f = new File(root, RAINFALL_FILE);
		try {
			JSONObject r = f.isFile() ? readJson(f) : null;
			if (r != null && r.optJSONObject("Days") != null) return r;
		} catch (Exception e) {
			// unreadable: as if there were none
		}
		return new JSONObject().put("Days", new JSONObject());
	}

	// date "yyyy-MM-dd" (empty = today), not ahead of today nor more than a year back
	public static String addRainfall(FieldPacketSettings s, String date, String mm, String note) throws IOException, FieldPacketException {
		java.time.LocalDate today = java.time.LocalDate.now(), day;
		try {
			day = date == null || date.trim().isEmpty() ? today : java.time.LocalDate.parse(date.trim());
		} catch (java.time.format.DateTimeParseException e) {
			throw new FieldPacketException("the day of the rain: yyyy-MM-dd");
		}
		if (day.isAfter(today)) throw new FieldPacketException("that day has not come yet");
		if (day.isBefore(today.minusYears(1))) throw new FieldPacketException("that is more than a year ago");
		double amount;
		try {
			amount = Double.parseDouble((mm == null ? "" : mm).trim().replace(',', '.'));
		} catch (NumberFormatException e) {
			throw new FieldPacketException("how many mm of rain?");
		}
		if (!(amount > 0) || amount > MAX_RAIN_MM) throw new FieldPacketException("mm of rain: more than 0 and up to " + (long) MAX_RAIN_MM);
		amount = Math.round(amount * 10) / 10.0;
		String id = "rain-" + String.format("%08x", new java.security.SecureRandom().nextInt());
		synchronized (FieldPacketStore.RECORD_LOCK) {
			JSONObject r = rainfall(s);
			JSONObject d = r.getJSONObject("Days").optJSONObject(day.toString());
			if (d == null) r.getJSONObject("Days").put(day.toString(), d = new JSONObject());
			JSONArray e = d.optJSONArray("Entries");
			if (e == null) d.put("Entries", e = new JSONArray());
			e.put(new JSONObject().put("Rain Id", id).put("mm", amount).put("Time", now()).put("Note", note == null ? "" : note.trim()));
			FieldPacketStore.writeJson(new File(s.root, RAINFALL_FILE), r);
		}
		return "Rain " + mm(amount) + " mm on " + day + " added";
	}

	public static void deleteRainfall(FieldPacketSettings s, String rainId) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			JSONObject r = rainfall(s), days = r.getJSONObject("Days");
			boolean found = false;
			for (String day : new ArrayList<String>(days.keySet())) {
				JSONObject d = days.getJSONObject(day);
				JSONArray e = d.optJSONArray("Entries"), kept = new JSONArray();
				for (int i = 0; e != null && i < e.length(); i++) {
					if (rainId.equals(e.getJSONObject(i).optString("Rain Id"))) found = true;
					else kept.put(e.getJSONObject(i));
				}
				if (e == null) continue;
				if (kept.length() > 0) d.put("Entries", kept);
				else d.remove("Entries");
				if (d.length() == 0) days.remove(day);
			}
			if (!found) throw new FieldPacketException("no rain entry " + rainId);
			FieldPacketStore.writeJson(new File(s.root, RAINFALL_FILE), r);
		}
	}

	// The rain gauge's total for today, as it says now - the last reading of a day is its rain (a gauge that starts
	// again at midnight a little late puts yesterday's total on today only until its next reading). Returns true when
	// the file changed.
	public static boolean noteSensorRain(FieldPacketSettings s, String source, double mm) throws IOException {
		if (Double.isNaN(mm) || mm < 0 || mm > MAX_RAIN_MM) return false;
		mm = Math.round(mm * 10) / 10.0;
		String today = java.time.LocalDate.now().toString();
		synchronized (FieldPacketStore.RECORD_LOCK) {
			JSONObject r = rainfall(s);
			JSONObject d = r.getJSONObject("Days").optJSONObject(today);
			JSONObject was = d == null ? null : d.optJSONObject("Sensor");
			if (was != null && was.optDouble("mm") == mm && source.equals(was.optString("Source"))) return false;
			if (d == null) r.getJSONObject("Days").put(today, d = new JSONObject());
			d.put("Sensor", new JSONObject().put("Source", source).put("mm", mm).put("Updated", now()));
			FieldPacketStore.writeJson(new File(s.root, RAINFALL_FILE), r);
			return true;
		}
	}

	// The rain of each day that had some: {"yyyy-MM-dd": {"mm", "Source": the sensor's name | "Manual"}}
	public static JSONObject rainDays(FieldPacketSettings s) {
		return rainDays(s.root);
	}

	public static JSONObject rainDays(File root) {
		JSONObject out = new JSONObject(), days = rainfall(root).getJSONObject("Days");
		for (String day : days.keySet()) {
			JSONObject d = days.optJSONObject(day);
			if (d == null) continue;
			JSONObject sensor = d.optJSONObject("Sensor");
			if (sensor != null) {
				out.put(day, new JSONObject().put("mm", sensor.optDouble("mm", 0)).put("Source", sensor.optString("Source", "Sensor")));
				continue;
			}
			double sum = 0;
			JSONArray e = d.optJSONArray("Entries");
			for (int i = 0; e != null && i < e.length(); i++) sum += e.getJSONObject(i).optDouble("mm", 0);
			if (sum > 0) out.put(day, new JSONObject().put("mm", Math.round(sum * 10) / 10.0).put("Source", "Manual"));
		}
		return out;
	}

	public static double rainOn(JSONObject rainDays, String day) {
		JSONObject d = rainDays == null ? null : rainDays.optJSONObject(day);
		return d == null ? 0 : d.optDouble("mm", 0);
	}

	// The latest day, up to today, whose rain counts as irrigation in this area - null when the area does not count rain
	// or no day had enough.
	public static java.time.LocalDate lastRainDay(JSONObject area, JSONObject rainDays) {
		if (!rainCounts(area) || rainDays == null) return null;
		double least = rainAtLeast(area);
		String today = java.time.LocalDate.now().toString(), best = null;
		for (String day : rainDays.keySet()) {
			if (day.compareTo(today) > 0 || rainOn(rainDays, day) < least) continue;
			if (best == null || day.compareTo(best) > 0) best = day;
		}
		try {
			return best == null ? null : java.time.LocalDate.parse(best);
		} catch (java.time.format.DateTimeParseException e) {
			return null;
		}
	}

	static String mm(double v) {
		return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
	}

	private static int careDays(String v, String what) throws FieldPacketException {
		v = v == null ? "" : v.trim();
		if (v.isEmpty()) return 0;
		try {
			int d = Integer.parseInt(v);
			if (d >= 0 && d <= MAX_CARE_DAYS) return d;
		} catch (NumberFormatException e) {
			// below
		}
		throw new FieldPacketException(what + " every: a whole number of days, 0-" + MAX_CARE_DAYS + " (0 or empty = no rule)");
	}

	private static Double careTemperature(String v) throws FieldPacketException {
		v = v == null ? "" : v.trim().replace(',', '.');
		if (v.isEmpty()) return null;
		try {
			double t = Double.parseDouble(v);
			if (t >= -20 && t <= 60) return Math.round(t * 10) / 10.0;
		} catch (NumberFormatException e) {
			// below
		}
		throw new FieldPacketException("irrigate when it is at least: degrees C, -20 to 60 (empty = no rule)");
	}

	// Today's highest forecast temperature (FieldPacketReceiverWriter.noteDayTemperature, from Annabelle's "Weather
	// Forecast" dene): {"Date": "yyyy-MM-dd", "Max", "Noted"}, or null when there is none for today.
	public static JSONObject dayTemperature(FieldPacketSettings s) {
		File f = new File(s.root, DAY_TEMPERATURE_FILE);
		try {
			JSONObject d = f.isFile() ? readJson(f) : null;
			return d != null && d.has("Max") && java.time.LocalDate.now().toString().equals(d.optString("Date")) ? d : null;
		} catch (Exception e) {
			return null;
		}
	}

	// The highest of today's forecast seen so far is kept: the forecast drops the hours already gone, and a hot day
	// must stay hot in the evening. forecast (2026-12-18, for the area calendar): {"yyyy-MM-dd": highest} of the days
	// ahead, kept as "Forecast" (null: left as it is). Returns true when the file changed.
	public static boolean noteDayTemperature(FieldPacketSettings s, double max, JSONObject forecast) throws IOException {
		String today = java.time.LocalDate.now().toString();
		JSONObject d = dayTemperature(s);
		File f = new File(s.root, DAY_TEMPERATURE_FILE);
		JSONObject old = null;
		try {
			old = f.isFile() ? readJson(f) : null;
		} catch (Exception e) {
			// written again below
		}
		double keep = d == null ? max : Double.isNaN(max) ? d.optDouble("Max") : Math.max(d.optDouble("Max", -999), max);
		JSONObject out = new JSONObject().put("Date", today);
		if (!Double.isNaN(keep)) out.put("Max", Math.round(keep * 10) / 10.0);
		JSONObject days = forecast != null ? forecast : old != null && old.optJSONObject("Forecast") != null ? old.getJSONObject("Forecast") : null;
		if (days != null) out.put("Forecast", days);
		if (old != null) {
			JSONObject was = new JSONObject(old.toString());
			was.remove("Noted");
			if (was.similar(out)) return false;
		}
		FieldPacketStore.writeJson(f, out.put("Noted", now()));
		return d == null || out.optDouble("Max") != d.optDouble("Max");
	}

	// The forecast's highest of each day from today on, {"yyyy-MM-dd": C} - today's as kept (the highest seen today).
	public static JSONObject forecastDays(FieldPacketSettings s) {
		JSONObject out = new JSONObject();
		try {
			File f = new File(s.root, DAY_TEMPERATURE_FILE);
			JSONObject d = f.isFile() ? readJson(f) : null;
			String today = java.time.LocalDate.now().toString();
			JSONObject days = d == null ? null : d.optJSONObject("Forecast");
			for (String k : days == null ? new java.util.HashSet<String>() : days.keySet()) if (k.compareTo(today) >= 0) out.put(k, days.optDouble(k));
			if (d != null && today.equals(d.optString("Date")) && d.has("Max")) out.put(today, Math.max(d.optDouble("Max"), out.optDouble(today, -999)));
		} catch (Exception e) {
			// no forecast
		}
		return out;
	}

	// The care colour of an area (2026-12-18): for irrigation and for fertilizing, when the area has a rule of N days,
	// the days since its plant or bed that went longest without it (whole calendar days on Annabelle's clock, as the
	// cards' "Last irrigation 5 days ago"): up to N green, up to 2N yellow, more red - and red when one never had it.
	// The temperature rule: when today's forecast (day: dayTemperature, or null) reaches "Irrigate At Temperature",
	// every plant and bed must have been irrigated today - green when they all were, red otherwise.
	// The area's Status is the worst of them ("" when there is no rule, or no plant or bed in the area).
	//   {"Irrigate Every Days"?, "Fertilize Every Days"?, "Irrigate At Temperature"?, "Irrigated"?: {"Days"|null, "Status",
	//    "Never"?: n}, "Fertilized"?: {...}, "Hot Day"?: {"Max", "Status", "Not Today": n}, "Status": "green"|"yellow"|"red"|""}
	// rainDays (2026-12-20): rainDays(s), or null - when the area counts rain, a day with enough is an irrigation of
	// each plant and bed ("Rain": {"Day", "mm"} the latest such day).
	public static JSONObject areaCare(JSONObject area, List<JSONObject> subjects, JSONObject day, JSONObject rainDays) {
		JSONObject out = new JSONObject();
		java.time.LocalDate rain = lastRainDay(area, rainDays);
		if (rainCounts(area)) out.put("Rain Counts", true).put("Rain At Least mm", rainAtLeast(area));
		if (rain != null) out.put("Rain", new JSONObject().put("Day", rain.toString()).put("mm", rainOn(rainDays, rain.toString())));
		List<JSONObject> here = new ArrayList<JSONObject>();
		for (JSONObject r : subjects) if (area.optString("Name").equals(r.optString("Area"))) here.add(r);
		String worst = "";
		// Claude's schedule in force (2026-12-27, IrrigationSchedule.areas) takes the place of both irrigation rules:
		// green while nothing waits, yellow on a scheduled day until every plant and bed had it, red after that day.
		//   "Schedule": {"Status", "Waiting": n, "Due"?: day, "Next"?: day}
		JSONObject scheduled = area.optJSONObject("Accepted Days");
		if (scheduled != null) {
			java.time.LocalDate today = java.time.LocalDate.now(), oldest = null, next = IrrigationSchedule.next(scheduled, today.plusDays(1));
			int waiting = 0;
			for (JSONObject r : here) {
				java.time.LocalDate due = IrrigationSchedule.due(scheduled, r);
				if (due == null) continue;
				waiting++;
				if (oldest == null || due.isBefore(oldest)) oldest = due;
			}
			String st = here.isEmpty() ? "" : oldest == null ? "green" : oldest.isBefore(today) ? "red" : "yellow";
			JSONObject x = new JSONObject().put("Status", st).put("Waiting", waiting);
			if (oldest != null) x.put("Due", oldest.toString());
			if (next != null) x.put("Next", next.toString());
			out.put("Schedule", x);
			worst = st;
		}
		String[][] kinds = { { "Irrigated", "Irrigate Every Days" }, { "Fertilized", "Fertilize Every Days" } };
		for (String[] k : kinds) {
			int every = area.optInt(k[1], 0);
			if (every <= 0) continue;
			out.put(k[1], every);
			if (scheduled != null && k[0].equals("Irrigated")) continue;
			if (here.isEmpty()) continue;
			long days = -1;
			int never = 0;
			for (JSONObject r : here) {
				long d = daysSince(r, k[0], rain);
				if (d < 0) never++;
				else days = Math.max(days, d);
			}
			String st = never > 0 || days > 2L * every ? "red" : days > every ? "yellow" : "green";
			JSONObject x = new JSONObject().put("Status", st).put("Days", days < 0 ? JSONObject.NULL : (Object) days);
			if (never > 0) x.put("Never", never);
			out.put(k[0], x);
			worst = worse(worst, st);
		}
		double hot = area.optDouble("Irrigate At Temperature", Double.NaN);
		if (!Double.isNaN(hot)) {
			out.put("Irrigate At Temperature", hot);
			double max = day == null ? Double.NaN : day.optDouble("Max", Double.NaN);
			if (Double.isNaN(max)) out.put("No Forecast", true);
			if (scheduled == null && !here.isEmpty() && !Double.isNaN(max) && max >= hot) {
				int notToday = 0;
				for (JSONObject r : here) if (daysSince(r, "Irrigated", rain) != 0) notToday++;
				String st = notToday > 0 ? "red" : "green";
				out.put("Hot Day", new JSONObject().put("Max", max).put("Status", st).put("Not Today", notToday));
				worst = worse(worst, st);
			}
		}
		return out.put("Status", worst);
	}

	private static String worse(String a, String b) {
		java.util.List<String> order = Arrays.asList("", "green", "yellow", "red");
		return order.indexOf(b) > order.indexOf(a) ? b : a;
	}

	// The same, counting rain (2026-12-20): for "Irrigated", rainDay (lastRainDay of the subject's area, or null) is an
	// irrigation too - the more recent of the two wins.
	public static long daysSince(JSONObject r, String kind, java.time.LocalDate rainDay) {
		long d = daysSince(r, kind);
		if (rainDay == null || !"Irrigated".equals(kind)) return d;
		long rain = Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(rainDay, java.time.LocalDate.now()));
		return d < 0 ? rain : Math.min(d, rain);
	}

	// whole days since the subject's latest care of this kind, -1 when there is none
	static long daysSince(JSONObject r, String kind) {
		JSONArray care = r.optJSONArray("Care");
		String latest = "";
		for (int i = 0; care != null && i < care.length(); i++) {
			JSONObject c = care.getJSONObject(i);
			if (kind.equals(c.optString("Kind")) && c.optString("Time").compareTo(latest) > 0) latest = c.optString("Time");
		}
		if (latest.length() < 10) return -1;
		try {
			return Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.parse(latest.substring(0, 10)), java.time.LocalDate.now()));
		} catch (java.time.format.DateTimeParseException e) {
			return -1;
		}
	}

	// The area's subjects stay, with no area (they show under "Not in an area").
	public static void deleteArea(FieldPacketSettings s, String name) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			if (!areaExists(s, name)) throw new FieldPacketException("no area " + name);
			JSONArray a = areas(s), kept = new JSONArray();
			for (int i = 0; i < a.length(); i++) if (!a.getJSONObject(i).optString("Name").equals(name)) kept.put(a.getJSONObject(i));
			writeAreas(s, kept);
			for (JSONObject r : subjects(s)) if (name.equals(r.optString("Area"))) setArea(s, r.optString("Record Id"), "");
		}
	}

	// ---------------------------------------------------------------- subjects

	public static List<JSONObject> subjects(FieldPacketSettings s) throws IOException {
		List<JSONObject> list = new ArrayList<JSONObject>();
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File[] dirs = s.plants().listFiles(File::isDirectory);
			if (dirs == null) return list;
			Arrays.sort(dirs, (x, y) -> x.getName().compareToIgnoreCase(y.getName()));
			for (File d : dirs) {
				File f = new File(d, FieldPacketStore.RECORD_FILE);
				if (!f.isFile()) continue;
				try {
					list.add(readJson(f));
				} catch (Exception e) {
					// a hand-edited record that no longer parses - left alone
				}
			}
		}
		return list;
	}

	public static File recordFile(FieldPacketSettings s, String recordId) {
		if (recordId == null || !recordId.matches(ID_PATTERN) || recordId.startsWith(".")) return null;
		File f = new File(FieldPacketStore.recordDir(s, recordId), FieldPacketStore.RECORD_FILE);
		return f.isFile() ? f : null;
	}

	// A plant or bed with its visits, photos and care (2026-12-03): kept in plants-deleted/<record id>, not deleted
	// (a later one of the same id is kept as <record id>_2, _3...). It goes from the denome, the index and the farm page.
	public static String deleteSubject(FieldPacketSettings s, String recordId) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File f = recordFile(s, recordId);
			if (f == null) throw new FieldPacketException("no plant or bed " + recordId);
			String name = readJson(f).optString("Plant", recordId);
			File deleted = new File(s.root, "plants-deleted"), to = new File(deleted, recordId);
			for (int i = 2; to.exists(); i++) to = new File(deleted, recordId + "_" + i);
			deleted.mkdirs();
			Files.move(f.getParentFile().toPath(), to.toPath());
			return name;
		}
	}

	public static void setArea(FieldPacketSettings s, String recordId, String area) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File f = recordFile(s, recordId);
			if (f == null) throw new FieldPacketException("no plant or bed " + recordId);
			if (area != null && !area.isEmpty() && !areaExists(s, area)) throw new FieldPacketException("no area " + area);
			JSONObject r = readJson(f);
			r.put("Area", area == null ? "" : area);
			r.put("Last Updated", now());
			FieldPacketStore.writeJson(f, r);
		}
	}

	// A new name for a plant or bed (2026-12-04): only its "Plant" (the name shown everywhere) changes; its Record Id,
	// folder, visits and care stay, so Paula's "For" list, the denome pointer and devices keep finding it. The old name
	// is kept in "Former Names". No two plants or beds may share a name (their denes would collide in an area's chain).
	public static String renameSubject(FieldPacketSettings s, String recordId, String newName) throws IOException, FieldPacketException {
		newName = newName == null ? "" : newName.trim().replaceAll("\\s+", " ");
		if (newName.isEmpty() || newName.length() > 60) throw new FieldPacketException("a name is 1-60 characters");
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File f = recordFile(s, recordId);
			if (f == null) throw new FieldPacketException("no plant or bed " + recordId);
			for (JSONObject other : subjects(s)) {
				if (!recordId.equals(other.optString("Record Id")) && newName.equalsIgnoreCase(other.optString("Plant").trim()))
					throw new FieldPacketException("there is already a plant or bed called " + other.optString("Plant"));
			}
			JSONObject r = readJson(f);
			String old = r.optString("Plant");
			if (old.equals(newName)) return old + " keeps its name";
			JSONArray former = r.optJSONArray("Former Names");
			if (former == null) r.put("Former Names", former = new JSONArray());
			former.put(new JSONObject().put("Name", old).put("Until", now()));
			r.put("Plant", newName);
			r.put("Last Updated", now());
			FieldPacketStore.writeJson(f, r);
			return old + " is now " + newName;
		}
	}

	// When something was last done with this plant or bed itself, in epoch millis (0: never), for the area page's "Latest
	// activity" order (2026-12-27): its newest visit (soil sample or photo) or care entry. Not "Last Updated", which a
	// rename or an analysis also moves; and not care with a "Round Id" (the whole area, or a care round), which would put
	// every plant at the same time and bury the few that were sampled. The twin of farm-fieldrecords.js lastActivity.
	public static long lastActivity(JSONObject r) {
		long latest = 0;
		JSONArray visits = r.optJSONArray("Visits");
		for (int i = 0; visits != null && i < visits.length(); i++) {
			try {
				latest = Math.max(latest, java.time.OffsetDateTime.parse(visits.getJSONObject(i).optString("Visit Time")).toInstant().toEpochMilli());
			} catch (java.time.format.DateTimeParseException e) {
				// a visit without a readable time does not count
			}
		}
		JSONArray care = r.optJSONArray("Care");
		for (int i = 0; care != null && i < care.length(); i++) {
			JSONObject c = care.getJSONObject(i);
			if (!c.optString("Round Id").isEmpty()) continue;
			try {
				latest = Math.max(latest, java.time.LocalDateTime.parse(c.optString("Time").replace(' ', 'T')).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
			} catch (java.time.format.DateTimeParseException e) {
				// nor care without one
			}
		}
		return latest;
	}

	// A new subject; its id comes from its name, made unique if a subject of another name already has it.
	public static String createSubject(FieldPacketSettings s, String name, String type, String area) throws IOException, FieldPacketException {
		name = name == null ? "" : name.trim();
		if (name.isEmpty()) throw new FieldPacketException("the plant or bed has no name");
		if (area != null && !area.isEmpty() && !areaExists(s, area)) throw new FieldPacketException("no area " + area);
		synchronized (FieldPacketStore.RECORD_LOCK) {
			String base = FieldPacketStore.recordId(name), id = base;
			for (int i = 2; recordFile(s, id) != null; i++) id = base + "_" + i;
			JSONObject r = new JSONObject();
			r.put("Record Id", id);
			r.put("Record Type", normalType(type));
			r.put("Plant", name);
			r.put("Area", area == null ? "" : area);
			r.put("Created", now());
			r.put("Last Updated", now());
			r.put("Visits", new JSONArray());
			File dir = FieldPacketStore.recordDir(s, id);
			dir.mkdirs();
			FieldPacketStore.writeJson(new File(dir, FieldPacketStore.RECORD_FILE), r);
			return id;
		}
	}

	// Adds a visit (with its photos, still in fromDir) to a subject; a visit already there (same Packet Id) is not added twice.
	public static void addVisit(FieldPacketSettings s, String recordId, JSONObject visit, File fromDir) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File f = recordFile(s, recordId);
			if (f == null) throw new FieldPacketException("no plant or bed " + recordId);
			JSONObject r = readJson(f);
			JSONArray visits = r.getJSONArray("Visits");
			for (int i = 0; i < visits.length(); i++) if (visit.optString("Packet Id").equals(visits.getJSONObject(i).optString("Packet Id"))) return;
			JSONArray photos = visit.optJSONArray("Photos");
			if (photos != null && fromDir != null) {
				for (int i = 0; i < photos.length(); i++) {
					String name = photos.getJSONObject(i).optString("File");
					File src = new File(fromDir, name);
					if (name.matches(ID_PATTERN) && src.isFile()) Files.copy(src.toPath(), new File(f.getParentFile(), name).toPath(), StandardCopyOption.REPLACE_EXISTING);
				}
			}
			visits.put(visit);
			r.put("Last Updated", now());
			FieldPacketStore.writeJson(f, r);
		}
	}

	// A photo of a plant or bed from the camera button (2026-12-18, Ari: "walking by a plant I notice something but I
	// don't have Paula"): a visit of its own - the photo and a note, no readings - which FieldRecordAnalyzer then sends
	// to Claude like any visit not analysed yet. Packet Id "photo-<8 hex>", Packet Type "Photo".
	public static String addPhotoVisit(FieldPacketSettings s, String recordId, byte[] jpeg, String note, String takenAt) throws IOException, FieldPacketException {
		if (jpeg == null) throw new FieldPacketException("no photo came with it - send it again");
		FieldInputs.checkJpeg(jpeg);
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File f = recordFile(s, recordId);
			if (f == null) throw new FieldPacketException("no plant or bed " + recordId);
			String id = "photo-" + String.format("%08x", new java.security.SecureRandom().nextInt());
			String file = id + "_photo_1.jpg";
			Files.write(new File(f.getParentFile(), file).toPath(), jpeg);
			String when = takenAt == null || takenAt.isEmpty() ? java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString() : takenAt;
			JSONObject visit = new JSONObject().put("Packet Id", id).put("Packet Type", "Photo").put("Sender", "Field Records page")
					.put("Visit Time", when).put("Received", now()).put("Note", note == null ? "" : note.trim())
					.put("Readings", new JSONArray()).put("Photos", new JSONArray().put(new JSONObject().put("File", file).put("Taken At", when)))
					.put("Analyses", new JSONArray()).put("Follow Ups", new JSONArray());
			addVisit(s, recordId, visit, null);
			return recordId + ": photo added" + (note == null || note.trim().isEmpty() ? "" : " with a note") + "; Claude looks at it next (when Analysis is on)";
		}
	}

	// ---------------------------------------------------------------- care (2026-12-03)
	// What was done to a plant or bed, kept in its record beside the visits, newest last:
	//   "Care": [{"Care Id": "care-<8 hex>", "Kind": "Irrigated" | "Fertilized", "Time": "yyyy-MM-dd HH:mm",
	//             "Litres": 20 (Irrigated), "Inputs": [{"Input Id", "Name", "Amount", "Unit"}] (Fertilized), "Note", "Created"}]
	//   "Size": "pot 50 L", "2 m canopy" - optional, so Claude can say how many litres.
	public static final String[] CARE_KINDS = { "Irrigated", "Fertilized" };
	public static final String[] UNITS = { "g", "kg", "ml", "L" };
	public static final String CARE_ID_PATTERN = "care-[0-9a-f]{8}";

	public static String addCare(FieldPacketSettings s, String recordId, JSONObject a) throws IOException, FieldPacketException {
		JSONObject c = careEntry(s, a, null);
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File f = recordFile(s, recordId);
			if (f == null) throw new FieldPacketException("no plant or bed " + recordId);
			JSONObject r = readJson(f);
			JSONArray care = r.optJSONArray("Care");
			if (care == null) r.put("Care", care = new JSONArray());
			care.put(c);
			r.put("Last Updated", now());
			FieldPacketStore.writeJson(f, r);
			return r.optString("Plant") + ": " + c.optString("Kind").toLowerCase() + " " + c.optString("Time");
		}
	}

	// One care entry, checked and made, not yet written: {"Kind", "Time"?, "Litres" | "Inputs", "Note"} as addCare takes
	// it. inputCache: the inputs already read (a round reads each one once), or null.
	static JSONObject careEntry(FieldPacketSettings s, JSONObject a, java.util.Map<String, JSONObject> inputCache) throws IOException, FieldPacketException {
		String kind = a.optString("Kind");
		if (!Arrays.asList(CARE_KINDS).contains(kind)) throw new FieldPacketException("care is Irrigated or Fertilized, not " + kind);
		JSONObject c = new JSONObject();
		c.put("Care Id", "care-" + String.format("%08x", new java.security.SecureRandom().nextInt()));
		c.put("Kind", kind);
		String time = a.optString("Time").trim().replace('T', ' ');
		if (!time.matches("20\\d\\d-\\d\\d-\\d\\d \\d\\d:\\d\\d")) time = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date());
		c.put("Time", time);
		if (kind.equals("Irrigated")) {
			double litres = a.optDouble("Litres", Double.NaN);
			if (Double.isNaN(litres) || litres <= 0 || litres > 100000) throw new FieldPacketException("how many litres?");
			c.put("Litres", litres);
		} else {
			JSONArray given = a.optJSONArray("Inputs"), inputs = new JSONArray();
			for (int i = 0; given != null && i < given.length() && i < 12; i++) {
				JSONObject g = given.optJSONObject(i);
				if (g == null) continue;
				String inputId = g.optString("Input Id");
				if (!inputId.matches(FieldInputs.ID_PATTERN)) throw new FieldPacketException("no input " + inputId);
				JSONObject input = inputCache == null ? null : inputCache.get(inputId);
				if (input == null) {
					input = FieldInputs.read(s, inputId);
					if (input == null) throw new FieldPacketException("no input " + inputId);
					if (inputCache != null) inputCache.put(inputId, input);
				}
				double amount = g.optDouble("Amount", Double.NaN);
				if (Double.isNaN(amount) || amount <= 0 || amount > 1000000) throw new FieldPacketException("how much " + (input.optString("Name").isEmpty() ? inputId : input.optString("Name")) + "?");
				String unit = g.optString("Unit");
				if (!Arrays.asList(UNITS).contains(unit)) throw new FieldPacketException("the unit is g, kg, ml or L");
				String inputName = input.optString("Name").trim();
				inputs.put(new JSONObject().put("Input Id", inputId).put("Name", inputName.isEmpty() ? inputId : inputName).put("Amount", amount).put("Unit", unit));
			}
			if (inputs.length() == 0) throw new FieldPacketException("which fertilizer?");
			c.put("Inputs", inputs);
		}
		String note = a.optString("Note").trim();
		c.put("Note", note.length() > 1000 ? note.substring(0, 1000) : note);
		c.put("Created", now());
		return c;
	}

	// A care round (2026-12-04, CareRoundPacketProcessor): many entries for many plants and beds, from one walk
	// through an area, all or nothing. entries: [{"Record Id", + what careEntry takes}]. Every entry is checked
	// first; one that is wrong refuses the whole round, naming the plant ("Lemon 3: how many litres?"), and nothing
	// is written. Then each record is read and written once, under RECORD_LOCK. Each entry keeps the round's id
	// ("Round Id"), so a round can be found again. Returns e.g. "12 plants: 11 irrigated (240 L), 6 fertilized".
	public static final int MAX_ROUND_ENTRIES = 400;

	public static String addCareRound(FieldPacketSettings s, String roundId, JSONArray entries) throws IOException, FieldPacketException {
		if (entries == null || entries.length() == 0) throw new FieldPacketException("the round has no entries");
		if (entries.length() > MAX_ROUND_ENTRIES) throw new FieldPacketException("a round has at most " + MAX_ROUND_ENTRIES + " entries");
		synchronized (FieldPacketStore.RECORD_LOCK) {
			java.util.Map<String, JSONObject> inputCache = new java.util.HashMap<String, JSONObject>();
			java.util.Map<String, File> files = new java.util.LinkedHashMap<String, File>();
			java.util.Map<String, JSONObject> records = new java.util.HashMap<String, JSONObject>();
			java.util.Map<String, List<JSONObject>> made = new java.util.LinkedHashMap<String, List<JSONObject>>();
			int irrigated = 0, fertilized = 0;
			double litres = 0;
			for (int i = 0; i < entries.length(); i++) {
				JSONObject e = entries.optJSONObject(i);
				if (e == null) throw new FieldPacketException("entry " + (i + 1) + " is not an entry");
				String recordId = e.optString("Record Id");
				if (!records.containsKey(recordId)) {
					File f = recordFile(s, recordId);
					if (f == null) throw new FieldPacketException("no plant or bed " + (e.optString("Name").isEmpty() ? recordId : e.optString("Name") + " (" + recordId + ")") + " - deleted?");
					files.put(recordId, f);
					records.put(recordId, readJson(f));
				}
				String name = records.get(recordId).optString("Plant", recordId);
				JSONObject c;
				try {
					c = careEntry(s, e, inputCache);
				} catch (FieldPacketException x) {
					throw new FieldPacketException(name + ": " + x.getMessage());
				}
				c.put("Round Id", roundId);
				made.computeIfAbsent(recordId, k -> new ArrayList<JSONObject>()).add(c);
				if (c.has("Litres")) {
					irrigated++;
					litres += c.optDouble("Litres");
				} else fertilized++;
			}
			// all checked: write
			String updated = now();
			for (java.util.Map.Entry<String, List<JSONObject>> m : made.entrySet()) {
				JSONObject r = records.get(m.getKey());
				JSONArray care = r.optJSONArray("Care");
				if (care == null) r.put("Care", care = new JSONArray());
				for (JSONObject c : m.getValue()) care.put(c);
				r.put("Last Updated", updated);
				FieldPacketStore.writeJson(files.get(m.getKey()), r);
			}
			return made.size() + (made.size() == 1 ? " plant: " : " plants: ") + irrigated + " irrigated"
					+ (irrigated > 0 ? " (" + (litres == Math.rint(litres) ? String.valueOf((long) litres) : String.valueOf(Math.round(litres * 10) / 10.0)) + " L)" : "")
					+ ", " + fertilized + " fertilized";
		}
	}

	// The same care on every plant and bed in an area (2026-12-11, Ari: "I just irrigated 20 L on every tree in the
	// area"): a care round with one entry each, so it is all or nothing and every entry shares one "Round Id".
	public static String careArea(FieldPacketSettings s, String area, JSONObject a) throws IOException, FieldPacketException {
		if (area == null || area.isEmpty() || !areaExists(s, area)) throw new FieldPacketException("no area " + area);
		// "Record Ids" (2026-12-19, the Today page): only those of the area's plants and beds - the ones due today
		JSONArray only = a.optJSONArray("Record Ids");
		java.util.Set<String> ids = new java.util.HashSet<String>();
		for (int i = 0; only != null && i < only.length(); i++) ids.add(only.optString(i));
		JSONArray entries = new JSONArray();
		for (JSONObject r : subjects(s)) {
			if (!area.equals(r.optString("Area"))) continue;
			if (only != null && !ids.contains(r.optString("Record Id"))) continue;
			JSONObject e = new JSONObject(a.toString());
			e.remove("Action");
			e.remove("Area");
			e.remove("Record Ids");
			e.put("Record Id", r.optString("Record Id"));
			e.put("Name", r.optString("Plant"));
			entries.put(e);
		}
		if (entries.length() == 0) throw new FieldPacketException("area " + area + " has no plants or beds");
		String roundId = "area-" + String.format("%08x", new java.security.SecureRandom().nextInt());
		return area + ", " + addCareRound(s, roundId, entries);
	}

	public static void deleteCare(FieldPacketSettings s, String recordId, String careId) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File f = recordFile(s, recordId);
			if (f == null) throw new FieldPacketException("no plant or bed " + recordId);
			JSONObject r = readJson(f);
			JSONArray care = r.optJSONArray("Care"), kept = new JSONArray();
			boolean found = false;
			for (int i = 0; care != null && i < care.length(); i++) {
				if (careId.equals(care.getJSONObject(i).optString("Care Id"))) found = true;
				else kept.put(care.get(i));
			}
			if (!found) throw new FieldPacketException("no such entry");
			r.put("Care", kept);
			r.put("Last Updated", now());
			FieldPacketStore.writeJson(f, r);
		}
	}

	public static void setSize(FieldPacketSettings s, String recordId, String size) throws IOException, FieldPacketException {
		size = size == null ? "" : size.trim();
		if (size.length() > 80) throw new FieldPacketException("the size is at most 80 characters");
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File f = recordFile(s, recordId);
			if (f == null) throw new FieldPacketException("no plant or bed " + recordId);
			JSONObject r = readJson(f);
			r.put("Size", size);
			r.put("Last Updated", now());
			FieldPacketStore.writeJson(f, r);
		}
	}

	// ---------------------------------------------------------------- arrivals

	public static List<JSONObject> arrivals(FieldPacketSettings s) throws IOException {
		List<JSONObject> list = new ArrayList<JSONObject>();
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File[] dirs = arrivalsDir(s).listFiles(File::isDirectory);
			if (dirs == null) return list;
			Arrays.sort(dirs, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
			for (File d : dirs) {
				File f = new File(d, ARRIVAL_FILE);
				if (!f.isFile()) continue;
				try {
					list.add(readJson(f).put("Arrival Id", d.getName()));
				} catch (Exception e) {
					// left alone
				}
			}
		}
		return list;
	}

	public static File arrivalDir(FieldPacketSettings s, String arrivalId) {
		if (arrivalId == null || !arrivalId.matches(ID_PATTERN) || arrivalId.startsWith(".")) return null;
		File d = new File(arrivalsDir(s), arrivalId);
		return new File(d, ARRIVAL_FILE).isFile() ? d : null;
	}

	// photos: name -> bytes, already named as they will be stored (<packet id>_photo_N.jpg)
	public static void addArrival(FieldPacketSettings s, String packetId, JSONObject visit, JSONObject suggested, java.util.Map<String, byte[]> photos) throws IOException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File d = new File(arrivalsDir(s), packetId);
			d.mkdirs();
			for (java.util.Map.Entry<String, byte[]> e : photos.entrySet()) Files.write(new File(d, e.getKey()).toPath(), e.getValue());
			JSONObject a = new JSONObject();
			a.put("Visit", visit);
			a.put("Suggested", suggested);
			a.put("Received", now());
			FieldPacketStore.writeJson(new File(d, ARRIVAL_FILE), a);
		}
	}

	// Files an arrival into an existing subject (recordId), or into a new one (name, type, area) when recordId is empty.
	// Returns the subject's id.
	public static String fileArrival(FieldPacketSettings s, String arrivalId, String recordId, String name, String type, String area) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File d = arrivalDir(s, arrivalId);
			if (d == null) throw new FieldPacketException("no arrival " + arrivalId + " (already filed?)");
			if (recordId == null || recordId.isEmpty()) {
				// never a duplicate (2026-12-14, Ari): "File as new" with a name Annabelle already has goes into that one
				String known = FieldPacketStore.recordId(name == null ? "" : name.trim());
				recordId = !known.isEmpty() && recordFile(s, known) != null ? known : createSubject(s, name, type, area);
			}
			else if (recordFile(s, recordId) == null) throw new FieldPacketException("no plant or bed " + recordId);
			JSONObject a = readJson(new File(d, ARRIVAL_FILE));
			addVisit(s, recordId, a.getJSONObject("Visit"), d);
			deleteDir(d);
			return recordId;
		}
	}

	// "File all as new" (2026-12-04): several arrivals, each into a new plant or bed of its own name, all in one area -
	// made here first when createArea (the area typed on the Arrivals page). All checked before anything is filed:
	// arrivals: [{"Arrival Id", "Name"}]. Returns e.g. "Area Kiwis made; 3 filed: Female Kiwi West, ...".
	// An entry with a "Record Id" (2026-12-14) is filed into that existing plant or bed instead (Name, Type, Area unused).
	public static String fileArrivals(FieldPacketSettings s, JSONArray arrivals, String type, String area, boolean createArea) throws IOException, FieldPacketException {
		if (arrivals == null || arrivals.length() == 0) throw new FieldPacketException("no visits ticked");
		area = area == null ? "" : area.trim();
		synchronized (FieldPacketStore.RECORD_LOCK) {
			List<String[]> todo = new ArrayList<String[]>();
			for (int i = 0; i < arrivals.length(); i++) {
				JSONObject x = arrivals.optJSONObject(i);
				if (x == null) continue;
				String id = x.optString("Arrival Id"), name = x.optString("Name").trim(), into = x.optString("Record Id", "").trim();
				if (arrivalDir(s, id) == null) throw new FieldPacketException("no arrival " + id + " (already filed?)");
				if (!into.isEmpty()) {
					// into an existing plant or bed (2026-12-14: new soil samples of plants Annabelle already has)
					File rf = recordFile(s, into);
					if (rf == null) throw new FieldPacketException("no plant or bed " + into);
					todo.add(new String[] { id, readJson(rf).optString("Plant", into), into });
					continue;
				}
				if (name.isEmpty()) throw new FieldPacketException("a ticked visit has no name");
				// never a duplicate (2026-12-14, Ari): a name Annabelle already has goes into that plant or bed, not a new "_2"
				String known = FieldPacketStore.recordId(name);
				if (recordFile(s, known) != null) { todo.add(new String[] { id, readJson(recordFile(s, known)).optString("Plant", name), known }); continue; }
				todo.add(new String[] { id, name, null });
			}
			boolean anyNew = false;
			for (String[] t : todo) if (t[2] == null) anyNew = true;
			if (!anyNew) area = "";
			boolean made = false;
			if (!area.isEmpty() && !areaExists(s, area)) {
				if (!createArea) throw new FieldPacketException("no area " + area);
				createArea(s, area);
				made = true;
			}
			StringBuilder newNames = new StringBuilder(), oldNames = new StringBuilder();
			// two ticked visits with the same new name are two visits of one new plant
			java.util.Map<String, String> madeNow = new java.util.HashMap<String, String>();
			for (String[] t : todo) {
				File d = arrivalDir(s, t[0]);
				String recordId = t[2];
				if (recordId == null) {
					recordId = madeNow.get(FieldPacketStore.recordId(t[1]));
					if (recordId == null) {
						recordId = createSubject(s, t[1], type, area);
						madeNow.put(FieldPacketStore.recordId(t[1]), recordId);
					}
				}
				addVisit(s, recordId, readJson(new File(d, ARRIVAL_FILE)).getJSONObject("Visit"), d);
				deleteDir(d);
				StringBuilder list = t[2] != null ? oldNames : newNames;
				if (list.indexOf(t[1]) < 0) list.append(list.length() == 0 ? "" : ", ").append(t[1]);
			}
			return (made ? "Area " + area + " made; " : "") + todo.size() + " filed"
					+ (oldNames.length() == 0 ? "" : "; into existing: " + oldNames)
					+ (newNames.length() == 0 ? "" : "; new" + (area.isEmpty() ? "" : " in " + area) + ": " + newNames);
		}
	}

	public static void discardArrival(FieldPacketSettings s, String arrivalId) throws IOException, FieldPacketException {
		synchronized (FieldPacketStore.RECORD_LOCK) {
			File d = arrivalDir(s, arrivalId);
			if (d == null) throw new FieldPacketException("no arrival " + arrivalId);
			File discarded = new File(new File(s.root, "discarded"), arrivalId);
			discarded.getParentFile().mkdirs();
			Files.move(d.toPath(), discarded.toPath(), StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static void deleteDir(File d) {
		File[] files = d.listFiles();
		if (files != null) for (File f : files) f.delete();
		d.delete();
	}
}
